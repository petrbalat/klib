package cz.petrbalat.klib.process.internal

import cz.petrbalat.klib.process.ExitCause
import cz.petrbalat.klib.process.HealthCheck
import cz.petrbalat.klib.process.HealthProbe
import cz.petrbalat.klib.process.ProbeResult
import cz.petrbalat.klib.process.ProcessHealth
import cz.petrbalat.klib.process.ProcessSpecBuilder
import cz.petrbalat.klib.process.ProcessState
import cz.petrbalat.klib.process.RequiresPidNamespace
import cz.petrbalat.klib.process.RunProbe
import cz.petrbalat.klib.process.await
import cz.petrbalat.klib.process.fixture
import cz.petrbalat.klib.process.isPidAlive
import cz.petrbalat.klib.process.outputActivity
import cz.petrbalat.klib.process.processSpec
import cz.petrbalat.klib.process.responds
import cz.petrbalat.klib.process.waitUntil
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.measureTime

/**
 * Integrační testy kontroly zdraví ve watchdogu [DefaultManagedProcess].
 * Běží v reálném čase s PID namespace (`dockerTest`).
 */
@RequiresPidNamespace
class ManagedProcessHealthTest {

    @TempDir
    lateinit var dir: File

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var managed: DefaultManagedProcess? = null

    @AfterEach
    fun tearDown() {
        runBlocking { managed?.stop() }
        scope.cancel()
    }

    private fun startProcess(
        onStateChange: (ProcessState) -> Unit = {},
        block: ProcessSpecBuilder.() -> Unit,
    ): DefaultManagedProcess = DefaultManagedProcess(processSpec(block), scope, onStateChange)
        .also { managed = it; it.start() }

    @Test
    fun `zdravý proces se nerestartuje`() {
        val checks = AtomicInteger()
        val process = startProcess {
            command("sleep", "1000")
            gracefulStop = 150.milliseconds
            healthCheck(every = 50.milliseconds, startupEvery = 30.milliseconds, failures = 2, startup = 2.seconds) {
                checks.incrementAndGet()
                true
            }
        }

        process.health.await { it == ProcessHealth.Healthy }
        waitUntil { checks.get() >= 5 }
        assertEquals(0, assertIs<ProcessState.Running>(process.state.value).restarts)
        assertEquals(ProcessHealth.Healthy, process.health.value)
    }

    @Test
    fun `nezdravý proces watchdog zabije a restartuje včetně stromu forker_sh`() {
        val healthy = AtomicBoolean(true)
        val states = CopyOnWriteArrayList<ProcessState>()
        val process = startProcess(onStateChange = { states += it }) {
            command("sh", fixture("forker.sh"))
            gracefulStop = 150.milliseconds
            restart { maxRestarts = 3; delay = 40.milliseconds; stableRun = Duration.INFINITE }
            healthCheck(every = 60.milliseconds, startupEvery = 30.milliseconds, failures = 2, startup = 2.seconds) { run ->
                if (run.restarts == 0) healthy.get() else true
            }
        }

        process.health.await { it == ProcessHealth.Healthy }
        val root = ProcessHandle.of(assertIs<ProcessState.Running>(process.state.value).pid).get()
        waitUntil { root.descendants().count() >= 2 }
        val oldChildren = root.descendants().toList()

        healthy.set(false)

        val restarted = assertIs<ProcessState.Running>(process.state.await { it is ProcessState.Running && it.restarts == 1 })
        assertTrue(isPidAlive(restarted.pid))
        waitUntil { oldChildren.none { it.isAlive } }
        assertTrue(states.any { it == ProcessState.Restarting(1, 143, ExitCause.Unhealthy) }, "$states")
        process.health.await { it == ProcessHealth.Healthy }
    }

    @Test
    fun `ojedinělý neúspěch pod prahem nezabije`() {
        val healthy = AtomicBoolean(true)
        val process = startProcess {
            command("sleep", "1000")
            gracefulStop = 150.milliseconds
            healthCheck(every = 60.milliseconds, startupEvery = 30.milliseconds, failures = 2, startup = 2.seconds) {
                healthy.get()
            }
        }

        process.health.await { it == ProcessHealth.Healthy }
        healthy.set(false)
        process.health.await { it is ProcessHealth.Failing && it.failures == 1 }

        healthy.set(true)
        process.health.await { it == ProcessHealth.Healthy }
        assertEquals(0, assertIs<ProcessState.Running>(process.state.value).restarts)
    }

