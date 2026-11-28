package cz.petrbalat.klib.process

import cz.petrbalat.klib.process.internal.DEFAULT_MAX_OUTPUT
import cz.petrbalat.klib.process.internal.execProcess
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Výsledek jednorázového příkazu spuštěného přes [runProcess]. */
class ProcessResult internal constructor(
    val command: List<String>,
    /** null = proces po timeoutu nešel ukončit ani SIGKILL (nepřerušitelné I/O, zaseknutý síťový mount) */
    val exitValue: Int?,
    /** stdout+stderr; při [outputTruncated] jen konec */
    val output: String,
    val timedOut: Boolean,
    /** výstup přesáhl `maxOutput` — začátek se zahodil */
    val outputTruncated: Boolean = false,
) {
    val success: Boolean get() = !timedOut && exitValue == 0

    /** [ProcessFailedException] s příkazem, kódem a koncem výstupu; jinak vrací this — `runProcess(…).checkSuccess().output` */
    fun checkSuccess(): ProcessResult = if (success) this else throw ProcessFailedException(this)

    override fun toString(): String =
        "ProcessResult(command=$command, exitValue=$exitValue, timedOut=$timedOut, outputTruncated=$outputTruncated, " +
            "output=${output.take(200)})"
}

/** Jednorázový příkaz skončil chybou nebo timeoutem — zpráva nese příkaz, kód a konec výstupu (chyby bývají na konci). */
class ProcessFailedException internal constructor(val result: ProcessResult) : RuntimeException(
    "Command ${result.command} " +
        (if (result.timedOut) "timed out" else "failed with exit code ${result.exitValue}") +
        ": " + result.output.takeLast(500).trim(),
)

/** Parametry [runProcess] v DSL — `runProcess("ffprobe", file.path) { timeout = 10.seconds }`. */
@ProcessDsl
class RunProcessBuilder internal constructor() {
    var timeout: Duration = 30.seconds

    /** null = pracovní adresář JVM */
    var workingDirectory: File? = null

    /** strop výstupu ve znacích; drží se konec, zbytek se dočte a zahodí */
    var maxOutput: Int = DEFAULT_MAX_OUTPUT

    /** v PID namespace — konec, timeout i zrušení ukončí i potomky; ne pro `sudo` */
    var isolated: Boolean = false

    private var stdin: String? = null
    private val environment = LinkedHashMap<String, String>()

    fun stdin(text: String) {
        stdin = text
    }

    fun env(name: String, value: String) {
        environment[name] = value
    }

    fun env(values: Map<String, String>) {
        environment += values
    }

    internal suspend fun run(command: List<String>): ProcessResult =
        execProcess(command, timeout, stdin, environment.toMap(), maxOutput, workingDirectory, isolated)
}

/** [runProcess] s parametry v DSL; podmíněné argumenty přes `runProcess(command("x") { flag(…) }) { … }`. */
suspend fun runProcess(executable: String, vararg args: String, block: RunProcessBuilder.() -> Unit = {}): ProcessResult =
    RunProcessBuilder().apply(block).run(listOf(executable) + args)

/** [runProcess] s parametry v DSL. */
suspend fun runProcess(command: List<String>, block: RunProcessBuilder.() -> Unit = {}): ProcessResult =
    RunProcessBuilder().apply(block).run(command)
