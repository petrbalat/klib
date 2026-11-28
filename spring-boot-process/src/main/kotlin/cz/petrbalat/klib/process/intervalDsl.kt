package cz.petrbalat.klib.process

import cz.petrbalat.klib.process.internal.DefaultIntervalScheduler
import java.time.Clock
import java.time.LocalDateTime
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Scheduler časových intervalů s párovanými start/end callbacky.
 * Odolný proti skoku hodin a letnímu času; bez Spring anotací — konzument ho deklaruje jako `@Bean`.
 */
interface IntervalScheduler<K : Any> : AutoCloseable {
    /** Naplánuje interval [start]..[end] s callbacky z [block] (`onStart` povinný, `onEnd` a `awaitReady` volitelné). */
    fun schedule(id: K, start: LocalDateTime, end: LocalDateTime?, block: IntervalBuilder.() -> Unit)

    /** Zruší interval podle id (pokud běžel, `onEnd` doběhne asynchronně). Vrací `false`, když aktivní interval neexistuje. */
    fun cancel(id: K): Boolean

    /** Jako [cancel], ale suspenduje, dokud zrušený interval úplně nedoběhne včetně `onEnd`. */
    suspend fun cancelAndJoin(id: K): Boolean

    fun isActive(id: K): Boolean
    fun activeIds(): Set<K>
    fun runningIds(): Set<K>

    /** Zruší všechny intervaly a počká na doběhnutí běžících callbacků (až do limitu 2 × `callbackTimeout`). */
    fun shutdown()

    override fun close() = shutdown()
}

/**
 * Jedno konkrétní naplánování intervalu (předává se do `onStart`). Na rozdíl od id se nesplete
 * s novější verzí plánu po replace-on-reschedule — vytlačení tak nikdy nezruší (a nečeká na) nový start.
 */
interface IntervalHandle {
    /** Zruší tento interval a počká na jeho úplné doběhnutí včetně `onEnd`; už skončený = no-op. */
    suspend fun cancelAndJoin()
}

/** Proč interval skončil — `onEnd(reason)`. */
enum class EndReason {
    /** dosažen `end` */
    Ended,

    /** `cancel(id)`, `cancelAndJoin(id)`, [IntervalHandle.cancelAndJoin] nebo nový plán téhož id s koncem v minulosti */
    Cancelled,

    /** nahrazen novým plánem téhož id — akce se hned restartuje, neoznačovat jako ukončenou */
    Replaced,

    /** [IntervalScheduler.shutdown] — vypnutí aplikace; plán po jejím startu pokračuje, neoznačovat jako ukončený */
    Shutdown,

    /** `onStart` vyhodil výjimku nebo překročil `callbackTimeout` — úklid případně rozběhnuté akce */
    StartFailed,
}

/** Callbacky intervalu v DSL — `schedule(id, start, end) { awaitReady { … }; onStart { … }; onEnd { reason -> … } }`. */
@ProcessDsl
class IntervalBuilder internal constructor() {
    private var onStart: (suspend (IntervalHandle) -> Unit)? = null
    internal var onEnd: suspend (EndReason) -> Unit = {}
        private set
    internal var awaitReady: suspend () -> Unit = {}
        private set

    /** po dosažení `start`, před `onStart`; zrušitelné — nestihne-li se do `end`, interval se přeskočí */
    fun awaitReady(block: suspend () -> Unit) {
        awaitReady = block
    }

    /** povinné; [IntervalHandle] vytlačí konfliktní interval bez rizika záměny s novější verzí plánu */
    fun onStart(block: suspend (IntervalHandle) -> Unit) {
        onStart = block
    }

    fun onEnd(block: suspend (EndReason) -> Unit) {
        onEnd = block
    }

    internal fun startCallback(): suspend (IntervalHandle) -> Unit = checkNotNull(onStart) { "onStart is not set" }
}

/** Konfigurace [IntervalScheduler] v DSL — `intervalScheduler { callbackTimeout = 1.hours }`. */
@ProcessDsl
class IntervalSchedulerBuilder internal constructor() {
    var clock: Clock = Clock.systemDefaultZone()

    /** strop pro `onStart` i `onEnd`; `onStart` po něm = jako výjimka (`onEnd(StartFailed)`) */
    var callbackTimeout: Duration = 30.seconds

    /** nejdelší čekání bez nového čtení hodin — o tolik nejvýš se start/end opozdí po skoku hodin */
    var clockCheck: Duration = 30.seconds

    internal fun <K : Any> build(): IntervalScheduler<K> = DefaultIntervalScheduler(clock, callbackTimeout, clockCheck)
}

/** Vytvoří plánovač časových intervalů s párovanými `onStart`/`onEnd` callbacky. */
fun <K : Any> intervalScheduler(block: IntervalSchedulerBuilder.() -> Unit = {}): IntervalScheduler<K> =
    IntervalSchedulerBuilder().apply(block).build()