    @Test
    fun `neúspěchy během rozběhu před startup nezabijí a startupEvery rychle přepne na Healthy`() {
        val calls = AtomicInteger()
        val started = TimeSource.Monotonic.markNow()
        val process = startProcess {
            command("sleep", "1000")
            gracefulStop = 150.milliseconds
            restart { maxRestarts = 0 }
            healthCheck(every = 5.seconds, startupEvery = 40.milliseconds, failures = 1, startup = 2.seconds) {
                calls.incrementAndGet() >= 4
            }
        }

        process.health.await { it == ProcessHealth.Healthy }
        assertTrue(started.elapsedNow() < 1.seconds, "startupEvery musí rychle přepnout na Healthy")
        assertEquals(0, assertIs<ProcessState.Running>(process.state.value).restarts)
    }

    @Test
    fun `proces který se nerozběhne do startup se restartuje`() {
        val states = CopyOnWriteArrayList<ProcessState>()
        val process = startProcess(onStateChange = { states += it }) {
            command("sleep", "1000")
            gracefulStop = 150.milliseconds
            restart { maxRestarts = 2; delay = 40.milliseconds; stableRun = Duration.INFINITE }
            healthCheck(every = 5.seconds, startupEvery = 40.milliseconds, failures = 3, startup = 180.milliseconds) { run ->
                run.restarts >= 1
            }
        }

        process.state.await { it is ProcessState.Running && it.restarts == 1 }
        process.health.await { it == ProcessHealth.Healthy }
        val restarting = assertIs<ProcessState.Restarting>(states.first { it is ProcessState.Restarting })
        assertEquals(ExitCause.Unhealthy, restarting.cause)
    }

    @Test
    fun `ProbeResult Fatal zabije a restartuje okamžitě v Starting i po Healthy`() {
        val fatalAfterHealthy = AtomicBoolean(false)
        val probe = HealthProbe { run ->
            RunProbe {
                when {
                    run.restarts == 0 -> ProbeResult.Fatal("crashed during startup")
                    run.restarts == 1 && fatalAfterHealthy.get() -> ProbeResult.Fatal("renderer crashed")
                    else -> ProbeResult.Healthy
                }
            }
        }
        val states = CopyOnWriteArrayList<ProcessState>()
        val process = startProcess(onStateChange = { states += it }) {
            command("sleep", "1000")
            gracefulStop = 150.milliseconds
            restart { maxRestarts = 3; delay = 40.milliseconds; stableRun = Duration.INFINITE }
            healthCheck(probe, every = 50.milliseconds, startupEvery = 30.milliseconds, failures = 10, startup = 10.seconds)
        }

        // běh 0: Fatal ze Starting bez čekání na startup ani failures
        process.state.await { it is ProcessState.Running && it.restarts == 1 }
        process.health.await { it == ProcessHealth.Healthy }

        // běh 1: Fatal z Healthy bez čekání na failures=10
        fatalAfterHealthy.set(true)
        process.state.await { it is ProcessState.Running && it.restarts == 2 }
        process.health.await { it == ProcessHealth.Healthy }

        val causes = states.filterIsInstance<ProcessState.Restarting>().map { it.cause }
        assertEquals(listOf(ExitCause.Unhealthy, ExitCause.Unhealthy), causes)
    }

    @Test
    fun `visící blokující sonda je neúspěch, běží nejvýš jedna a neblokuje další běh`() {
        val activeRun0 = AtomicInteger()
        val maxConcurrentRun0 = AtomicInteger()
        val callsRun0 = AtomicInteger()

        val probe = HealthProbe { run ->
            RunProbe {
                if (run.restarts == 0) {
                    val current = activeRun0.incrementAndGet()
                    maxConcurrentRun0.accumulateAndGet(current, ::maxOf)
                    callsRun0.incrementAndGet()
                    try {
                        // blokující spánek ignoruje zrušení korutiny — visí mimo watchdog
                        Thread.sleep(5_000)
                    } finally {
                        activeRun0.decrementAndGet()
                    }
                    ProbeResult.Healthy
                } else {
                    ProbeResult.Healthy
                }
            }
        }

        val process = startProcess {
            command("sleep", "1000")
            gracefulStop = 150.milliseconds
            restart { maxRestarts = 2; delay = 30.milliseconds; stableRun = Duration.INFINITE }
            healthCheck(probe, every = 40.milliseconds, timeout = 80.milliseconds, failures = 2, startup = Duration.ZERO)
        }

        process.state.await { it is ProcessState.Running && it.restarts == 1 }
        process.health.await { it == ProcessHealth.Healthy }
        assertEquals(1, callsRun0.get(), "dokud předchozí sonda běží, další se nespustí")
        assertEquals(1, maxConcurrentRun0.get())
    }

