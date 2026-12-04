package cz.petrbalat.klib.process

import cz.petrbalat.klib.process.internal.DEFAULT_MAX_LOG_BYTES
import cz.petrbalat.klib.process.internal.ProcessDefaults
import cz.petrbalat.klib.process.internal.ProcessOutput
import cz.petrbalat.klib.process.internal.ProcessSpec
import cz.petrbalat.klib.process.internal.RestartPolicy
import cz.petrbalat.klib.process.internal.defaultName
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Buildery DSL — ve vnořeném bloku (`restart { }` uvnitř `start { }`) nejdou implicitně volat metody vnějšího. */
@DslMarker
@Target(AnnotationTarget.CLASS, AnnotationTarget.TYPE)
annotation class ProcessDsl

/** Argumenty příkazu — podmíněné přepínače a volby bez ručního skládání seznamu. */
@ProcessDsl
class CommandBuilder internal constructor(executable: String, args: Array<out String>) {
    private val command: MutableList<String> = mutableListOf(executable).apply { addAll(args) }

    fun arg(vararg values: Any) {
        values.mapTo(command) { it.toString() }
    }

    fun args(values: Iterable<Any>) {
        values.mapTo(command) { it.toString() }
    }

    /** přidá [name], jen když [enabled] */
    fun flag(name: String, enabled: Boolean = true) {
        if (enabled) command += name
    }

    /** null = vynechat; [name] končící `=` → jeden argument `--app=url`, jinak dva `--volume 50` */
    fun option(name: String, value: Any?) {
        if (value == null) return
        if (name.endsWith("=")) {
            command += name + value
        } else {
            command += name
            command += value.toString()
        }
    }

    internal fun build(): List<String> = command.toList()
}

/** Příkaz (seznam argumentů, bez shellu) z [executable], pevných [args] a podmíněných částí v [block]. */
fun command(executable: String, vararg args: String, block: CommandBuilder.() -> Unit = {}): List<String> =
    CommandBuilder(executable, args).apply(block).build()

/**
 * `sudo -n <command>` — bez hesla selže hned, místo čekání na prompt až do timeoutu.
 */
fun sudo(command: List<String>): List<String> = listOf("sudo", "-n") + command

/**
 * `sudo -n` + příkaz jako [command] — i uvnitř builderu procesu, kde `command(…)` je jeho metoda a `sudo(command(…))`
 * nejde napsat: `start { command(sudo("/usr/bin/systemctl", "restart", unit)) }`.
 */
fun sudo(executable: String, vararg args: String, block: CommandBuilder.() -> Unit = {}): List<String> =
    sudo(command(executable, *args, block = block))

/** Společné části popisu procesu — [ProcessSpecBuilder] (s restartem) i [SegmentBuilder] (bez něj). */
@ProcessDsl
abstract class CommonProcessBuilder internal constructor(gracefulStop: Duration) {
    /** null = název binárky */
    var name: String? = null

    /** null = pracovní adresář JVM */
    var workingDirectory: File? = null

    internal var outputResolver: (String) -> ProcessOutput = { ProcessOutput.Discard }

    internal var output: ProcessOutput
        get() = outputResolver(name.orEmpty())
        set(value) {
            outputResolver = { value }
        }

    /** SIGTERM → čekání → SIGKILL */
    var gracefulStop: Duration = gracefulStop

    var health: HealthCheck? = null

    private var command: List<String>? = null
    private val environment = LinkedHashMap<String, String>()
    private val beforeStartHooks = mutableListOf<() -> Unit>()
    private val afterRunHooks = mutableListOf<() -> Unit>()

    fun command(executable: String, vararg args: String, block: CommandBuilder.() -> Unit = {}) {
        command = CommandBuilder(executable, args).apply(block).build()
    }

    fun command(command: List<String>) {
        this.command = command
    }

    fun env(name: String, value: String) {
        environment[name] = value
    }

    fun env(values: Map<String, String>) {
        environment += values
    }

    /** Úklid nebo příprava před každým spuštěním procesu (i před každým restartem); více volání se řetězí v pořadí registrace. */
    fun beforeStart(block: () -> Unit) {
        beforeStartHooks += block
    }

