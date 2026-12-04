package cz.petrbalat.klib.process

import cz.petrbalat.klib.process.internal.DefaultManagedProcess
import cz.petrbalat.klib.process.internal.DefaultProcessGroup
import cz.petrbalat.klib.process.internal.ProcessOutput
import cz.petrbalat.klib.process.internal.RestartPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

class ProcessDslTest {

    @TempDir
    lateinit var logs: File

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gaveUp = CopyOnWriteArrayList<String>()

    private val groups by lazy {
        processGroups {
            logsDirectory = logs
            gracefulStop = 1.seconds
            restart { maxRestarts = 3; delay = 10.milliseconds }
            onGaveUp { group, giveUp -> gaveUp += "${group.id}/${giveUp.name}" }
        }
    }

    @AfterEach
    fun tearDown() {
        groups.close()
        scope.cancel()
    }

    @Test
    fun `command - pevné argumenty, přepínače a volby`() {
        val socket: File? = null
        val command = command("mpv", "--fs") {
            option("--volume=", 50)
            flag("--mute", false)
            flag("--no-osc")
            option("--input-ipc-server=", socket?.path)
            option("--title", "Akce 1")
            arg(File("/media/a.mp4"))
        }
        assertEquals(listOf("mpv", "--fs", "--volume=50", "--no-osc", "--title", "Akce 1", "/media/a.mp4"), command)
        assertEquals(listOf("sudo", "-n", "systemctl", "restart", "x"), sudo(command("systemctl", "restart", "x")))
        assertEquals(listOf("sudo", "-n", "systemctl", "restart", "x"), sudo("systemctl", "restart", "x"))
        assertEquals(listOf("sudo", "-n", "mpv", "--fs"), sudo("mpv") { flag("--fs"); option("--title", null) })
    }

    @Test
    fun `sudo uvnitř builderu procesu`() {
        val spec = processSpec { command(sudo("/usr/bin/systemctl", "restart", "display")) }
        assertEquals(listOf("sudo", "-n", "/usr/bin/systemctl", "restart", "display"), spec.command)
        assertEquals("sudo", spec.name)
    }

    @Test
    fun `processSpec - výchozí hodnoty, env a úprava kopie politiky restartů`() {
        val spec = processSpec {
            command("/usr/bin/chromium", "--kiosk")
            env("DISPLAY", ":0")
            restart { maxRestarts = 10 }
        }
        assertEquals("chromium", spec.name)
        assertEquals(mapOf("DISPLAY" to ":0"), spec.environment)
        assertEquals(RestartPolicy(maxRestarts = 10), spec.restart)
        assertEquals(5.seconds, spec.gracefulStop)

        assertEquals(RestartPolicy.NEVER, processSpec { command("true"); noRestart() }.restart)
        assertFailsWith<IllegalStateException> { processSpec { name = "bez příkazu" } }
    }

    @Test
    @RequiresPidNamespace
    fun `start ve skupině dosadí výchozí hodnoty skupiny a log podle názvu`() = runBlocking {
        val group = groups.group("g-1", scope)
        try {
            val process = group.start { command("sleep", "10"); logToFile() }

            assertEquals("sleep", process.name)
            val spec = (process as DefaultManagedProcess).spec
            assertEquals(RestartPolicy(maxRestarts = 3, delay = 10.milliseconds), spec.restart)
            assertEquals(1.seconds, spec.gracefulStop)
            assertEquals(ProcessOutput.ToFile(File(logs, "sleep.log")), spec.output)
            assertTrue(spec.environment.isEmpty())
        } finally {
            group.stop()
        }
    }

    @Test
    @RequiresPidNamespace
    fun `onGaveUp procesu i registru dostanou vzdání se`() = runBlocking {
        val group = groups.group("g-2", scope)
        val processGaveUp = CompletableDeferred<GiveUp>()
        group.start("player") {
            command("sh", "-c", "exit 1")
            restart { maxRestarts = 0 }
            onGaveUp { processGaveUp.complete(it) }
        }

        assertEquals("player", withTimeout(5.seconds) { processGaveUp.await() }.name)
        assertEquals(listOf("g-2/player"), gaveUp)
        group.stop()
    }

