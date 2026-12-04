package cz.petrbalat.klib.process.internal

import cz.petrbalat.klib.process.HealthCheck
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Neměnný popis externího procesu — sdílí ho [DefaultManagedProcess], [DefaultProcessGroup.start] i segmenty cyklu.
 */
internal data class ProcessSpec(
    /** seznam argumentů, bez shellu */
    val command: List<String>,
    /** do logů, názvu korutiny watchdogu, [cz.petrbalat.klib.process.GiveUp] a klíče ve stavu skupiny; výchozí = název binárky */
    val name: String = defaultName(command),
    val environment: Map<String, String> = emptyMap(),
    /** null = pracovní adresář JVM */
    val workingDirectory: File? = null,
    val output: ProcessOutput = ProcessOutput.Discard,
    val restart: RestartPolicy = RestartPolicy(),
    /** SIGTERM → čekání → SIGKILL; [Duration.ZERO] = rovnou SIGKILL */
    val gracefulStop: Duration = 5.seconds,
    val health: HealthCheck? = null,
    /** úklid/příprava volaná před prvním startem i každým restartem */
    val beforeStart: (() -> Unit)? = null,
) {
    init {
        require(command.isNotEmpty()) { "command must not be empty" }
        require(name.isNotBlank()) { "name must not be blank" }
        require(!gracefulStop.isNegative()) { "gracefulStop must not be negative" }
    }

    // env může nést tajemství (tokeny) — do logů jen názvy proměnných; beforeStart lambda se nevypisuje
    override fun toString(): String =
        "ProcessSpec(name=$name, command=$command, environment=${environment.keys}, workingDirectory=$workingDirectory, " +
            "output=$output, restart=$restart, gracefulStop=$gracefulStop, health=$health)"
}

/** název binárky — výchozí [ProcessSpec.name] */
internal fun defaultName(command: List<String>): String = command.firstOrNull()?.let { File(it).name }.orEmpty()

internal data class RestartPolicy(
    val maxRestarts: Int = 50,
    val delay: Duration = 2.seconds,
    /**
     * Pád po aspoň takto dlouhém běhu vynuluje počítadlo restartů. Bez toho by proces bez konce
     * s občasným pádem (Chromium GPU 1×/den) limit vyčerpal za pár týdnů.
     */
    val stableRun: Duration = 5.minutes,
) {
    init {
        require(maxRestarts >= 0) { "maxRestarts must be >= 0" }
        require(!delay.isNegative()) { "delay must not be negative" }
        require(!stableRun.isNegative()) { "stableRun must not be negative" }
    }

    companion object {
        val NEVER = RestartPolicy(maxRestarts = 0)
    }
}

/** Výchozí nastavení procesů skupin (z `klib.process.*`). */
internal data class ProcessDefaults(
    val restart: RestartPolicy = RestartPolicy(),
    val gracefulStop: Duration = 5.seconds,
    /** základ pro [DefaultProcessGroup.logFile]; null = aplikace si cesty k logům určuje sama */
    val logsDirectory: File? = null,
)
