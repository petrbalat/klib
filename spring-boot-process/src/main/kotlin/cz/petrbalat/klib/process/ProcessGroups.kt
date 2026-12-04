package cz.petrbalat.klib.process

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformWhile
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Watchdog vyčerpal restarty. Strukturovaná informace — text pro uživatele si sestaví aplikace. */
data class GiveUp(
    val name: String,
    val restarts: Int,
    val logFile: File? = null,
    val cause: ExitCause = ExitCause.Exited,
)

/** Stav procesu pro UI a testy (čekání na [Running] místo pollingu). */
sealed interface ProcessState {
    /** před spuštěním procesu */
    data object Idle : ProcessState

    data class Running(val pid: Long, val restarts: Int) : ProcessState

    /** čeká na další restart číslo [restarts]; [exitCode] null = selhalo spuštění */
    data class Restarting(
        val restarts: Int,
        val exitCode: Int?,
        val cause: ExitCause = ExitCause.Exited,
    ) : ProcessState

    /** vyčerpán limit restartů */
    data class GaveUp(
        val restarts: Int,
        val cause: ExitCause = ExitCause.Exited,
    ) : ProcessState

    /** [ManagedProcess.stop] nebo zrušený scope */
    data object Stopped : ProcessState
}

/**
 * Watchdog procesu skupiny vyčerpal restarty. Publikuje se sekvenčně mimo watchdog — listener smí
 * skupinu zastavit (i přes `runBlocking`). Po `ProcessGroup.stop()` se už nepublikuje.
 */
class ProcessGaveUpEvent(val owner: String, val groupId: String, val giveUp: GiveUp) {
    override fun toString(): String = "ProcessGaveUpEvent(owner=$owner, groupId=$groupId, giveUp=$giveUp)"
}

/**
 * Proces skupiny spadl nebo byl ukončen jako nezdravý a watchdog ho restartuje ([restarts]. restart; [exitCode] null = selhalo spuštění).
 * Publikuje se sekvenčně mimo watchdog.
 */
class ProcessRestartedEvent(
    val owner: String,
    val groupId: String,
    val name: String,
    val restarts: Int,
    val exitCode: Int?,
    val cause: ExitCause = ExitCause.Exited,
) {
    override fun toString(): String =
        "ProcessRestartedEvent(owner=$owner, groupId=$groupId, name=$name, restarts=$restarts, exitCode=$exitCode, cause=$cause)"
}

/**
 * Ovládací handle spuštěného spravovaného procesu s watchdogem v odděleném PID namespace.
 */
interface ManagedProcess {
    val name: String
    val state: StateFlow<ProcessState>
    val health: StateFlow<ProcessHealth>
    val isAlive: Boolean

    /** Zruší watchdog a počká na ukončení aktuálního PID namespace. */
    suspend fun stop()
}

/**
 * Proces žije a pokud má zapnutou kontrolu zdraví, je ve stavu [ProcessHealth.Healthy]
 * (není v rozběhu [ProcessHealth.Starting] ani v sérii selhání [ProcessHealth.Failing]).
 */
val ManagedProcess.isReady: Boolean
    get() = isAlive && (health.value == ProcessHealth.Healthy || health.value == ProcessHealth.Unchecked)

/**
 * Spustí [block] při každém běhu procesu (včetně restartů), jakmile je proces připravený
 * ([ProcessHealth.Healthy], nebo ihned bez kontroly zdraví). Při konci běhu, restartu nebo [ManagedProcess.stop]
 * běžící [block] zruší; po [ProcessState.Stopped] nebo [ProcessState.GaveUp] normálně skončí.
 */
suspend fun ManagedProcess.onEachReady(block: suspend (ProcessState.Running) -> Unit) {
    state.transformWhile { current ->
        emit(current)
        current !is ProcessState.Stopped && current !is ProcessState.GaveUp
    }.collectLatest { current ->
        if (current !is ProcessState.Running) return@collectLatest
        if (health.value != ProcessHealth.Unchecked) {
            health.first { it == ProcessHealth.Healthy }
        }
        if (state.value != current) return@collectLatest
        block(current)
    }
}

