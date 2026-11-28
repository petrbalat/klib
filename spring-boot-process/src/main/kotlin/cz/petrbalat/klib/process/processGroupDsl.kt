package cz.petrbalat.klib.process

import cz.petrbalat.klib.process.internal.DEFAULT_MAX_LOG_BYTES
import cz.petrbalat.klib.process.internal.DefaultProcessGroups
import cz.petrbalat.klib.process.internal.ProcessDefaults
import cz.petrbalat.klib.process.internal.ProcessGroupsListener
import cz.petrbalat.klib.process.internal.ProcessHooks
import cz.petrbalat.klib.process.internal.ProcessOutput
import cz.petrbalat.klib.process.internal.RestartPolicy
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Proces skupiny — k popisu přidává log v `klib.process.logs-directory` a háčky restartu / vzdání se. */
@ProcessDsl
class GroupProcessBuilder internal constructor(
    private val logsDirectory: File?,
    defaults: ProcessDefaults,
) : ProcessSpecBuilder(defaults) {
    private val restartingHooks = mutableListOf<(ProcessState.Restarting) -> Unit>()
    private val gaveUpHooks = mutableListOf<(GiveUp) -> Unit>()

    /** `<logs-directory>/<fileName ?: name>.log`; název i existence adresáře se vyhodnotí při spuštění */
    fun logToFile(fileName: String? = null, maxBytes: Long = DEFAULT_MAX_LOG_BYTES) {
        outputResolver = { resolvedName ->
            val dir = checkNotNull(logsDirectory) { "klib.process.logs-directory is not set" }
            ProcessOutput.ToFile(File(dir, "${fileName ?: resolvedName}.log"), maxBytes)
        }
    }

    /** doručuje se sekvenčně mimo watchdog; smí skupinu zastavit (i přes `runBlocking`) */
    fun onRestarting(block: (ProcessState.Restarting) -> Unit) {
        restartingHooks += block
    }

    /** doručuje se sekvenčně mimo watchdog; smí skupinu zastavit (i přes `runBlocking`) */
    fun onGaveUp(block: (GiveUp) -> Unit) {
        gaveUpHooks += block
    }

    internal fun hooks() = ProcessHooks(
        restarting = { state -> restartingHooks.forEach { it(state) } },
        gaveUp = { giveUp -> gaveUpHooks.forEach { it(giveUp) } },
    )
}

/** Registr skupin bez Springu; ve Spring Bootu ho dává autokonfigurace z `klib.process.*`. */
@ProcessDsl
class ProcessGroupsBuilder internal constructor() {
    /** základ pro [ProcessGroup.logFile] a `logToFile()` */
    var logsDirectory: File? = null

    internal var restart: RestartPolicy = RestartPolicy()
    var gracefulStop: Duration = 5.seconds

    /** strop pro [ProcessGroups.close] */
    var shutdownTimeout: Duration = 8.seconds

    private val restartingHooks = mutableListOf<(ProcessGroup, String, ProcessState.Restarting) -> Unit>()
    private val gaveUpHooks = mutableListOf<(ProcessGroup, GiveUp) -> Unit>()

    fun restart(block: RestartPolicyBuilder.() -> Unit) {
        restart = RestartPolicyBuilder(restart).apply(block).build()
    }

    /** Doručuje se sekvenčně mimo watchdog a po zastavení skupiny už ne. */
    fun onRestarting(block: (group: ProcessGroup, name: String, restarting: ProcessState.Restarting) -> Unit) {
        restartingHooks += block
    }

    /** Doručuje se sekvenčně mimo watchdog a po zastavení skupiny už ne. */
    fun onGaveUp(block: (group: ProcessGroup, giveUp: GiveUp) -> Unit) {
        gaveUpHooks += block
    }

    internal fun build(): ProcessGroups = DefaultProcessGroups(
        defaults = ProcessDefaults(restart, gracefulStop, logsDirectory),
        listener = object : ProcessGroupsListener {
            override fun restarting(group: ProcessGroup, name: String, restarting: ProcessState.Restarting) =
                restartingHooks.forEach { it(group, name, restarting) }

            override fun gaveUp(group: ProcessGroup, giveUp: GiveUp) = gaveUpHooks.forEach { it(group, giveUp) }
        },
        shutdownTimeout = shutdownTimeout,
    )
}

/**
 * Registr skupin procesů bez Springu; skupiny, které aplikace nezastavila, zastaví [ProcessGroups.close].
 */
fun processGroups(block: ProcessGroupsBuilder.() -> Unit = {}): ProcessGroups =
    ProcessGroupsBuilder().apply(block).build()
