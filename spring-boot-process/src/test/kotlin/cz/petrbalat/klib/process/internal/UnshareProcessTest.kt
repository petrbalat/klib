package cz.petrbalat.klib.process.internal

import cz.petrbalat.klib.process.RequiresDockerTestImage
import cz.petrbalat.klib.process.isPidAlive
import cz.petrbalat.klib.process.waitUntil

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

@RequiresDockerTestImage
class UnshareProcessTest {
    private val started = mutableListOf<Launched>()
    private val ownerProcesses = mutableListOf<Process>()
    private val orphanedWrapperPids = mutableSetOf<Long>()

    @TempDir
    lateinit var dir: File

    @AfterEach
    fun tearDown() {
        started.asReversed().forEach { runCatching { it.terminate(Duration.ZERO) } }
        ownerProcesses.forEach { owner ->
            if (owner.isAlive) {
                owner.toHandle().descendants().forEach { it.destroyForcibly() }
                owner.destroyForcibly()
                runCatching { owner.waitFor(2, TimeUnit.SECONDS) }
            }
        }
        orphanedWrapperPids.forEach { pid -> ProcessHandle.of(pid).ifPresent { if (it.isAlive) it.destroyForcibly() } }
    }

    @Test
    fun `user pid namespace zachová primární identitu ale zahodí nemapované skupiny zařízení`() {
        assertEquals("pi", System.getProperty("user.name"))
        val output = File(dir, "context.txt")
        val script = """
            printf 'pid=%s\n' "${'$'}${'$'}"
            printf 'uid=%s\n' "${'$'}(id -u)"
            printf 'gid=%s\n' "${'$'}(id -g)"
            printf 'groups=%s\n' "${'$'}(id -Gn)"
            printf 'deviceGroupRead=%s\n' "${'$'}(test -r /tmp/klib-video-group-only && printf yes || printf no)"
            printf 'cwd=%s\n' "${'$'}PWD"
            printf 'env=%s\n' "${'$'}KLIB_TEST_VALUE"
            printf 'arg=%s\n' "${'$'}1"
            exec sleep 1000
        """.trimIndent()
        val spec = ProcessSpec(
            name = "unshare-context",
            command = listOf("sh", "-c", script, "sh", "argument with spaces"),
            environment = cdcEnvironment() + ("KLIB_TEST_VALUE" to "explicit-value"),
            workingDirectory = dir,
            output = ProcessOutput.ToFile(output),
            restart = RestartPolicy.NEVER,
        )
        val process = start(spec)
        val innerInit = checkNotNull(process.namespaceInit()) { "unshare did not start its inner tini" }
        waitUntil { output.isFile && output.readText().contains("env=explicit-value") }

        val namespacePids = File("/proc/${innerInit.pid()}/status").readLines()
            .first { it.startsWith("NSpid:") }
            .substringAfter(':')
            .trim()
            .split(Regex("\\s+"))
        assertEquals("1", namespacePids.last(), "vnitřní tini musí být PID 1 nového PID namespace")

        val result = output.readLines().associate { it.substringBefore('=') to it.substringAfter('=', "") }
        assertTrue(result["pid"]?.toIntOrNull()?.let { it > 1 } == true, "příkaz běží jako potomek namespace initu")
        assertEquals("1000", result["uid"])
        assertEquals("1000", result["gid"])
        assertEquals(dir.absolutePath, result["cwd"])
        assertEquals("explicit-value", result["env"])
        assertEquals("argument with spaces", result["arg"])
        assertEquals("yes", result["deviceGroupRead"], "doplňková skupina musí zachovat přístup podle skutečných oprávnění")
        val groups = result["groups"].orEmpty().split(' ').toSet()
        assertTrue("pi" in groups, "primární skupina pi musí být zachována: $groups")
        val deviceGroups = setOf("audio", "video", "render", "dialout")
        assertEquals(
            setOf("pi", "nogroup"), groups,
            "map-current-user mapuje jen primární GID; skupiny zařízení $deviceGroups bez newgidmap zaniknou",
        )
        process.terminate(spec.gracefulStop)
    }

