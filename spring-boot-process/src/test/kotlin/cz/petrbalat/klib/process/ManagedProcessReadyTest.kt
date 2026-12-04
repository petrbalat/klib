package cz.petrbalat.klib.process

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

class ManagedProcessReadyTest {

    private class FakeManagedProcess : ManagedProcess {
        override val name = "fake"
        override val state = MutableStateFlow<ProcessState>(ProcessState.Idle)
        override val health = MutableStateFlow<ProcessHealth>(ProcessHealth.Unchecked)
        override val isAlive: Boolean get() = state.value is ProcessState.Running
        override suspend fun stop() {
            state.value = ProcessState.Stopped
        }
    }

    @Test
    fun `isReady platí pouze pro živý proces ve stavu Healthy nebo Unchecked`() {
        val process = FakeManagedProcess()
        assertFalse(process.isReady)

        process.state.value = ProcessState.Running(1, 0)
        assertTrue(process.isReady)

        process.health.value = ProcessHealth.Starting
        assertFalse(process.isReady)

        process.health.value = ProcessHealth.Healthy
        assertTrue(process.isReady)

        process.health.value = ProcessHealth.Failing(1, "blip")
        assertFalse(process.isReady)

        process.state.value = ProcessState.Restarting(1, 1)
        process.health.value = ProcessHealth.Healthy
        assertFalse(process.isReady)
    }

    @Test
    fun `onEachReady čeká na Healthy, přeskočí pád při Starting, zruší běžící blok při restartu a skončí po Stopped`() = runBlocking {
        val process = FakeManagedProcess()
        val started = CopyOnWriteArrayList<Int>()
        val cancelled = AtomicInteger()
        val firstBlockStarted = CompletableDeferred<Unit>()

        val job = launch {
            process.onEachReady { running ->
                started += running.restarts
                if (running.restarts == 0) {
                    firstBlockStarted.complete(Unit)
                    try {
                        delay(10_000)
                    } catch (e: CancellationException) {
                        cancelled.incrementAndGet()
                        throw e
                    }
                }
            }
        }

        // Běh 0: Starting → nespustí se až do Healthy
        process.health.value = ProcessHealth.Starting
        process.state.value = ProcessState.Running(10, 0)
        delay(40.milliseconds)
        assertEquals(emptyList(), started)

        process.health.value = ProcessHealth.Healthy
        firstBlockStarted.await()
        assertEquals(listOf(0), started)

        // Přechod do Restarting zruší rozběhlý blok z běhu 0
        process.health.value = ProcessHealth.Unchecked
        process.state.value = ProcessState.Restarting(1, 1)
        delay(40.milliseconds)
        assertEquals(1, cancelled.get())

        // Běh 1: spadne ještě ve Starting → nespustí se
        process.health.value = ProcessHealth.Starting
        process.state.value = ProcessState.Running(11, 1)
        delay(30.milliseconds)
        process.health.value = ProcessHealth.Unchecked
        process.state.value = ProcessState.Restarting(2, 1, ExitCause.Unhealthy)
        delay(30.milliseconds)
        assertEquals(listOf(0), started)

        // Běh 2: dosáhne Healthy → spustí se znovu; pak Stopped ukončí onEachReady
        process.health.value = ProcessHealth.Starting
        process.state.value = ProcessState.Running(12, 2)
        delay(30.milliseconds)
        process.health.value = ProcessHealth.Healthy
        delay(40.milliseconds)
        assertEquals(listOf(0, 2), started)

        process.stop()
        job.join()
    }

    @Test
    fun `onEachReady při Unchecked spustí blok ihned a skončí při GaveUp`() = runBlocking {
        val process = FakeManagedProcess()
        val runs = CopyOnWriteArrayList<Int>()

        val job = launch {
            process.onEachReady { runs += it.restarts }
        }

        process.state.value = ProcessState.Running(100, 0)
        delay(40.milliseconds)
        assertEquals(listOf(0), runs)

        process.state.value = ProcessState.GaveUp(1, ExitCause.Exited)
        job.join()
    }
}
