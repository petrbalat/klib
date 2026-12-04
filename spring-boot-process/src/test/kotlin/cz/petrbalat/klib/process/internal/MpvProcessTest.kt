package cz.petrbalat.klib.process.internal

import cz.petrbalat.klib.process.ExitCause
import cz.petrbalat.klib.process.HealthCheck
import cz.petrbalat.klib.process.ProcessHealth
import cz.petrbalat.klib.process.ProcessState
import cz.petrbalat.klib.process.RequiresDockerTestImage
import cz.petrbalat.klib.process.await
import cz.petrbalat.klib.process.progresses
import cz.petrbalat.klib.process.queryUnixSocket
import cz.petrbalat.klib.process.waitUntil
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Skutečné `mpv` v headless módu (`--vo=null --ao=null`) s `--input-ipc-server` nad Unix domain socketem
 * (pure JDK `UnixDomainSocketAddress` + neblokující `SocketChannel`).
 */
@RequiresDockerTestImage
class MpvProcessTest {

    @TempDir
    lateinit var dir: File

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val processes = mutableListOf<DefaultManagedProcess>()

    @AfterEach
    fun tearDown() {
        runBlocking { processes.asReversed().forEach { runCatching { it.stop() } } }
        scope.cancel()
    }

    @Test
    fun `zdravé přehrávání mpv - time-pos postupuje a proces se nerestartuje`() {
        val socket = File(dir, "mpv-ok.sock")
        val checks = AtomicInteger()
        val managed = startMpv("mpv-healthy", socket) {
            val pos = mpvTimePos(socket, timeout = 300.milliseconds)
            if (pos != null) checks.incrementAndGet()
            pos
        }

        managed.health.await(15.seconds) { it == ProcessHealth.Healthy }
        waitUntil(10.seconds) { checks.get() >= 4 }
        assertEquals(0, (managed.state.value as? ProcessState.Running)?.restarts)
        assertEquals(ProcessHealth.Healthy, managed.health.value)
    }

    @Test
    fun `zastavený obraz při živém mpv (pauza přes IPC) pozná progresses a watchdog mpv restartuje`() {
        val socket = File(dir, "mpv-pause.sock")
        val states = CopyOnWriteArrayList<ProcessState>()
        val managed = startMpv("mpv-pause", socket, onStateChange = { states += it }) {
            mpvTimePos(socket, timeout = 300.milliseconds)
        }

        managed.health.await(15.seconds) { it == ProcessHealth.Healthy }
        val firstPid = managed.namespaceMain("mpv").pid()

        // proces žije a IPC odpovídá, ale time-pos stojí (simulace zamrzlého streamu/dekodéru)
        val paused = mpvIpcCommand(socket, """{"command":["set_property","pause",true]}""", timeout = 500.milliseconds)
        assertNotNull(paused)
        assertTrue(Regex(""""error"\s*:\s*"success"""").containsMatchIn(paused), "pause command: $paused")

        managed.state.await(15.seconds) { it is ProcessState.Running && it.restarts == 1 }
        managed.health.await(15.seconds) { it == ProcessHealth.Healthy }

        val restarting = states.filterIsInstance<ProcessState.Restarting>().single()
        assertEquals(ExitCause.Unhealthy, restarting.cause)
        assertTrue(restarting.exitCode != 137, "živé mpv musí skončit čistě na SIGTERM bez SIGKILL (exit=${restarting.exitCode})")
        assertFalse(ProcessHandle.of(firstPid).map { it.isAlive }.orElse(false))

        // nový běh dál normálně postupuje
        val pos1 = mpvTimePos(socket, 500.milliseconds)!!
        Thread.sleep(300)
        val pos2 = mpvTimePos(socket, 500.milliseconds)!!
        assertTrue(pos2 > pos1, "nový běh musí přehrávat ($pos1 -> $pos2)")
    }

    @Test
    fun `zamrzlý proces mpv (SIGSTOP) pozná IPC sonda a watchdog mpv restartuje`() {
        val socket = File(dir, "mpv-stop.sock")
        val states = CopyOnWriteArrayList<ProcessState>()
        val managed = startMpv("mpv-stop", socket, onStateChange = { states += it }) {
            mpvTimePos(socket, timeout = 250.milliseconds)
        }

        managed.health.await(15.seconds) { it == ProcessHealth.Healthy }
        val main = managed.namespaceMain("mpv")

        sendSignal(main.pid(), "STOP")
        assertTrue(managed.isAlive)

        managed.state.await(15.seconds) { it is ProcessState.Running && it.restarts == 1 }
        managed.health.await(15.seconds) { it == ProcessHealth.Healthy }
        assertFalse(main.isAlive)

        val restarting = states.filterIsInstance<ProcessState.Restarting>().single()
        assertEquals(ExitCause.Unhealthy, restarting.cause)
        assertEquals(137, restarting.exitCode)
    }

    private fun startMpv(
        name: String,
        socket: File,
        onStateChange: (ProcessState) -> Unit = {},
        sample: suspend () -> Any?,
    ): DefaultManagedProcess = DefaultManagedProcess(
        ProcessSpec(
            command = listOf(
                "mpv",
                "--no-config",
                "--vo=null",
                "--ao=null",
                "--really-quiet",
                "--input-ipc-server=${socket.path}",
                "av://lavfi:testsrc=duration=60:size=160x120:rate=10",
            ),
            name = name,
            output = ProcessOutput.ToFile(File(dir, "$name.log")),
            restart = RestartPolicy(maxRestarts = 2, delay = 100.milliseconds, stableRun = Duration.INFINITE),
            gracefulStop = 500.milliseconds,
            health = HealthCheck(
                probe = progresses { sample() },
                every = 200.milliseconds,
                timeout = 300.milliseconds,
                failures = 2,
                startup = 10.seconds,
                startupEvery = 100.milliseconds,
            ),
            beforeStart = { socket.delete() },
        ),
        scope,
        onStateChange,
    ).also { processes += it; it.start() }

    private fun mpvTimePos(socket: File, timeout: Duration): Double? {
        val line = runCatching {
            mpvIpcCommand(socket, """{"command":["get_property","time-pos"]}""", timeout)
        }.getOrNull() ?: return null
        if (!Regex(""""error"\s*:\s*"success"""").containsMatchIn(line)) return null
        return Regex(""""data"\s*:\s*([+-]?\d+(?:\.\d+)?(?:[eE][+-]?\d+)?)""").find(line)?.groupValues?.get(1)?.toDoubleOrNull()
    }

    private fun mpvIpcCommand(socket: File, commandJson: String, timeout: Duration): String? = runCatching {
        runBlocking {
            queryUnixSocket(socket, commandJson, timeout) { line ->
                line.takeIf { "\"error\"" in it }
            }
        }
    }.getOrNull()
}
