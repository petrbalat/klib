package cz.petrbalat.klib.process.internal

import cz.petrbalat.klib.process.ExitCause
import cz.petrbalat.klib.process.HealthCheck
import cz.petrbalat.klib.process.HealthProbe
import cz.petrbalat.klib.process.ProbeResult
import cz.petrbalat.klib.process.ProcessHealth
import cz.petrbalat.klib.process.ProcessState
import cz.petrbalat.klib.process.RequiresDockerTestImage
import cz.petrbalat.klib.process.RunProbe
import cz.petrbalat.klib.process.await
import cz.petrbalat.klib.process.waitUntil

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.WebSocket
import java.nio.file.Files
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Skutečné Chromium s kiosk volbami CDC (bez Waylandu → `--headless`) — strom browser/zygote/renderer,
 * vlastní SIGTERM handler, ProcessSingleton v profilu a CDP sonda zdraví přes WebSocket.
 */
@RequiresDockerTestImage
class ChromiumProcessTest {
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
    fun `stop ukončí Chromium přes SIGTERM včetně zygote a rendereru`() {
        val profile = File(dir, "profile")
        val managed = start("chromium", profile, gracefulStop = 10.seconds)
        awaitDevTools(profile)
        val tree = managed.liveDescendants("chromium")
        assertTrue(tree.size >= 3, "browser + zygote + renderer: ${tree.size}")

        val startedAt = TimeSource.Monotonic.markNow()
        runBlocking { managed.stop() }

        assertTrue(startedAt.elapsedNow() < 5.seconds, "Chromium skončí na SIGTERM sám, bez eskalace na SIGKILL")
        waitUntil { tree.none { it.isAlive } }
        assertEquals(ProcessState.Stopped, managed.state.value)
    }

    /** Pád zanechá v profilu SingletonLock `<host>-2` — nová inkarnace (zase PID 2) ho musí vzít jako osiřelý. */
    @Test
    fun `po pádu browser procesu watchdog restartuje Chromium se stejným profilem`() {
        val profile = File(dir, "profile")
        val managed = start(
            "chromium-restart", profile,
            restart = RestartPolicy(maxRestarts = 1, delay = 100.milliseconds, stableRun = Duration.INFINITE),
        )
        val devTools = awaitDevTools(profile)
        val browser = managed.namespaceMain("chromium")
        devTools.delete()

        browser.destroyForcibly()

        managed.state.await(15.seconds) { it is ProcessState.Running && it.restarts == 1 }
        assertTrue(Files.isSymbolicLink(File(profile, "SingletonLock").toPath()))
        awaitDevTools(profile)
        assertFalse(browser.isAlive)
        assertTrue(managed.namespaceMain("chromium").isAlive)
    }

    /**
     * Charakterizace: ProcessSingleton čte PID ze SingletonLock a v cizím namespace se trefí do sebe → zámek
     * považuje za osiřelý a druhá instance nad stejným profilem běží (bez namespace skončí kódem 21).
     * Souběžná Chromia proto musí mít vlastní `--user-data-dir` — Chromium to v namespace samo nehlídá.
     */
    @Test
    fun `dvě instance se stejným profilem v různých namespace běží obě`() {
        val profile = File(dir, "profile")
        val first = start("chromium-first", profile)
        val devTools = awaitDevTools(profile)
        devTools.delete()

        val second = start("chromium-second", profile)

        awaitDevTools(profile)
        Thread.sleep(1_000)
        assertTrue(first.isAlive)
        assertTrue(second.isAlive, "druhou instanci ProcessSingleton v namespace nezastaví")
        assertEquals(ProcessState.Running(second.process!!.pid(), 0), second.state.value)
    }

    @Test
    fun `zamrzlý browser proces pozná CDP sonda a watchdog Chromium restartuje`() {
        val profile = File(dir, "profile-freeze")
        val states = CopyOnWriteArrayList<ProcessState>()
        val managed = startWithCdpHealth("chromium-freeze", profile, onStateChange = { states += it })

        managed.health.await(25.seconds) { it == ProcessHealth.Healthy }
        val browser = managed.namespaceMain("chromium")

        sendSignal(browser.pid(), "STOP")
        assertTrue(managed.isAlive)

        managed.state.await(25.seconds) { it is ProcessState.Running && it.restarts == 1 }
        managed.health.await(25.seconds) { it == ProcessHealth.Healthy }
        assertFalse(browser.isAlive)
        assertTrue(states.any { it is ProcessState.Restarting && it.cause == ExitCause.Unhealthy }, "$states")
    }

