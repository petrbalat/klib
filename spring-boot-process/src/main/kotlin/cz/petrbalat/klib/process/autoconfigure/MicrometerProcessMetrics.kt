package cz.petrbalat.klib.process.autoconfigure

import cz.petrbalat.klib.process.ExitCause
import cz.petrbalat.klib.process.ProcessGaveUpEvent
import cz.petrbalat.klib.process.ProcessRestartedEvent
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.context.event.EventListener

/** Počítadla restartů a vzdání se z událostí skupin. Na Micrometer sahá jen tato třída — bez něj se nenačte. */
internal class MicrometerProcessMetrics(registry: MeterRegistry, owner: String) {
    private val restarts: Map<ExitCause, Counter> = ExitCause.entries.associateWith { cause ->
        Counter.builder("klib.process.restarts")
            .description("Restarts of managed processes")
            .tag("owner", owner)
            .tag("cause", cause.tag)
            .register(registry)
    }

    private val gaveUp: Map<ExitCause, Counter> = ExitCause.entries.associateWith { cause ->
        Counter.builder("klib.process.gave_up")
            .description("Managed processes whose watchdog ran out of restarts")
            .tag("owner", owner)
            .tag("cause", cause.tag)
            .register(registry)
    }

    @EventListener
    fun onRestarted(event: ProcessRestartedEvent) = restarts.getValue(event.cause).increment()

    @EventListener
    fun onGaveUp(event: ProcessGaveUpEvent) = gaveUp.getValue(event.giveUp.cause).increment()
}
