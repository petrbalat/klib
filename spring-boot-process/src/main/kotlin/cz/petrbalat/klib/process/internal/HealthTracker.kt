package cz.petrbalat.klib.process.internal

import cz.petrbalat.klib.process.ProbeResult
import cz.petrbalat.klib.process.ProcessHealth
import kotlin.time.Duration

/**
 * Vyhodnocení výsledků sondy zdraví proti prahům rozběhu a selhání — bez procesů a hodin, testovatelné jednotkově.
 * Jedna instance na jeden běh procesu.
 */
internal class HealthTracker(
    private val failures: Int,
    private val startup: Duration,
) {
    init {
        require(failures >= 1) { "failures must be >= 1" }
        require(!startup.isNegative()) { "startup must not be negative" }
    }

    var everHealthy: Boolean = false
        private set

    var consecutiveFailures: Int = 0
        private set

    var current: ProcessHealth = ProcessHealth.Starting
        private set

    val inStartupGrace: Boolean get() = !everHealthy && startup.isPositive()

    sealed interface Decision {
        data class Continue(val health: ProcessHealth) : Decision
        data class Unhealthy(val reason: String) : Decision
    }

    fun record(result: ProbeResult, uptime: Duration): Decision = when (result) {
        ProbeResult.Healthy -> {
            everHealthy = true
            consecutiveFailures = 0
            current = ProcessHealth.Healthy
            Decision.Continue(current)
        }

        is ProbeResult.Fatal -> Decision.Unhealthy(result.reason)

        is ProbeResult.Unhealthy -> handleUnhealthy(result.reason, uptime)
    }

    private fun handleUnhealthy(reason: String?, uptime: Duration): Decision {
        val detail = reason?.let { ": $it" }.orEmpty()
        if (inStartupGrace) {
            if (uptime < startup) {
                current = ProcessHealth.Starting
                return Decision.Continue(current)
            }
            return Decision.Unhealthy("did not become healthy within $startup$detail")
        }

        consecutiveFailures++
        if (consecutiveFailures >= failures) {
            return Decision.Unhealthy("failed $consecutiveFailures consecutive health checks$detail")
        }
        current = ProcessHealth.Failing(consecutiveFailures, reason)
        return Decision.Continue(current)
    }
}