    @Test
    fun `stop během visící sondy se vrátí hned`() {
        val entered = CompletableDeferred<Unit>()
        val probe = HealthProbe {
            RunProbe {
                entered.complete(Unit)
                Thread.sleep(5_000)
                ProbeResult.Healthy
            }
        }
        val process = startProcess {
            command("sleep", "1000")
            gracefulStop = 150.milliseconds
            healthCheck(probe, every = 30.milliseconds, startupEvery = 30.milliseconds, timeout = 5.seconds, startup = 10.seconds)
        }

        runBlocking { entered.await() }
        val took = measureTime { runBlocking { process.stop() } }
        assertTrue(took < 600.milliseconds, "stop nesmí čekat na visící sondu ($took)")
        assertEquals(ProcessState.Stopped, process.state.value)
        assertEquals(ProcessHealth.Unchecked, process.health.value)
    }

    @Test
    fun `výjimka ze sondy a z attach watchdog přežije a po prahu restartuje`() {
        val attachFailProcess = startProcess {
            command("sleep", "1000")
            gracefulStop = 150.milliseconds
            restart { maxRestarts = 2; delay = 30.milliseconds; stableRun = Duration.INFINITE }
            health = HealthCheck(
                probe = HealthProbe { run ->
                    if (run.restarts == 0) throw IllegalStateException("attach boom")
                    RunProbe { ProbeResult.Healthy }
                },
                every = 50.milliseconds,
                startupEvery = 30.milliseconds,
                failures = 2,
                startup = 2.seconds,
            )
        }
        attachFailProcess.state.await { it is ProcessState.Running && it.restarts == 1 }
        attachFailProcess.health.await { it == ProcessHealth.Healthy }
        runBlocking { attachFailProcess.stop() }

        val checkThrowProcess = startProcess {
            command("sleep", "1000")
            gracefulStop = 150.milliseconds
            restart { maxRestarts = 2; delay = 30.milliseconds; stableRun = Duration.INFINITE }
            healthCheck(every = 40.milliseconds, startupEvery = 30.milliseconds, failures = 2, startup = Duration.ZERO) { run ->
                if (run.restarts == 0) throw IllegalStateException("check boom")
                true
            }
        }
        checkThrowProcess.state.await { it is ProcessState.Running && it.restarts == 1 }
        checkThrowProcess.health.await { it == ProcessHealth.Healthy }
    }

    @Test
    fun `stop během sondování nastaví Stopped a Unchecked a sondu už nezavolá`() {
        val calls = AtomicInteger()
        val process = startProcess {
            command("sleep", "1000")
            gracefulStop = 150.milliseconds
            healthCheck(every = 40.milliseconds, startupEvery = 30.milliseconds, failures = 2, startup = 2.seconds) {
                calls.incrementAndGet()
                true
            }
        }
        process.health.await { it == ProcessHealth.Healthy }

        runBlocking { process.stop() }
        val callsAtStop = calls.get()
        assertEquals(ProcessState.Stopped, process.state.value)
        assertEquals(ProcessHealth.Unchecked, process.health.value)

        Thread.sleep(250)
        assertEquals(callsAtStop, calls.get())
    }

