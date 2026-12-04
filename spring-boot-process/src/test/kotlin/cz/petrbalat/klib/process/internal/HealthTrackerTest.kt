package cz.petrbalat.klib.process.internal

import cz.petrbalat.klib.process.HealthCheck
import cz.petrbalat.klib.process.ProbeResult
import cz.petrbalat.klib.process.ProcessHealth
import cz.petrbalat.klib.process.responds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class HealthTrackerTest {

    @Test
    fun `úspěch nuluje řadu neúspěchů`() {
        val tracker = HealthTracker(failures = 3, startup = Duration.ZERO)

        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Healthy), tracker.record(ProbeResult.Healthy, 1.seconds))
        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Failing(1, "boom")), tracker.record(ProbeResult.Unhealthy("boom"), 2.seconds))
        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Failing(2)), tracker.record(ProbeResult.Unhealthy(), 3.seconds))
        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Healthy), tracker.record(ProbeResult.Healthy, 4.seconds))

        assertEquals(0, tracker.consecutiveFailures)
        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Failing(1)), tracker.record(ProbeResult.Unhealthy(), 5.seconds))
    }

    @Test
    fun `failures neúspěchů v řadě prohlásí proces za nezdravý, o jeden méně ne`() {
        val tracker = HealthTracker(failures = 3, startup = Duration.ZERO)
        tracker.record(ProbeResult.Healthy, 1.seconds)

        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Failing(1, "r1")), tracker.record(ProbeResult.Unhealthy("r1"), 2.seconds))
        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Failing(2, "r2")), tracker.record(ProbeResult.Unhealthy("r2"), 3.seconds))
        val unhealthy = assertIs<HealthTracker.Decision.Unhealthy>(tracker.record(ProbeResult.Unhealthy("r3"), 4.seconds))
        assertTrue("3" in unhealthy.reason)
        assertTrue("r3" in unhealthy.reason)
    }

    @Test
    fun `neúspěchy během rozběhu před prvním úspěchem se nepočítají`() {
        val tracker = HealthTracker(failures = 2, startup = 30.seconds)

        repeat(5) { i ->
            val decision = tracker.record(ProbeResult.Unhealthy("starting"), (i + 1).seconds)
            assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Starting), decision)
        }
        assertFalse(tracker.everHealthy)
        assertEquals(0, tracker.consecutiveFailures)

        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Healthy), tracker.record(ProbeResult.Healthy, 6.seconds))
        assertTrue(tracker.everHealthy)
    }

    @Test
    fun `bez úspěchu při uptime větší nebo rovném startup je proces nezdravý`() {
        val tracker = HealthTracker(failures = 3, startup = 10.seconds)

        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Starting), tracker.record(ProbeResult.Unhealthy(), 9.seconds))
        val decision = assertIs<HealthTracker.Decision.Unhealthy>(tracker.record(ProbeResult.Unhealthy("no port"), 10.seconds))
        assertTrue("10s" in decision.reason)
        assertTrue("no port" in decision.reason)
    }

    @Test
    fun `po prvním úspěchu se neúspěchy počítají i uvnitř okna rozběhu`() {
        val tracker = HealthTracker(failures = 2, startup = 30.seconds)

        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Healthy), tracker.record(ProbeResult.Healthy, 1.seconds))
        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Failing(1)), tracker.record(ProbeResult.Unhealthy(), 2.seconds))
        assertIs<HealthTracker.Decision.Unhealthy>(tracker.record(ProbeResult.Unhealthy(), 3.seconds))
    }

    @Test
    fun `startup ZERO počítá selhání od první sondy podle failures`() {
        val tracker = HealthTracker(failures = 3, startup = Duration.ZERO)

        assertFalse(tracker.inStartupGrace)
        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Failing(1)), tracker.record(ProbeResult.Unhealthy(), 1.seconds))
        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Failing(2)), tracker.record(ProbeResult.Unhealthy(), 2.seconds))
        assertIs<HealthTracker.Decision.Unhealthy>(tracker.record(ProbeResult.Unhealthy(), 3.seconds))
    }

    @Test
    fun `startup INFINITE před prvním úspěchem nevyprší a po úspěchu počítá normálně`() {
        val tracker = HealthTracker(failures = 2, startup = Duration.INFINITE)

        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Starting), tracker.record(ProbeResult.Unhealthy(), 10_000.seconds))
        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Healthy), tracker.record(ProbeResult.Healthy, 10_001.seconds))
        assertEquals(HealthTracker.Decision.Continue(ProcessHealth.Failing(1)), tracker.record(ProbeResult.Unhealthy(), 10_002.seconds))
        assertIs<HealthTracker.Decision.Unhealthy>(tracker.record(ProbeResult.Unhealthy(), 10_003.seconds))
    }

    @Test
    fun `Fatal ukončí běh okamžitě během Starting i po Healthy`() {
        val inStartup = HealthTracker(failures = 5, startup = 30.seconds)
        val startupFatal = assertIs<HealthTracker.Decision.Unhealthy>(inStartup.record(ProbeResult.Fatal("target crashed"), 1.seconds))
        assertEquals("target crashed", startupFatal.reason)

        val afterHealthy = HealthTracker(failures = 5, startup = 30.seconds)
        afterHealthy.record(ProbeResult.Healthy, 1.seconds)
        val healthyFatal = assertIs<HealthTracker.Decision.Unhealthy>(afterHealthy.record(ProbeResult.Fatal("idle"), 2.seconds))
        assertEquals("idle", healthyFatal.reason)
    }

    @Test
    fun `neplatné parametry HealthCheck vyhodí IllegalArgumentException a toString vypíše jen parametry`() {
        val probe = responds { true }
        assertFailsWith<IllegalArgumentException> { HealthCheck(probe, every = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { HealthCheck(probe, every = (-1).seconds) }
        assertFailsWith<IllegalArgumentException> { HealthCheck(probe, every = Duration.INFINITE) }
        assertFailsWith<IllegalArgumentException> { HealthCheck(probe, timeout = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { HealthCheck(probe, timeout = Duration.INFINITE) }
        assertFailsWith<IllegalArgumentException> { HealthCheck(probe, failures = 0) }
        assertFailsWith<IllegalArgumentException> { HealthCheck(probe, startup = (-1).seconds) }
        assertFailsWith<IllegalArgumentException> { HealthCheck(probe, startupEvery = Duration.ZERO) }
        assertFailsWith<IllegalArgumentException> { HealthCheck(probe, startupEvery = Duration.INFINITE) }

        val check = HealthCheck(probe, every = 10.seconds, timeout = 5.seconds, failures = 3, startup = 30.seconds, startupEvery = 1.seconds)
        val text = check.toString()
        assertTrue("every=10s" in text)
        assertTrue("startupEvery=1s" in text)
        assertFalse("responds" in text.lowercase())
    }
}
