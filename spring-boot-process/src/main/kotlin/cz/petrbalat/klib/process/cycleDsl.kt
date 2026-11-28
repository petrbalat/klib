package cz.petrbalat.klib.process

import cz.petrbalat.klib.process.internal.ProcessSpec
import cz.petrbalat.klib.process.internal.RestartPolicy
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Handle běžícího cyklického přehrávání spuštěného přes [ProcessGroup.startCycle]. */
interface ProcessCycle {
    /** Zruší cyklus a počká na jeho doběhnutí (`finally` zastaví běžící segment). */
    suspend fun stop()
}

/**
 * Jeden segment cyklu: externí proces + jeho délka + volitelná souběžná akce (stránkování, autentizace) běžící po dobu
 * segmentu. Neměnný popis — provider může každý cyklus vracet tytéž instance.
 */
class Segment internal constructor(
    val duration: Duration,
    internal val spec: ProcessSpec,
    internal val prepare: () -> Unit = {},
    internal val whilePlaying: (suspend () -> Unit)? = null,
)

/** Segment v DSL — popis procesu (bez restartu) + [prepare] a [whilePlaying]. */
@ProcessDsl
class SegmentBuilder internal constructor() : CommonProcessBuilder(gracefulStop = 5.seconds) {
    private var prepare: () -> Unit = {}
    private var whilePlaying: (suspend () -> Unit)? = null

    /** příprava před startem; smí blokovat — zrušení cyklu na ni nečeká */
    fun prepare(block: () -> Unit) {
        prepare = block
    }

    /** běží paralelně po dobu segmentu, na konci se zruší */
    fun whilePlaying(block: suspend () -> Unit) {
        whilePlaying = block
    }

    internal fun build(duration: Duration) = Segment(duration, spec(RestartPolicy.NEVER), prepare, whilePlaying)
}

/** `segment(30.seconds) { command("mpv", "--fs", file.path); prepare { … }; whilePlaying { … } }` */
fun segment(duration: Duration, block: SegmentBuilder.() -> Unit): Segment =
    SegmentBuilder().apply(block).build(duration)
