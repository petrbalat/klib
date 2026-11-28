package cz.petrbalat.klib.process.internal

import cz.petrbalat.klib.jdk.virtualThreadDispatcher
import cz.petrbalat.klib.process.ProcessResult
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.io.File
import java.io.IOException
import java.io.Reader
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** výchozí strop výstupu ve znacích (~2 MB v paměti) */
internal const val DEFAULT_MAX_OUTPUT = 1_000_000

/** jak dlouho po skončení procesu čekat na zbytek výstupu */
private val OUTPUT_GRACE = 5.seconds

/**
 * Jednorázový příkaz bez shellu (argumenty se neinterpretují — žádná injection); `sudo` si přidá volající.
 * Výstup (stdout+stderr) čte souběžně — plná roura (> 64 KB) proces nezablokuje; drží nejvýš [maxOutput] znaků
 * z konce (chyby bývají na konci), zbytek se dočte a zahodí. Na proces, který neukončí ani SIGKILL (nepřerušitelné
 * I/O), nečeká — vrátí `exitValue = null`.
 *
 * Bez [isolated] je to přímé spuštění: timeout i zrušení zabijí jen přímý proces, potomek držící zděděnou rouru
 * (`cmd &`) může přežít — po [OUTPUT_GRACE] se čtení opustí. S [isolated] běží příkaz v PID namespace jako
 * [DefaultManagedProcess]: konec, timeout i zrušení ukončí i potomky (pipeline `sh -c "a | b"`); nejde se `sudo`.
 */
internal suspend fun execProcess(
    command: List<String>,
    timeout: Duration = 30.seconds,
    stdin: String? = null,
    environment: Map<String, String> = emptyMap(),
    maxOutput: Int = DEFAULT_MAX_OUTPUT,
    /** null = pracovní adresář JVM */
    workingDirectory: File? = null,
    /** PID namespace — potomci skončí s příkazem; setuid (`sudo`) se v user namespace ignoruje */
    isolated: Boolean = false,
): ProcessResult = withContext(Dispatchers.IO) {
    require(command.isNotEmpty()) { "command must not be empty" }
    require(maxOutput > 0) { "maxOutput must be > 0" }
    val launched: Launched? = if (isolated) launch(command, environment, workingDirectory) else null
    val process: Process = launched?.process ?: startOsProcess(command, environment, workingDirectory)
    // SIGKILL wrapperu → --kill-child zruší celý namespace
    val kill: () -> Unit = { if (launched != null) launched.terminate(Duration.ZERO) else process.killDirectly() }

    try {
        // průběžně do bufferu — při zaseknuté rouře se nezahodí, co už se přečetlo
        val output = OutputTail(maxOutput)
        val reading: Job = pipes.launch { process.inputStream.bufferedReader().use(output::readFrom) }
        // bez vstupu stačí rouru zavřít (neblokuje); zápis blokuje, dokud ho proces nepřečte
        if (stdin == null) writeStdin(process, null) else pipes.launch { writeStdin(process, stdin) }

        val exited: Boolean = withTimeoutOrNull(timeout) { process.onExit().await() } != null
        if (!exited) kill()
        reading.joinWithin(OUTPUT_GRACE)
        // waitFor() bez limitu by u procesu v nepřerušitelném I/O visel navždy, i přes timeout
        val exitValue: Int? = if (process.isAlive) null else process.exitValue()
        ProcessResult(command, exitValue, output.text(), timedOut = !exited, outputTruncated = output.truncated)
    } catch (e: Throwable) {
        // zrušení korutiny nebo výjimka — proces (s isolated i potomci) nesmí přežít volajícího
        runCatching { kill() }.exceptionOrNull()?.let(e::addSuppressed)
        throw e
    }
}

private fun Process.killDirectly() {
    if (!isAlive) return
    destroyForcibly()
    waitFor(2, TimeUnit.SECONDS)
}

private fun writeStdin(process: Process, stdin: String?) {
    try {
        process.outputStream.bufferedWriter().use { writer -> stdin?.let(writer::write) }
    } catch (_: IOException) {
        // proces skončil dřív, než stdin přečetl
    }
}

/** Konec výstupu — nejvýš [max] znaků, starší se zahodí. Plní ho vlákno roury, [text] čte volající. */
private class OutputTail(private val max: Int) {
    private val buffer = StringBuilder()

    @Volatile
    var truncated = false
        private set

    fun readFrom(reader: Reader) {
        val chunk = CharArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val read = reader.read(chunk)
            if (read < 0) return
            synchronized(buffer) {
                buffer.appendRange(chunk, 0, read)
                // ořez až nad dvojnásobkem — amortizovaně, ne po každém bloku
                if (buffer.length - max > max) trim()
            }
        }
    }

    fun text(): String = synchronized(buffer) {
        if (buffer.length > max) trim()
        buffer.toString()
    }

    private fun trim() {
        buffer.deleteRange(0, buffer.length - max)
        // nepřeříznout pár surrogátů (emoji) napůl
        if (buffer.isNotEmpty() && buffer[0].isLowSurrogate()) buffer.deleteAt(0)
        truncated = true
    }
}

/** join bez zrušení jobu — po limitu jen přestaneme čekat */
private suspend fun Job.joinWithin(limit: Duration): Boolean = withTimeoutOrNull(limit) { join() } != null

/**
 * Blokující I/O na rourách mimo strukturu volajícího — withContext by jinak čekal na čtení roury,
 * kterou drží potomek. Chyba roury (proces zabitý uprostřed) se jen zaloguje.
 */
private val pipes = CoroutineScope(
    SupervisorJob() + virtualThreadDispatcher +
        CoroutineExceptionHandler { _, e -> logger.debug("runProcess pipe failed", e) },
)

private val logger = LoggerFactory.getLogger("cz.petrbalat.klib.process.RunProcess")
