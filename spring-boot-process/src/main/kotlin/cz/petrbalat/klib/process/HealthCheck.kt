package cz.petrbalat.klib.process

import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Příčina ukončení nebo selhání běhu spravovaného procesu. */
enum class ExitCause(val tag: String) {
    Exited("exited"),
    LaunchFailed("launch_failed"),
    Unhealthy("unhealthy"),
}

/** Výsledek jedné kontroly zdraví spravovaného procesu. */
sealed interface ProbeResult {
    data object Healthy : ProbeResult

    data class Unhealthy(val reason: String? = null) : ProbeResult

    /** Deterministické selhání (např. pád rendereru) — okamžité ukončení běhu bez čekání na práh [HealthCheck.failures]. */
    data class Fatal(val reason: String) : ProbeResult
}

/**
 * Kontrola zdraví procesu — součást popisu procesu; null = jen hlídání konce procesu jako dosud.
 */
class HealthCheck(
    val probe: HealthProbe,
    /** prodleva mezi sondami po rozběhu (od konce jedné do začátku další) */
    val every: Duration = 10.seconds,
    /** sonda bez výsledku do limitu = neúspěch */
    val timeout: Duration = 5.seconds,
    /** neúspěchů v řadě → proces je nezdravý */
    val failures: Int = 3,
    /**
     * Rozběh: do prvního úspěchu se neúspěchy nepočítají (kromě [ProbeResult.Fatal]).
     * Bez úspěchu do [startup] od startu je proces nezdravý.
     * [Duration.ZERO] = počítá se hned od první sondy podle [failures], [Duration.INFINITE] = bez limitu rozběhu.
     */
    val startup: Duration = 30.seconds,
    /** prodleva mezi sondami během rozběhu (do prvního úspěchu) */
    val startupEvery: Duration = minOf(every, 1.seconds),
) {
    init {
        require(every.isPositive() && every.isFinite()) { "every must be positive and finite" }
        require(timeout.isPositive() && timeout.isFinite()) { "timeout must be positive and finite" }
        require(failures >= 1) { "failures must be >= 1" }
        require(!startup.isNegative()) { "startup must not be negative" }
        require(startupEvery.isPositive() && startupEvery.isFinite()) { "startupEvery must be positive and finite" }
    }

    override fun toString(): String =
        "HealthCheck(every=$every, timeout=$timeout, failures=$failures, startup=$startup, startupEvery=$startupEvery)"
}

/** Pro každý běh procesu (i po restartu) vzniká nová [RunProbe] — smí držet stav běhu a spojení. */
fun interface HealthProbe {
    fun attach(run: ProcessRun): RunProbe
}

/** Stavová sonda jednoho běhu procesu; watchdog po konci běhu vždy zavolá [close]. */
fun interface RunProbe : AutoCloseable {
    /** Výjimka nebo překročení [HealthCheck.timeout] se vyhodnotí jako [ProbeResult.Unhealthy]. */
    suspend fun check(): ProbeResult

    override fun close() {}
}

/** Jeden běh procesu, jak ho vidí sonda. */
class ProcessRun internal constructor(
    val name: String,
    val logFile: File?,
    /** wrapper `unshare`; strom namespace = `process.descendants()` */
    val process: ProcessHandle,
    val restarts: Int,
    private val startedAt: TimeMark = TimeSource.Monotonic.markNow(),
) {
    val pid: Long get() = process.pid()

    val uptime: Duration get() = startedAt.elapsedNow()
}

/** Stav zdraví běžícího procesu. */
sealed interface ProcessHealth {
    /** bez health checku, před startem, mezi restarty, po zastavení */
    data object Unchecked : ProcessHealth

    /** běží, sonda ještě neuspěla */
    data object Starting : ProcessHealth

    data object Healthy : ProcessHealth

    /** neúspěchy v řadě, zatím pod prahem */
    data class Failing(val failures: Int, val reason: String? = null) : ProcessHealth
}