    @Test
    fun `RestartPolicy NEVER s nezdravým procesem přejde do GaveUp s cause Unhealthy`() {
        val gaveUps = CopyOnWriteArrayList<ProcessState.GaveUp>()
        val process = startProcess(onStateChange = { if (it is ProcessState.GaveUp) gaveUps += it }) {
            command("sh", fixture("forker.sh"))
            gracefulStop = 150.milliseconds
            noRestart()
            healthCheck(every = 50.milliseconds, startupEvery = 30.milliseconds, failures = 2, startup = 150.milliseconds) {
                false
            }
        }

        val root = ProcessHandle.of(assertIs<ProcessState.Running>(process.state.value).pid).get()
        waitUntil { root.descendants().count() >= 2 }
        val children = root.descendants().toList()

        process.state.await { it is ProcessState.GaveUp }
        Thread.sleep(200)
        assertEquals(listOf(ProcessState.GaveUp(0, ExitCause.Unhealthy)), gaveUps)
        assertEquals(ProcessHealth.Unchecked, process.health.value)
        waitUntil { children.none { it.isAlive } }
    }

    @Test
    fun `nezdravý proces ignorující SIGTERM dostane SIGKILL po gracefulStop a restartuje`() {
        val healthy = AtomicBoolean(true)
        val states = CopyOnWriteArrayList<ProcessState>()
        val process = startProcess(onStateChange = { states += it }) {
            command("sh", fixture("ignore-term.sh"))
            gracefulStop = 300.milliseconds
            restart { maxRestarts = 2; delay = 40.milliseconds; stableRun = Duration.INFINITE }
            healthCheck(every = 50.milliseconds, startupEvery = 30.milliseconds, failures = 2, startup = 2.seconds) { run ->
                if (run.restarts == 0) healthy.get() else true
            }
        }

        process.health.await { it == ProcessHealth.Healthy }
        Thread.sleep(150) // trap musí být nastavený
        val startedKill = TimeSource.Monotonic.markNow()
        healthy.set(false)

        process.state.await { it is ProcessState.Running && it.restarts == 1 }
        assertTrue(startedKill.elapsedNow() >= 300.milliseconds, "SIGKILL až po gracefulStop")
        val restarting = assertIs<ProcessState.Restarting>(states.first { it is ProcessState.Restarting })
        assertEquals(ExitCause.Unhealthy, restarting.cause)
        assertEquals(137, restarting.exitCode)
        process.health.await { it == ProcessHealth.Healthy }
    }

    @Test
    fun `RunProbe close se zavolá při pádu, Unhealthy, stop i GaveUp`() {
        val closedRuns = CopyOnWriteArrayList<Int>()
        val markerCrash = File(dir, "crashed-once")
        val probe = HealthProbe { run ->
            object : RunProbe {
                override suspend fun check(): ProbeResult = when (run.restarts) {
                    0 -> ProbeResult.Healthy // běh 0 sám spadne (Exited)
                    1 -> ProbeResult.Unhealthy("hang") // běh 1 zabije health check (Unhealthy)
                    else -> ProbeResult.Healthy // běh 2 ukončí stop()
                }

                override fun close() {
                    closedRuns += run.restarts
                }
            }
        }

        val process = startProcess {
            // běh 0 po chvíli sám spadne; další běhy žijí
            command("sh", "-c", "if [ ! -f '${markerCrash.path}' ]; then touch '${markerCrash.path}'; sleep 0.15; exit 2; fi; exec sleep 1000")
            gracefulStop = 150.milliseconds
            restart { maxRestarts = 4; delay = 40.milliseconds; stableRun = Duration.INFINITE }
            healthCheck(probe, every = 40.milliseconds, startupEvery = 30.milliseconds, failures = 2, startup = Duration.ZERO)
        }

        process.state.await { it is ProcessState.Running && it.restarts == 2 }
        process.health.await { it == ProcessHealth.Healthy }
        runBlocking { process.stop() }
        assertEquals(listOf(0, 1, 2), closedRuns)

        // ověření close() při GaveUp
        val gaveUpClosed = AtomicInteger()
        val neverProbe = HealthProbe {
            object : RunProbe {
                override suspend fun check(): ProbeResult = ProbeResult.Unhealthy("nope")
                override fun close() {
                    gaveUpClosed.incrementAndGet()
                }
            }
        }
        val gaveUpProc = DefaultManagedProcess(
            processSpec {
                command("sleep", "1000")
                gracefulStop = 100.milliseconds
                noRestart()
                healthCheck(neverProbe, every = 40.milliseconds, startupEvery = 30.milliseconds, failures = 1, startup = Duration.ZERO)
            },
            scope,
        ).also { managed = it; it.start() }

        gaveUpProc.state.await { it is ProcessState.GaveUp }
        assertEquals(1, gaveUpClosed.get())
    }

