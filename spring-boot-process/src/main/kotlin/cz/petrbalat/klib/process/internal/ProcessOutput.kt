package cz.petrbalat.klib.process.internal

import java.io.File

internal const val DEFAULT_MAX_LOG_BYTES: Long = 10L * 1024 * 1024

/** Kam jde výstup [DefaultManagedProcess] — vždy OS redirect, nikdy roura do JVM (tu by nikdo nečetl a proces by se zablokoval). */
internal sealed interface ProcessOutput {
    /** OS redirect do /dev/null — výstup nejde přes rouru, takže ji nemá kdo zaplnit */
    data object Discard : ProcessOutput

    /** stdout+stderr; větší log se při (re)startu odsune do `<log>.1` — padající proces by jinak zaplnil disk */
    data class ToFile(val file: File, val maxBytes: Long = DEFAULT_MAX_LOG_BYTES) : ProcessOutput
}

/** Log větší než [maxBytes] přesune do `<log>.1` (přepíše předchozí) — na disku tak zůstanou max. 2× [maxBytes]. */
internal fun rotateLog(logFile: File, maxBytes: Long) {
    if (logFile.length() <= maxBytes) return
    runCatching { logFile.renameTo(File(logFile.path + ".1").also { it.delete() }) }
}

/** Připraví cíl přesměrování výstupu procesu včetně rotace logu před startem. */
internal fun ProcessOutput.prepareRedirect(): ProcessBuilder.Redirect = when (this) {
    ProcessOutput.Discard -> ProcessBuilder.Redirect.DISCARD
    is ProcessOutput.ToFile -> {
        file.parentFile?.mkdirs()
        rotateLog(file, maxBytes)
        ProcessBuilder.Redirect.appendTo(file)
    }
}
