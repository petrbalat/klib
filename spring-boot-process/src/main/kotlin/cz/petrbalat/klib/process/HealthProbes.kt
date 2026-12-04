package cz.petrbalat.klib.process

import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant

private data class FileStamp(val size: Long, val modified: Instant)

/** Sonda „odpovídá“ — bez stavu mezi kontrolami. */
fun responds(check: suspend (ProcessRun) -> Boolean): HealthProbe = HealthProbe { run ->
    RunProbe {
        if (check(run)) ProbeResult.Healthy else ProbeResult.Unhealthy()
    }
}

/**
 * Sonda „postupuje“ — vzorek se musí lišit od předchozího nenulového vzorku téhož běhu.
 * První nenulový vzorek je úspěch; `null` je neúspěch bez přepsání posledního vzorku.
 */
fun progresses(sample: suspend (ProcessRun) -> Any?): HealthProbe = HealthProbe { run ->
    var last: Any? = null
    RunProbe {
        val current = sample(run) ?: return@RunProbe ProbeResult.Unhealthy("sample is null")
        if (current != last) {
            last = current
            ProbeResult.Healthy
        } else {
            ProbeResult.Unhealthy("no progress (stuck at $current)")
        }
    }
}

/** Doplní úklid volaný při konci každého běhu procesu ([RunProbe.close]). */
fun HealthProbe.onClose(action: () -> Unit): HealthProbe = CleanupHealthProbe(this, action)

internal class CleanupHealthProbe(
    val delegate: HealthProbe,
    private val cleanup: () -> Unit,
) : HealthProbe {
    override fun attach(run: ProcessRun): RunProbe {
        val inner = delegate.attach(run)
        return object : RunProbe {
            override suspend fun check(): ProbeResult = inner.check()
            override fun close() {
                try {
                    inner.close()
                } finally {
                    cleanup()
                }
            }
        }
    }
}

internal fun HealthProbe.containsOutputActivity(): Boolean =
    this === OutputActivityProbe || (this is CleanupHealthProbe && delegate.containsOutputActivity())

/**
 * Soubor se od minulé sondy změnil (délka nebo čas změny). Zkrácení při rotaci je také změna,
 * chybějící soubor je neúspěch.
 */
fun fileActivity(file: File): HealthProbe {
    val path = file.toPath()
    return progresses {
        try {
            if (!Files.isRegularFile(path)) return@progresses null
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java)
            FileStamp(attrs.size(), attrs.lastModifiedTime().toInstant())
        } catch (_: NoSuchFileException) {
            null
        }
    }
}

/** `fileActivity` nad logem procesu; bez `logTo` / `logToFile` selže při sestavení popisu procesu. */
fun outputActivity(): HealthProbe = OutputActivityProbe

internal data object OutputActivityProbe : HealthProbe {
    override fun attach(run: ProcessRun): RunProbe {
        val logFile = checkNotNull(run.logFile) { "outputActivity() requires logTo() or logToFile()" }
        return fileActivity(logFile).attach(run)
    }
}
