package cz.petrbalat.klib.process.internal

import cz.petrbalat.klib.jdk.virtualThreadDispatcher
import cz.petrbalat.klib.process.GiveUp
import cz.petrbalat.klib.process.GroupProcessBuilder
import cz.petrbalat.klib.process.ManagedProcess
import cz.petrbalat.klib.process.ProcessCycle
import cz.petrbalat.klib.process.ProcessGroup
import cz.petrbalat.klib.process.ProcessResult
import cz.petrbalat.klib.process.ProcessState
import cz.petrbalat.klib.process.RunProcessBuilder
import cz.petrbalat.klib.process.Segment
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration

/** Háčky, které skupině předává [DefaultProcessGroups]. */
internal interface ProcessGroupListener {
    fun restarted(group: ProcessGroup, name: String, restarting: ProcessState.Restarting) {}
    fun gaveUp(group: ProcessGroup, giveUp: GiveUp) {}
    fun stopped(group: ProcessGroup) {}
}

/** Kontext práce navázané na skupinu (cyklus) — [DefaultProcessGroup.stop] zevnitř ní (whilePlaying) nečeká sám na sebe. */
internal class GroupWork(val group: DefaultProcessGroup) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<GroupWork>
}

/** Háčky jednoho procesu skupiny (DSL `onRestarting` / `onGaveUp`) — volají se po háčcích registru. */
internal class ProcessHooks(
    val restarting: (ProcessState.Restarting) -> Unit = {},
    val gaveUp: (GiveUp) -> Unit = {},
)

/**
 * Procesy jedné jednotky práce; jejich watchdogy běží ve [scope]. [stop] zastaví spuštěné procesy a navázanou práci.
 */