    @Test
    @RequiresPidNamespace
    fun `withGroup zastaví skupinu na konci bloku`() = runBlocking {
        lateinit var process: ManagedProcess
        val result = groups.withGroup("w-1") {
            process = start { command("sleep", "1000") }
            assertIs<ProcessState.Running>(process.state.value)
            42
        }

        assertEquals(42, result)
        assertFalse(process.isAlive)
        assertNull(groups.find("w-1"))
    }

    @Test
    @RequiresPidNamespace
    fun `withGroup zastaví skupinu i při zrušení korutiny`() = runBlocking {
        val started = CompletableDeferred<ManagedProcess>()
        val action = scope.launch {
            groups.withGroup("w-2") {
                started.complete(start { command("sleep", "1000") })
                awaitCancellation()
            }
        }
        val process = withTimeout(5.seconds) { started.await() }

        action.cancelAndJoin()
        assertFalse(process.isAlive)
        assertNull(groups.find("w-2"))
    }

    @Test
    @RequiresPidNamespace
    fun `withGroup počká na dobíhající skupinu se stejným id`() = runBlocking {
        // předchozí běh akce ještě zastavuje proces, který ignoruje SIGTERM (gracefulStop 1 s)
        val previous = groups.group("action-42", scope)
        previous.start { command("sh", fixture("ignore-term.sh")) }
        val stopping = scope.launch { previous.stop() }
        waitUntil { previous.isStopped }

        groups.withGroup("action-42") {
            assertTrue(stopping.isCompleted)
            assertEquals(this, groups.find("action-42"))
        }
    }

    @Test
    @RequiresPidNamespace
    fun `restart v DSL mění kopii výchozí politiky skupiny`() = runBlocking {
        groups.withGroup("r-1") {
            val process = start {
                command("sleep", "10")
                restart { stableRun = 1.minutes }
            }
            assertEquals(
                RestartPolicy(maxRestarts = 3, delay = 10.milliseconds, stableRun = 1.minutes),
                (process as DefaultManagedProcess).spec.restart,
            )
        }
    }

    @Test
    fun `runProcess ve withGroup ponechá explicitní env`() = runBlocking {
        val output = groups.withGroup("run-1") {
            runProcess(listOf("sh", "-c", "printf \"\$APP_TAG\"")) { env("APP_TAG", "caller/value") }.output
        }
        assertEquals("caller/value", output)
    }

    @Test
    fun `output a logTo po logToFile přepíšou výstup procesu skupiny`() {
        val group = groups.group("dsl-output", scope) as DefaultProcessGroup
        val custom = File(logs, "custom.log")
        try {
            val discarded = GroupProcessBuilder(group.defaults.logsDirectory, group.defaults).apply {
                command("true")
                logToFile()
                discardOutput()
            }.build()
            assertEquals(ProcessOutput.Discard, discarded.output)

            val customLogged = GroupProcessBuilder(group.defaults.logsDirectory, group.defaults).apply {
                command("true")
                logToFile()
                logTo(custom)
            }.build()
            assertEquals(ProcessOutput.ToFile(custom), customLogged.output)

            val groupLogged = GroupProcessBuilder(group.defaults.logsDirectory, group.defaults).apply {
                command("true")
                logTo(custom)
                logToFile("override")
            }.build()
            assertEquals(ProcessOutput.ToFile(File(logs, "override.log")), groupLogged.output)
        } finally {
            runBlocking { group.stop() }
        }
    }

    @Test
    fun `group při výjimce v bloku skupinu zastaví a nezanechá ji v registru`() {
        assertFailsWith<IllegalStateException> {
            groups.group("rollback-1", scope) {
                error("selhání")
            }
        }
        assertNull(groups.find("rollback-1"))
        assertTrue(groups.groups.value.isEmpty())
    }