    @Test
    fun `zabitý renderer (Aw, Snap) pozná CDP sonda a watchdog Chromium restartuje`() {
        val profile = File(dir, "profile-kill-renderer")
        val states = CopyOnWriteArrayList<ProcessState>()
        val managed = startWithCdpHealth("chromium-kill-renderer", profile, onStateChange = { states += it })

        managed.health.await(25.seconds) { it == ProcessHealth.Healthy }
        val browser = managed.namespaceMain("chromium")
        val renderer = awaitRenderer(managed)

        renderer.destroyForcibly()
        // browser proces po pádu rendereru sám neskončí
        assertTrue(browser.isAlive)

        managed.state.await(25.seconds) { it is ProcessState.Running && it.restarts == 1 }
        managed.health.await(25.seconds) { it == ProcessHealth.Healthy }
        assertFalse(renderer.isAlive)
        assertNotEquals(renderer.pid(), awaitRenderer(managed).pid())
        assertTrue(states.any { it is ProcessState.Restarting && it.cause == ExitCause.Unhealthy }, "$states")
    }

    @Test
    fun `zamrzlý renderer (SIGSTOP) pozná CDP sonda a watchdog Chromium restartuje`() {
        val profile = File(dir, "profile-freeze-renderer")
        val states = CopyOnWriteArrayList<ProcessState>()
        val managed = startWithCdpHealth("chromium-freeze-renderer", profile, onStateChange = { states += it })

        managed.health.await(25.seconds) { it == ProcessHealth.Healthy }
        val browser = managed.namespaceMain("chromium")
        val renderer = awaitRenderer(managed)

        sendSignal(renderer.pid(), "STOP")
        assertTrue(browser.isAlive)

        managed.state.await(25.seconds) { it is ProcessState.Running && it.restarts == 1 }
        managed.health.await(25.seconds) { it == ProcessHealth.Healthy }
        assertFalse(renderer.isAlive)
        assertNotEquals(renderer.pid(), awaitRenderer(managed).pid())
        assertTrue(states.any { it is ProcessState.Restarting && it.cause == ExitCause.Unhealthy }, "$states")
    }

    private fun start(
        name: String,
        profile: File,
        gracefulStop: Duration = 10.seconds,
        restart: RestartPolicy = RestartPolicy.NEVER,
    ): DefaultManagedProcess = startManaged(
        scope, name, chromiumCommand(profile), gracefulStop, restart, log = File(dir, "$name.log"),
    ).also { processes += it }

    private fun startWithCdpHealth(
        name: String,
        profile: File,
        onStateChange: (ProcessState) -> Unit = {},
    ): DefaultManagedProcess = DefaultManagedProcess(
        ProcessSpec(
            command = chromiumCommand(profile),
            name = name,
            output = ProcessOutput.ToFile(File(dir, "$name.log")),
            restart = RestartPolicy(maxRestarts = 2, delay = 100.milliseconds, stableRun = Duration.INFINITE),
            gracefulStop = 500.milliseconds,
            health = HealthCheck(
                probe = cdpProbe(profile),
                every = 300.milliseconds,
                timeout = 1.seconds,
                failures = 2,
                startup = 20.seconds,
                startupEvery = 200.milliseconds,
            ),
            beforeStart = { File(profile, "DevToolsActivePort").delete() },
        ),
        scope,
        onStateChange,
    ).also { processes += it; it.start() }

    private fun awaitDevTools(profile: File): File {
        val file = File(profile, "DevToolsActivePort")
        waitUntil(20.seconds) { file.length() > 0 }
        return file
    }

    private fun awaitRenderer(managed: DefaultManagedProcess): ProcessHandle {
        var renderer: ProcessHandle? = null
        waitUntil(15.seconds) {
            renderer = managed.liveDescendants("chromium").firstOrNull { handle ->
                val cmdline = runCatching { File("/proc/${handle.pid()}/cmdline").readText() }.getOrDefault("")
                val tokens = cmdline.split(CMDLINE_SPLIT_REGEX)
                "--type=renderer" in tokens && "--top-chrome-webui" !in tokens
            }
            renderer != null
        }
        return checkNotNull(renderer) { "no chromium --type=renderer found" }
    }