    @Test
    fun `SIGTERM jde přímo do vnitřního tini a nulová lhůta zabije namespace bez SIGTERM`() {
        val positiveTerm = File(dir, "positive.term")
        val positiveReady = File(dir, "positive.ready")
        val positiveSpec = signalHandlerSpec("unshare-positive-stop", positiveTerm, positiveReady, 2.seconds)
        val positive = start(positiveSpec)
        waitUntil { positiveReady.exists() }
        positive.terminate(positiveSpec.gracefulStop)
        assertTrue(positiveTerm.exists(), "přímý SIGTERM vnitřnímu tini musí spustit handler potomka")

        val zeroTerm = File(dir, "zero.term")
        val zeroReady = File(dir, "zero.ready")
        val zeroSpec = signalHandlerSpec("unshare-zero-stop", zeroTerm, zeroReady, Duration.ZERO)
        val zero = start(zeroSpec)
        waitUntil { zeroReady.exists() }
        zero.terminate(zeroSpec.gracefulStop)
        assertFalse(zeroTerm.exists(), "Duration.ZERO nesmí doručit SIGTERM")
    }

    @Test
    fun `wrapper unshare SIGTERM nepředá ale jeho SIGKILL uklidí namespace`() {
        val ready = File(dir, "wrapper-term.ready")
        val process = start(ProcessSpec(
            name = "wrapper-term",
            command = listOf("sh", "-c", "printf ready > \"${'$'}1\"; exec sleep 1000", "sh", ready.absolutePath),
            restart = RestartPolicy.NEVER,
        ))
        waitUntil { ready.exists() }
        val child = awaitDescendant(process, "sleep", "1000")

        process.process.destroy()
        Thread.sleep(150)
        assertTrue(process.process.isAlive, "util-linux unshare čekající na dítě ignoruje SIGTERM")
        assertTrue(child.isAlive, "SIGTERM wrapperu se nesmí předat vnitřnímu procesu")

        process.terminate(Duration.ZERO)
        waitUntil { !child.isAlive }
    }

    @Test
    fun `konec launcheru uklidí setsid potomka při obou návratových kódech`() {
        listOf(0, 7).forEach { exitCode ->
            val ready = File(dir, "launcher-$exitCode.ready")
            val script = """
                setsid sh -c 'exec sleep 1000' >/dev/null 2>&1 </dev/null &
                printf ready > "${'$'}2"
                sleep 0.2
                exit "${'$'}1"
            """.trimIndent()
            val process = start(ProcessSpec(
                name = "unshare-launcher-$exitCode",
                command = listOf("sh", "-c", script, "sh", exitCode.toString(), ready.absolutePath),
                workingDirectory = dir,
                restart = RestartPolicy.NEVER,
            ))
            waitUntil { ready.exists() }
            val detached = awaitDescendant(process, "sleep", "1000")
            assertTrue(process.process.waitFor(5, TimeUnit.SECONDS))
            assertEquals(exitCode, process.process.exitValue())
            waitUntil { !detached.isAlive }
        }
    }

    @Test
    fun `ukončení namespace neovlivní sousední namespace`() {
        val firstSpec = sleeperSpec("unshare-isolated-first")
        val secondSpec = sleeperSpec("unshare-isolated-second")
        val first = start(firstSpec)
        val second = start(secondSpec)
        val firstSleep = awaitDescendant(first, "sleep", "1000")
        val secondSleep = awaitDescendant(second, "sleep", "1000")

        first.terminate(firstSpec.gracefulStop)
        waitUntil { !firstSleep.isAlive }
        assertTrue(secondSleep.isAlive, "zastavení jednoho PID namespace nesmí ukončit sousední")
        second.terminate(secondSpec.gracefulStop)
    }

    @Test
    fun `vnitřní tini reapuje osiřelé zombie`() {
        val script = "for i in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15 16 17 18 19 20; do (sleep 0.05) & done; exec sleep 1000"
        val spec = ProcessSpec(
            name = "unshare-reaping",
            command = listOf("sh", "-c", script),
            restart = RestartPolicy.NEVER,
        )
        val process = start(spec)
        val initPid = checkNotNull(process.namespaceInit()).pid()
        Thread.sleep(300)
        assertTrue(zombieChildren(initPid).isEmpty(), "tini PID 1 musí sklízet zombie z osiřelých potomků")
        process.terminate(spec.gracefulStop)
    }

