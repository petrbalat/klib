package cz.petrbalat.klib.process.internal

import cz.petrbalat.klib.process.HealthCheck
import cz.petrbalat.klib.process.waitUntil
import kotlinx.coroutines.CoroutineScope
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Živé procesy namespace podle názvu binárky (`chromium`, `soffice.bin`…) — bez wrapperu `unshare` a `tini`. */
internal fun DefaultManagedProcess.liveDescendants(binary: String): List<ProcessHandle> =
    process?.toHandle()?.descendants()?.toList().orEmpty().filter {
        it.isAlive && it.info().command().orElse("").substringAfterLast('/') == binary
    }

/** Hlavní proces aplikace = přímý potomek vnitřního tini (PID 2 v namespace). */
internal fun DefaultManagedProcess.namespaceMain(binary: String, timeout: Duration = 10.seconds): ProcessHandle {
    var main: ProcessHandle? = null
    waitUntil(timeout) {
        main = liveDescendants(binary).firstOrNull { handle ->
            handle.parent().map { it.info().command().orElse("").endsWith("/tini") }.orElse(false)
        }
        main != null
    }
    return checkNotNull(main) { "no $binary directly under namespace tini" }
}

/** Hlavní proces namespace bez ohledu na název binárky (`sh` bývá `dash` apod.). */
internal fun DefaultManagedProcess.namespaceMain(timeout: Duration = 10.seconds): ProcessHandle {
    var main: ProcessHandle? = null
    waitUntil(timeout) {
        main = process?.toHandle()?.descendants()?.toList().orEmpty().firstOrNull { handle ->
            handle.isAlive && handle.parent().map { it.info().command().orElse("").endsWith("/tini") }.orElse(false)
        }
        main != null
    }
    return checkNotNull(main) { "no main process directly under namespace tini" }
}

/** Pošle OS signál procesu (např. `STOP`, `CONT`) — vyhodí chybu, pokud `kill` selže. */
internal fun sendSignal(pid: Long, signal: String) {
    val proc = ProcessBuilder("kill", "-$signal", pid.toString()).redirectErrorStream(true).start()
    val output = proc.inputStream.bufferedReader().readText().trim()
    val exit = proc.waitFor()
    check(exit == 0) { "kill -$signal $pid failed (exit $exit): $output" }
}

internal fun startManaged(
    scope: CoroutineScope,
    name: String,
    command: List<String>,
    gracefulStop: Duration = 10.seconds,
    restart: RestartPolicy = RestartPolicy.NEVER,
    environment: Map<String, String> = emptyMap(),
    log: File? = null,
    health: HealthCheck? = null,
    beforeStart: (() -> Unit)? = null,
): DefaultManagedProcess = DefaultManagedProcess(
    ProcessSpec(
        command = command,
        name = name,
        environment = environment,
        output = log?.let { ProcessOutput.ToFile(it) } ?: ProcessOutput.Discard,
        restart = restart,
        gracefulStop = gracefulStop,
        health = health,
        beforeStart = beforeStart,
    ),
    scope,
).also { it.start() }