    @Test
    fun `beforeStart se zavolá před prvním startem i před každým restartem`() {
        val lockFile = File(dir, "stale.lock")
        val beforeCount = AtomicInteger()
        val process = startProcess {
            // kdyby beforeStart nesmazal lockFile, druhý start by okamžitě spadl s exit 9
            command("sh", "-c", "test ! -f '${lockFile.path}' || exit 9; touch '${lockFile.path}'; exec sleep 1000")
            gracefulStop = 100.milliseconds
            restart { maxRestarts = 2; delay = 30.milliseconds; stableRun = Duration.INFINITE }
            beforeStart {
                beforeCount.incrementAndGet()
                lockFile.delete()
            }
            healthCheck(every = 40.milliseconds, startupEvery = 30.milliseconds, failures = 1, startup = 1.seconds) { run ->
                run.restarts >= 1
            }
        }

        process.state.await { it is ProcessState.Running && it.restarts == 1 }
        process.health.await { it == ProcessHealth.Healthy }
        assertEquals(2, beforeCount.get())
    }

    @Test
    fun `resetIfStable při nedosažení Healthy (startup větší než stableRun) nevynuluje budget`() {
        val states = CopyOnWriteArrayList<ProcessState>()
        val process = startProcess(onStateChange = { states += it }) {
            command("sleep", "1000")
            gracefulStop = 100.milliseconds
            // každý běh vydrží >= 160 ms (> stableRun 80 ms), ale nikdy nebyl Healthy → nesmí vynulovat
            restart { maxRestarts = 1; delay = 30.milliseconds; stableRun = 80.milliseconds }
            healthCheck(every = 40.milliseconds, startupEvery = 40.milliseconds, failures = 1, startup = 160.milliseconds) {
                false
            }
        }

        val gaveUp = assertIs<ProcessState.GaveUp>(process.state.await { it is ProcessState.GaveUp })
        assertEquals(1, gaveUp.restarts)
        assertEquals(ExitCause.Unhealthy, gaveUp.cause)
        assertEquals(1, states.filterIsInstance<ProcessState.Restarting>().size)
    }

    @Test
    fun `resetIfStable při zdravém běhu alespoň stableRun před zamrznutím vynuluje budget`() {
        val restartsSeen = CopyOnWriteArrayList<ProcessState.Restarting>()
        val process = startProcess(onStateChange = { if (it is ProcessState.Restarting) restartsSeen += it }) {
            command("sleep", "1000")
            gracefulStop = 100.milliseconds
            restart { maxRestarts = 1; delay = 30.milliseconds; stableRun = 180.milliseconds }
            healthCheck(every = 40.milliseconds, startupEvery = 30.milliseconds, failures = 2, startup = 1.seconds) { run ->
                // v každém běhu je proces min. ~260 ms prokazatelně Healthy (> 180 ms), pak zamrzne
                run.uptime < 300.milliseconds
            }
        }

        waitUntil(10.seconds) { restartsSeen.size >= 3 }
        assertTrue(restartsSeen.all { it.restarts == 1 && it.cause == ExitCause.Unhealthy }, "$restartsSeen")
    }

    @Test
    fun `pád procesu s health checkem má cause Exited a rychlý exit při Unhealthy vždy cause Unhealthy`() {
        val crashedStates = CopyOnWriteArrayList<ProcessState>()
        val crashing = startProcess(onStateChange = { crashedStates += it }) {
            command("sh", "-c", "sleep 0.15; exit 2")
            gracefulStop = 100.milliseconds
            restart { maxRestarts = 1; delay = 30.milliseconds; stableRun = Duration.INFINITE }
            healthCheck(every = 40.milliseconds, startupEvery = 30.milliseconds, failures = 3, startup = 2.seconds) { true }
        }
        crashing.state.await { it is ProcessState.GaveUp }
        val crashRestart = assertIs<ProcessState.Restarting>(crashedStates.first { it is ProcessState.Restarting })
        assertEquals(2, crashRestart.exitCode)
        assertEquals(ExitCause.Exited, crashRestart.cause)
        runBlocking { crashing.stop() }

        // sleep 1000 umírá na SIGTERM téměř okamžitě — select musí spolehlivě hlásit Unhealthy bez race s onExit
        val unhealthyStates = CopyOnWriteArrayList<ProcessState.Restarting>()
        val unhealthy = startProcess(onStateChange = { if (it is ProcessState.Restarting) unhealthyStates += it }) {
            command("sleep", "1000")
            gracefulStop = 300.milliseconds
            restart { maxRestarts = 5; delay = 30.milliseconds; stableRun = Duration.INFINITE }
            healthCheck(every = 40.milliseconds, startupEvery = 30.milliseconds, failures = 1, startup = Duration.ZERO) { false }
        }
        unhealthy.state.await { it is ProcessState.GaveUp }
        assertEquals(5, unhealthyStates.size)
        assertTrue(unhealthyStates.all { it.cause == ExitCause.Unhealthy }, "$unhealthyStates")
    }