/**
 * Procesy jedné jednotky práce (instance akce, ladicí běh…); jejich watchdogy běží v přiřazeném `scope`.
 * [stop] zastaví spuštěné procesy a navázanou práci. Každý spravovaný proces má vlastní PID namespace.
 */
@ProcessDsl
interface ProcessGroup {
    val id: String

    /** stav procesů skupiny podle [ManagedProcess.name]; Stopped procesy zůstávají do [stop] skupiny */
    val state: StateFlow<Map<String, ProcessState>>

    val isStopped: Boolean

    /** `<logsDirectory>/<name>.log`; vyžaduje `klib.process.logs-directory` */
    fun logFile(name: String): File

    /**
     * Spustí proces skupiny popsaný v [block]; výchozí hodnoty z `klib.process.*`.
     * [name] je klíč ve skupině, null = název binárky.
     */
    fun start(name: String? = null, block: GroupProcessBuilder.() -> Unit): ManagedProcess

    /** Jednorázový příkaz navázaný na skupinu — [stop] ho zruší a počká na jeho konec. */
    suspend fun runProcess(executable: String, vararg args: String, block: RunProcessBuilder.() -> Unit = {}): ProcessResult

    /** Jednorázový příkaz navázaný na skupinu — [stop] ho zruší a počká na jeho konec. */
    suspend fun runProcess(command: List<String>, block: RunProcessBuilder.() -> Unit = {}): ProcessResult

    /** Spustí cyklus segmentů na pozadí ve scope skupiny; [stop] skupiny cyklus nejdřív zastaví. */
    fun startCycle(
        name: String,
        minSegment: Duration = 5.seconds,
        emptyRetry: Duration = 30.seconds,
        segments: suspend () -> List<Segment>,
    ): ProcessCycle

    /**
     * Cyklus segmentů skupiny v aktuální korutině — běží, dokud ji nikdo nezruší nebo se nezastaví skupina (pak se vrátí).
     */
    suspend fun playCycle(
        name: String,
        minSegment: Duration = 5.seconds,
        emptyRetry: Duration = 30.seconds,
        segments: suspend () -> List<Segment>,
    )

    /** Stop navázaných cyklů a všech spuštěných procesů. Doběhne i ve zrušené korutině. */
    suspend fun stop()
}

/**
 * Továrna a registr skupin procesů; bez Springu přes `processGroups { }`, ve Spring Bootu bean z autokonfigurace (`klib.process.*`).
 * [close] zastaví skupiny, které aplikace nezastavila.
 */
interface ProcessGroups : AutoCloseable {
    /** živé skupiny — po `stop()` se z registru odeberou */
    val groups: StateFlow<Map<String, ProcessGroup>>

    fun find(id: String): ProcessGroup?

    /**
     * Založí skupinu s watchdogy ve [scope] a vykoná na ní [block]. Při výjimce v [block] skupinu zastaví,
     * takže nezůstane viset v registru.
     */
    fun group(id: String, scope: CoroutineScope, block: ProcessGroup.() -> Unit = {}): ProcessGroup

    /**
     * Zastaví případnou předchozí skupinu téhož [id], založí novou ve [scope] a vykoná [block].
     * Při výjimce v [block] novou skupinu zastaví.
     */
    suspend fun replaceGroup(id: String, scope: CoroutineScope, block: ProcessGroup.() -> Unit = {}): ProcessGroup

    /**
     * Skupina na dobu [block]: vytvoří ji, spustí blok a ve `finally` zastaví — i při zrušení a výjimce.
     * Zastavuje-li se ještě skupina se stejným id, počká na ni; živá skupina se stejným id → [IllegalArgumentException].
     */
    suspend fun <T> withGroup(id: String, block: suspend ProcessGroup.() -> T): T
}