    @Test
    @RequiresPidNamespace
    fun `replaceGroup zastaví předchozí skupinu téhož id a založí novou`() = runBlocking {
        val first = groups.group("rep-1", scope) {
            start("first") { command("sleep", "1000") }
        }
        val second = groups.replaceGroup("rep-1", scope) {
            start("second") { command("sleep", "1000") }
        }

        assertTrue(first.isStopped)
        assertFalse(second.isStopped)
        assertEquals(second, groups.find("rep-1"))
        assertIs<ProcessState.Running>(second.state.value["second"])
        second.stop()
    }

    @Test
    fun `healthCheck a beforeStart v processSpec, skupině i segmentu, outputActivity vyžaduje log`() {
        var prepared = 0
        val spec = processSpec {
            command("sleep", "10")
            beforeStart { prepared++ }
            healthCheck(every = 2.seconds, timeout = 1.seconds, failures = 4, startup = 5.seconds, startupEvery = 500.milliseconds) { true }
        }
        assertNotNull(spec.health)
        assertEquals(2.seconds, spec.health.every)
        assertEquals(500.milliseconds, spec.health.startupEvery)
        spec.beforeStart?.invoke()
        assertEquals(1, prepared)

        val seg = segment(10.seconds) {
            command("mpv", "--fs", "/tmp/a.mp4")
            beforeStart { prepared++ }
            healthCheck(progresses { 1 }, every = 3.seconds)
        }
        assertEquals(3.seconds, seg.spec.health?.every)
        assertEquals(1.seconds, seg.spec.health?.startupEvery)
        seg.spec.beforeStart?.invoke()
        assertEquals(2, prepared)

        // outputActivity funguje před i po logTo / logToFile
        val log = File(logs, "out.log")
        val beforeLog = processSpec {
            command("true")
            healthCheck(outputActivity())
            logTo(log)
        }
        assertEquals(OutputActivityProbe, beforeLog.health?.probe)

        val group = groups.group("dsl-health", scope) as DefaultProcessGroup
        try {
            val groupWithLog = GroupProcessBuilder(group.defaults.logsDirectory, group.defaults).apply {
                command("true")
                logToFile("app")
                healthCheck(outputActivity())
            }.build()
            assertEquals(OutputActivityProbe, groupWithLog.health?.probe)
        } finally {
            runBlocking { group.stop() }
        }

        // bez logu musí sestavení selhat hned
        assertFailsWith<IllegalStateException> {
            processSpec {
                command("true")
                healthCheck(outputActivity())
            }
        }
        assertFailsWith<IllegalStateException> {
            segment(5.seconds) {
                command("true")
                healthCheck(outputActivity())
            }
        }
    }

    @Test
    fun `více beforeStart se zřetězí v pořadí registrace a withUnixSocket maže socket před startem i po probe close`() {
        val order = mutableListOf<String>()
        lateinit var sock: File
        val spec = processSpec {
            beforeStart { order += "first" }
            sock = withUnixSocket(prefix = "dsl-test", dir = logs) { file ->
                command("echo", file.path)
                healthCheck(outputActivity())
            }
            beforeStart { order += "second" }
            logTo(File(logs, "socket-app.log"))
        }

        assertTrue(sock.parentFile == logs)
        assertTrue(sock.name.startsWith("dsl-test-"))
        assertTrue(sock.name.endsWith(".sock"))
        assertTrue(spec.health?.probe?.containsOutputActivity() == true)

        sock.writeText("stale")
        spec.beforeStart?.invoke()
        assertFalse(sock.exists())
        assertEquals(listOf("first", "second"), order)

        val runProbe = spec.health.probe.attach(ProcessRun("dsl-test", File(logs, "socket-app.log"), ProcessHandle.current(), 0))
        sock.writeText("leftover")
        runProbe.close()
        assertFalse(sock.exists())
    }
}