    private companion object {
        val CMDLINE_SPLIT_REGEX = Regex("[\\u0000\\s]+")
        val httpClient: HttpClient = HttpClient.newHttpClient()

        /** Testovací CDP sonda přes pure-JDK HttpClient a WebSocket (`Runtime.evaluate("1")` + `Inspector.targetCrashed`). */
        fun cdpProbe(profile: File): HealthProbe = HealthProbe {
            object : RunProbe {
                @Volatile
                private var ws: WebSocket? = null
                private var wasConnected = false
                private val nextId = AtomicInteger(1)
                private val pending = ConcurrentHashMap<Int, CompletableDeferred<String>>()

                @Volatile
                private var crashedReason: String? = null

                @Volatile
                private var closedReason: String? = null

                override suspend fun check(): ProbeResult {
                    crashedReason?.let { return ProbeResult.Fatal(it) }
                    closedReason?.let { reason ->
                        ws = null
                        return ProbeResult.Unhealthy(reason)
                    }

                    val socket = ws ?: connect().also { result ->
                        if (result !is ConnectResult.Connected) {
                            return when (result) {
                                is ConnectResult.Failed -> result.probe
                                is ConnectResult.Connected -> error("unreachable")
                            }
                        }
                    }.let { (it as ConnectResult.Connected).socket }

                    crashedReason?.let { return ProbeResult.Fatal(it) }

                    val id = nextId.getAndIncrement()
                    val deferred = CompletableDeferred<String>()
                    pending[id] = deferred
                    return try {
                        val sent = runCatching {
                            socket.sendText(
                                """{"id":$id,"method":"Runtime.evaluate","params":{"expression":"1"}}""",
                                true,
                            ).await()
                        }
                        if (sent.isFailure) {
                            ws = null
                            return ProbeResult.Unhealthy("CDP send failed")
                        }
                        val reply = deferred.await()
                        crashedReason?.let { return ProbeResult.Fatal(it) }
                        closedReason?.let { return ProbeResult.Unhealthy(it) }
                        if (Regex(""""value"\s*:\s*1\b""").containsMatchIn(reply)) {
                            ProbeResult.Healthy
                        } else {
                            ProbeResult.Unhealthy("unexpected CDP reply: $reply")
                        }
                    } finally {
                        pending.remove(id)
                    }
                }

                private suspend fun connect(): ConnectResult {
                    val portFile = File(profile, "DevToolsActivePort")
                    val port = runCatching { portFile.readLines().firstOrNull()?.trim()?.toIntOrNull() }.getOrNull()
                        ?: return ConnectResult.Failed(ProbeResult.Unhealthy("DevToolsActivePort not ready"))
                    val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:$port/json/list"))
                        .timeout(java.time.Duration.ofMillis(800))
                        .build()
                    val body = runCatching {
                        httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await().body()
                    }.getOrElse {
                        return ConnectResult.Failed(ProbeResult.Unhealthy("CDP /json/list unreachable"))
                    }
                    val wsUrl = extractPageWsUrl(body) ?: return if (wasConnected) {
                        ConnectResult.Failed(ProbeResult.Fatal("CDP page target disappeared"))
                    } else {
                        ConnectResult.Failed(ProbeResult.Unhealthy("no CDP page target yet"))
                    }

                    val listener = object : WebSocket.Listener {
                        private val buffer = StringBuilder()

                        override fun onText(webSocket: WebSocket, data: CharSequence, last: Boolean): CompletionStage<*>? {
                            buffer.append(data)
                            webSocket.request(1)
                            if (last) {
                                val message = buffer.toString()
                                buffer.setLength(0)
                                onMessage(message)
                            }
                            return null
                        }

                        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
                            closedReason = "CDP WebSocket closed ($statusCode)"
                            ws = null
                            failPending(closedReason!!)
                            return null
                        }

                        override fun onError(webSocket: WebSocket, error: Throwable) {
                            closedReason = "CDP WebSocket error: ${error.message ?: error.javaClass.simpleName}"
                            ws = null
                            failPending(closedReason!!)
                        }
                    }

                    val created = runCatching {
                        httpClient.newWebSocketBuilder()
                            .connectTimeout(java.time.Duration.ofMillis(800))
                            .buildAsync(URI.create(wsUrl), listener)
                            .await()
                    }.getOrElse {
                        return ConnectResult.Failed(ProbeResult.Unhealthy("CDP WebSocket connect failed"))
                    }
                    ws = created
                    wasConnected = true
                    closedReason = null
                    return ConnectResult.Connected(created)
                }

                private fun onMessage(message: String) {
                    if ("\"Inspector.targetCrashed\"" in message) {
                        crashedReason = "Inspector.targetCrashed"
                        failPending(message)
                        return
                    }
                    val id = Regex(""""id"\s*:\s*(\d+)""").find(message)?.groupValues?.get(1)?.toIntOrNull() ?: return
                    pending.remove(id)?.complete(message)
                }

                private fun failPending(message: String) {
                    pending.entries.toList().forEach { (id, deferred) ->
                        if (pending.remove(id, deferred)) deferred.complete(message)
                    }
                }

                override fun close() {
                    pending.values.forEach { it.cancel() }
                    pending.clear()
                    runCatching { ws?.abort() }
                    ws = null
                }
            }
        }

        private sealed interface ConnectResult {
            class Connected(val socket: WebSocket) : ConnectResult
            class Failed(val probe: ProbeResult) : ConnectResult
        }

        private fun extractPageWsUrl(jsonListBody: String): String? {
            for (obj in Regex("""\{[^{}]*\}""").findAll(jsonListBody)) {
                val text = obj.value
                if (!Regex(""""type"\s*:\s*"page"""").containsMatchIn(text)) continue
                Regex(""""webSocketDebuggerUrl"\s*:\s*"([^"]+)"""").find(text)?.let {
                    return it.groupValues[1]
                }
            }
            return null
        }
    }
}

/** kiosk volby CDC (`chromiumBaseArgs`) bez Waylandu, kiosk UI a GPU */
private fun chromiumCommand(profile: File): List<String> = listOf(
    "chromium", "--headless",
    "--no-sandbox", "--disable-setuid-sandbox",
    "--renderer-process-limit=1",
    "--incognito", "--noerrdialogs", "--no-first-run", "--no-default-browser-check",
    "--user-data-dir=${profile.path}",
    "--remote-debugging-port=0",
    "about:blank",
)