    @Test
    fun `průběh health - Unchecked, Starting, Healthy, Failing, Unchecked při Restarting a Stopped`() {
        val step = AtomicInteger(0)
        val probe = HealthProbe { run ->
            RunProbe {
                if (run.restarts == 0) {
                    when (step.get()) {
                        0 -> ProbeResult.Healthy
                        1 -> ProbeResult.Unhealthy("blip")
                        else -> ProbeResult.Unhealthy("dead")
                    }
                } else {
                    ProbeResult.Healthy
                }
            }
        }
        val history = CopyOnWriteArrayList<ProcessHealth>()
        val spec = processSpec {
            command("sleep", "1000")
            gracefulStop = 150.milliseconds
            restart { maxRestarts = 2; delay = 40.milliseconds; stableRun = Duration.INFINITE }
            healthCheck(probe, every = 50.milliseconds, startupEvery = 30.milliseconds, failures = 2, startup = 2.seconds)
        }
        val process = DefaultManagedProcess(spec, scope).also { managed = it }
        val collector = scope.launch(Dispatchers.Unconfined) {
            process.health.collect { if (history.lastOrNull() != it) history += it }
        }

        try {
            assertEquals(ProcessHealth.Unchecked, process.health.value)
            process.start()
            assertEquals(ProcessHealth.Starting, process.health.value)

            process.health.await { it == ProcessHealth.Healthy }
            step.set(1)
            process.health.await { it is ProcessHealth.Failing && it.failures == 1 }
            step.set(2)

            process.state.await { it is ProcessState.Running && it.restarts == 1 }
            process.health.await { it == ProcessHealth.Healthy }
            runBlocking { process.stop() }

            assertEquals(
                listOf(
                    ProcessHealth.Unchecked,
                    ProcessHealth.Starting,
                    ProcessHealth.Healthy,
                    ProcessHealth.Failing(1, "blip"),
                    ProcessHealth.Unchecked,
                    ProcessHealth.Starting,
                    ProcessHealth.Healthy,
                    ProcessHealth.Unchecked,
                ),
                history,
            )
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun `skutečné zamrznutí heartbeat_sh (SIGSTOP) pozná outputActivity a watchdog ho restartuje`() {
        val log = File(dir, "heartbeat.log")
        val states = CopyOnWriteArrayList<ProcessState>()
        val process = startProcess(onStateChange = { states += it }) {
            command("sh", fixture("heartbeat.sh"))
            logTo(log)
            gracefulStop = 150.milliseconds
            restart { maxRestarts = 2; delay = 40.milliseconds; stableRun = Duration.INFINITE }
            healthCheck(
                outputActivity(),
                every = 100.milliseconds,
                timeout = 200.milliseconds,
                failures = 2,
                startup = 2.seconds,
                startupEvery = 50.milliseconds,
            )
        }

        process.health.await { it == ProcessHealth.Healthy }
        val main = process.namespaceMain()
        sendSignal(main.pid(), "STOP")
        assertTrue(process.isAlive, "zastavený proces musí být pro watchdog dál živý")

        process.state.await(10.seconds) { it is ProcessState.Running && it.restarts == 1 }
        process.health.await { it == ProcessHealth.Healthy }
        assertFalse(main.isAlive)
        assertTrue(states.any { it is ProcessState.Restarting && it.cause == ExitCause.Unhealthy }, "$states")

        val lenBefore = log.length()
        waitUntil { log.length() > lenBefore }
    }
}