    /**
     * Přidělí procesu unikátní Unix domain socket v [dir], smaže ho před každým (re)startem
     * a po skončení každého běhu kontroly zdraví a předá ho do [block].
     */
    fun withUnixSocket(
        prefix: String = "klib-ipc",
        dir: File = File(System.getProperty("java.io.tmpdir")),
        block: CommonProcessBuilder.(socket: File) -> Unit,
    ): File {
        val socket = newUnixSocketFile(prefix, dir)
        beforeStart { socket.delete() }
        afterRunHooks += { runCatching { socket.delete() } }
        block(socket)
        return socket
    }

    fun healthCheck(
        probe: HealthProbe,
        every: Duration = 10.seconds,
        timeout: Duration = 5.seconds,
        failures: Int = 3,
        startup: Duration = 30.seconds,
        startupEvery: Duration = minOf(every, 1.seconds),
    ) {
        health = HealthCheck(probe, every, timeout, failures, startup, startupEvery)
    }

    /** Zkratka pro `healthCheck(responds(check), …)`. */
    fun healthCheck(
        every: Duration = 10.seconds,
        timeout: Duration = 5.seconds,
        failures: Int = 3,
        startup: Duration = 30.seconds,
        startupEvery: Duration = minOf(every, 1.seconds),
        check: suspend (ProcessRun) -> Boolean,
    ) {
        health = HealthCheck(responds(check), every, timeout, failures, startup, startupEvery)
    }

    /** stdout+stderr do [file] s rotací při (re)startu */
    fun logTo(file: File, maxBytes: Long = DEFAULT_MAX_LOG_BYTES) {
        output = ProcessOutput.ToFile(file, maxBytes)
    }

    /** zahodí výstup procesu do `/dev/null` (přepíše předchozí `logTo`/`logToFile`) */
    fun discardOutput() {
        output = ProcessOutput.Discard
    }

    internal fun spec(restart: RestartPolicy): ProcessSpec {
        val command = checkNotNull(command) { "command is not set" }
        val resolvedName = name ?: defaultName(command)
        val resolvedOutput = outputResolver(resolvedName)
        if (health?.probe?.containsOutputActivity() == true) {
            check(resolvedOutput is ProcessOutput.ToFile) { "outputActivity() requires logTo() or logToFile()" }
        }
        val resolvedHealth = health?.let { current ->
            if (afterRunHooks.isEmpty()) current
            else {
                val cleanups = afterRunHooks.toList()
                HealthCheck(
                    probe = current.probe.onClose { cleanups.forEach { it() } },
                    every = current.every,
                    timeout = current.timeout,
                    failures = current.failures,
                    startup = current.startup,
                    startupEvery = current.startupEvery,
                )
            }
        }
        val resolvedBeforeStart = beforeStartHooks.takeIf { it.isNotEmpty() }?.toList()?.let { hooks ->
            { hooks.forEach { it() } }
        }
        return ProcessSpec(
            command = command,
            name = resolvedName,
            environment = environment.toMap(),
            workingDirectory = workingDirectory,
            output = resolvedOutput,
            restart = restart,
            gracefulStop = gracefulStop,
            health = resolvedHealth,
            beforeStart = resolvedBeforeStart,
        )
    }
}

/** Popis procesu s watchdogem; výchozí hodnoty z [ProcessDefaults] (ve skupině z `klib.process.*`). */
@ProcessDsl
open class ProcessSpecBuilder internal constructor(defaults: ProcessDefaults) : CommonProcessBuilder(defaults.gracefulStop) {
    internal var restart: RestartPolicy = defaults.restart

    /** úprava kopie aktuální politiky */
    fun restart(block: RestartPolicyBuilder.() -> Unit) {
        restart = RestartPolicyBuilder(restart).apply(block).build()
    }

    fun noRestart() {
        restart = RestartPolicy.NEVER
    }

    internal fun build(): ProcessSpec = spec(restart)
}

@ProcessDsl
class RestartPolicyBuilder internal constructor(base: RestartPolicy) {
    var maxRestarts: Int = base.maxRestarts
    var delay: Duration = base.delay
    var stableRun: Duration = base.stableRun

    internal fun build() = RestartPolicy(maxRestarts, delay, stableRun)
}

/** Znovupoužitelný popis procesu pro interní testy. */
internal fun processSpec(block: ProcessSpecBuilder.() -> Unit): ProcessSpec =
    ProcessSpecBuilder(ProcessDefaults()).apply(block).build()