    @Test
    fun `pád JVM vlastníka sám nezastaví unshare ale zabití wrapperu uklidí namespace`() {
        val details = File(dir, "owner-processes.txt")
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val owner = ProcessBuilder(
            java, "-cp", System.getProperty("java.class.path"), UnshareJvmOwner::class.java.name, details.absolutePath,
        ).start()
        ownerProcesses += owner
        waitUntil(10.seconds) { details.isFile && details.readLines().size == 2 }
        val (wrapperPid, childPid) = details.readLines().map(String::toLong)
        orphanedWrapperPids += wrapperPid

        owner.destroyForcibly()
        assertTrue(owner.waitFor(5, TimeUnit.SECONDS), "vlastnická JVM musí být zabita")
        waitUntil { isPidAlive(wrapperPid) && isPidAlive(childPid) }

        ProcessHandle.of(wrapperPid).orElseThrow().destroyForcibly()
        waitUntil { !isPidAlive(wrapperPid) && !isPidAlive(childPid) }
    }

    private fun start(spec: ProcessSpec): Launched = launch(
        spec.command, spec.environment, spec.workingDirectory, spec.name,
    ) {
        redirectOutput(spec.output.prepareRedirect())
    }.also {
        it.process.outputStream.close()
        started += it
    }

    private fun awaitDescendant(launched: Launched, command: String, argument: String? = null): ProcessHandle {
        var result: ProcessHandle? = null
        waitUntil(5.seconds) {
            result = launched.process.toHandle().descendants().toList().firstOrNull {
                it.isAlive &&
                    it.info().command().orElse("").substringAfterLast('/') == command &&
                    (argument == null || argument in it.info().arguments().orElse(emptyArray()))
            }
            result != null
        }
        return checkNotNull(result) { "unshare process has no live $command descendant" }
    }

    private fun signalHandlerSpec(name: String, term: File, ready: File, gracefulStop: Duration) = ProcessSpec(
        name = name,
        command = listOf(
            "sh", "-c",
            "trap 'printf term > \"${'$'}1\"; exit 0' TERM; printf ready > \"${'$'}2\"; while :; do sleep 0.05; done",
            "sh", term.absolutePath, ready.absolutePath,
        ),
        restart = RestartPolicy.NEVER,
        gracefulStop = gracefulStop,
    )

    private fun sleeperSpec(name: String) = ProcessSpec(
        name = name,
        command = listOf("sh", "-c", "exec sleep 1000"),
        restart = RestartPolicy.NEVER,
    )

    private fun zombieChildren(parentPid: Long): List<String> = File("/proc").listFiles().orEmpty()
        .filter { it.name.toLongOrNull() != null }
        .mapNotNull { process ->
            val status = try {
                File(process, "status").readLines()
            } catch (_: IOException) {
                return@mapNotNull null
            }
            val state = status.firstOrNull { it.startsWith("State:") }.orEmpty()
            val ppid = status.firstOrNull { it.startsWith("PPid:") }?.substringAfter(':')?.trim()?.toLongOrNull()
            process.name.takeIf { state.contains("zombie", ignoreCase = true) && ppid == parentPid }
        }

    companion object {
        private fun cdcEnvironment() = mapOf(
            "DISPLAY" to ":0",
            "WAYLAND_DISPLAY" to "wayland-0",
            "XDG_RUNTIME_DIR" to "/run/user/1000",
            "DBUS_SESSION_BUS_ADDRESS" to "unix:path=/run/user/1000/bus",
            "DBUS_SYSTEM_BUS_ADDRESS" to "unix:path=/run/dbus/system_bus_socket",
            "QT_QPA_PLATFORM" to "wayland",
            "SAL_USE_VCLPLUGIN" to "gtk3",
            "SYS_NET_ADDRESS" to "unshare-test-net",
            "SYS_MAC_ADDRESS" to "02:00:00:00:00:01",
            "SYS_IMAGE_VERSION" to "unshare-test",
        )
    }
}

/** Pomocná JVM pro ověření, že `--kill-child` váže potomka na `unshare`, nikoli na spouštějící JVM. */
object UnshareJvmOwner {
    @JvmStatic
    fun main(args: Array<String>) {
        val launched = launch(listOf("sh", "-c", "exec sleep 1000"), emptyMap(), null)
        var child: ProcessHandle? = null
        waitUntil(10.seconds) {
            child = launched.process.toHandle().descendants().toList().firstOrNull {
                it.isAlive && it.info().command().orElse("").endsWith("/sleep")
            }
            child != null
        }
        File(args.single()).writeText("${launched.process.pid()}\n${checkNotNull(child).pid()}\n")
        while (true) Thread.sleep(1_000)
    }
}