internal class DefaultProcessGroup(
    override val id: String,
    private val scope: CoroutineScope,
    val defaults: ProcessDefaults,
    private val listener: ProcessGroupListener,
) : ProcessGroup {

    private val logger = LoggerFactory.getLogger(javaClass)

    /** podle [DefaultManagedProcess.name] — proces po GaveUp / stop nahradí nový stejného názvu */
    private val processes = ConcurrentHashMap<String, DefaultManagedProcess>()

    /** práce navázaná na skupinu (cykly segmentů, jednorázové příkazy) — stop() ji zruší a počká na její konec */
    private val attached: MutableSet<Job> = ConcurrentHashMap.newKeySet()

    // FIFO doručení callbacků mimo vlákno watchdogu — stop() z listenerů tak nečeká sám na sebe
    private val notifier = CoroutineScope(SupervisorJob() + virtualThreadDispatcher.limitedParallelism(1))

    // start (včetně forku) vs. přepnutí isStopped — stop() uprostřed startu by našel proces bez watchdogu a nezastavil ho
    private val lock = Any()

    private val _state = MutableStateFlow<Map<String, ProcessState>>(emptyMap())

    /** stav procesů skupiny podle [ManagedProcess.name]; Stopped procesy zůstávají do [stop] skupiny */
    override val state: StateFlow<Map<String, ProcessState>> = _state.asStateFlow()

    @Volatile
    override var isStopped: Boolean = false
        private set

    /** dokončení [stop] — souběžný volající na něj počká */
    private val stopCompleted = CompletableDeferred<Unit>()

    @Volatile
    private var scopeCompletion: DisposableHandle? = null

    /**
     * Konec [scope] bez [stop] (zrušený job akce) skupinu zastaví a odebere ji z registru.
     * Volá jen `DefaultProcessGroups` po zápisu do registru: dřív by duplicitní id zabilo procesy živé skupiny.
     */
    fun stopOnScopeCompletion() {
        val job = scope.coroutineContext[Job] ?: return
        // handler musí být rychlý a neblokující → stop mimo zrušený scope
        scopeCompletion = job.invokeOnCompletion { CoroutineScope(Dispatchers.IO).launch { stop() } }
    }

    /** `<logsDirectory>/<name>.log`; vyžaduje `klib.process.logs-directory` */
    override fun logFile(name: String): File =
        File(checkNotNull(defaults.logsDirectory) { "klib.process.logs-directory is not set" }, "$name.log")

    override fun start(name: String?, block: GroupProcessBuilder.() -> Unit): ManagedProcess {
        val builder = GroupProcessBuilder(defaults.logsDirectory, defaults).apply { this.name = name }.apply(block)
        return start(builder.build(), builder.hooks())
    }

    fun start(spec: ProcessSpec, hooks: ProcessHooks = ProcessHooks()): DefaultManagedProcess = synchronized(lock) {
        check(!isStopped) { "Process group $id is stopped" }
        val name = spec.name
        val previous: DefaultManagedProcess? = processes[name]
        check(previous?.isRunning != true) { "Process $name is already running in group $id — use a different name" }
        lateinit var process: DefaultManagedProcess
        process = DefaultManagedProcess(spec, scope) { s ->
            // nahrazený proces (doběhnutý finally po stop) stav nového nepřepíše
            if (processes[name] === process) {
                _state.update { it + (name to s) }
                when (s) {
                    is ProcessState.Restarting -> notify {
                        listener.restarted(this, name, s)
                        hooks.restarting(s)
                    }

                    is ProcessState.GaveUp -> {
                        val logFile = (process.spec.output as? ProcessOutput.ToFile)?.file
                        val giveUp = GiveUp(process.spec.name, s.restarts, logFile, s.cause)
                        notify {
                            listener.gaveUp(this, giveUp)
                            hooks.gaveUp(giveUp)
                        }
                    }

                    else -> {}
                }
            }
        }
        processes[name] = process
        try {
            process.start()
        } catch (e: Throwable) {
            // selhané spuštění (chybějící binárka) nezůstane ve skupině do stop()
            if (previous != null) processes[name] = previous else processes.remove(name)
            throw e
        }
        process
    }

    override suspend fun runProcess(executable: String, vararg args: String, block: RunProcessBuilder.() -> Unit): ProcessResult =
        runProcess(listOf(executable) + args, block)

    override suspend fun runProcess(command: List<String>, block: RunProcessBuilder.() -> Unit): ProcessResult {
        val builder = RunProcessBuilder().apply(block)
        return coroutineScope {
            val task: Deferred<ProcessResult> = async(start = CoroutineStart.LAZY) { builder.run(command) }
            check(attach(task)) { "Process group $id is stopped" }
            task.start()
            task.await()
        }
    }

    override fun startCycle(
        name: String,
        minSegment: Duration,
        emptyRetry: Duration,
        segments: suspend () -> List<Segment>,
    ): ProcessCycle = SegmentCyclePlayer(scope, minSegment, this).also { it.start(name, emptyRetry, segments) }

    override suspend fun playCycle(
        name: String,
        minSegment: Duration,
        emptyRetry: Duration,
        segments: suspend () -> List<Segment>,
    ) {
        val group = this
        coroutineScope { SegmentCyclePlayer(this, minSegment, group).start(name, emptyRetry, segments) }
    }

    /**
     * Naváže [job] (cyklus segmentů nebo jednorázový příkaz) na skupinu: [stop] ho zruší a počká na něj. Zastavená
     * skupina job rovnou zruší a vrací false.
     */
    fun attach(job: Job): Boolean {
        synchronized(lock) {
            if (isStopped) {
                job.cancel()
                return false
            }
            attached += job
        }
        job.invokeOnCompletion { attached -= job }
        return true
    }

    override suspend fun stop() {
        // počká na rozběhnutý start() — po zámku už každý spuštěný proces má watchdog a další start selže
        val first: Boolean = synchronized(lock) {
            if (isStopped) {
                false
            } else {
                isStopped = true
                true
            }
        }
        if (!first) return awaitStopped()
        stopFirst()
    }

    private suspend fun stopFirst() {
        try {
            // NonCancellable — ve zrušené korutině by withContext hned vyhodil a procesy by běžely dál
            withContext(NonCancellable + Dispatchers.IO) {
                // nejdřív cykly — jinak by po zastavení procesů spustily další segment;
                // stop() zevnitř cyklu (whilePlaying) na něj nečeká — čekal by sám na sebe
                attached.forEach { it.cancel() }
                if (currentCoroutineContext()[GroupWork]?.group !== this@DefaultProcessGroup) attached.toList().joinAll()
                // souběžně — jinak N × gracefulStop přeleze shutdownTimeout
                processes.values.map { launch { it.stop() } }.joinAll()
            }
        } finally {
            try {
                // dlouho žijící scope (aplikace) by jinak držel každou zastavenou skupinu
                scopeCompletion?.dispose()
                listener.stopped(this)
            } finally {
                stopCompleted.complete(Unit)
            }
        }
    }

    /**
     * Souběžný stop počká na první — jinak by se volající vrátil s běžícími procesy. Nečeká zevnitř
     * navázého cyklu (první stop joinuje cyklus, např. z whilePlaying), čekal by sám na sebe.
     */
    private suspend fun awaitStopped() {
        if (currentCoroutineContext()[GroupWork]?.group === this) return
        withContext(NonCancellable) { stopCompleted.await() }
    }

    private fun notify(block: () -> Unit) {
        notifier.launch {
            if (!isStopped) runCatching(block).onFailure { logger.error("Listener of process group $id failed", it) }
        }
    }

    override fun toString(): String = "ProcessGroup($id)"
}
