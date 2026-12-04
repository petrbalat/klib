package cz.petrbalat.klib.process.internal

import cz.petrbalat.klib.jdk.virtualThreadDispatcher
import cz.petrbalat.klib.process.ExitCause
import cz.petrbalat.klib.process.ProcessCycle
import cz.petrbalat.klib.process.ProcessState
import cz.petrbalat.klib.process.Segment
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/** Právě přehrávaný segment a jeho proces. */
internal class NowPlaying(val segment: Segment, val process: DefaultManagedProcess, val startedAt: TimeMark) {
    override fun toString(): String = "NowPlaying(${process.spec.name}, ${process.state.value})"
}

/**
 * Cyklické přehrávání segmentů („proces na N sekund, pak další“).
 *
 *  - Jedna coroutine sériově prochází segmenty → vždy běží právě jeden proces.
 *  - Provider segmentů se volá na začátku každého cyklu — fixní seznam i nové načtení zdroje (adresář).
 *  - Provider i `prepare` běží mimo cyklus — blokující I/O (spadlý síťový mount) nezdrží [stop].
 *  - Spadlý proces segment ukončí dřív (nejdřív po `minSegment`) — další segment přijde hned, ne po celé délce.
 *  - Ukončení = [stop] → `finally` v cyklu zastaví běžící proces.
 *  - Cyklus běží ve [scope] — jeho zrušení zruší i cyklus.
 *  - S [group] [DefaultProcessGroup.stop] cyklus zruší a počká na něj — po zastavení
 *    skupiny už další segment nezačne.
 */
internal class SegmentCyclePlayer(
    private val scope: CoroutineScope,
    /**
     * Minimální délka segmentu — pojistka proti nulovým délkám (chybějící soubory),
     * bez ní by cyklus v těsné smyčce spouštěl a zabíjel procesy.
     */
    private val minSegment: Duration = 5.seconds,
    /** skupina, jejíž stop cyklus ukončí; null = samostatný cyklus */
    private val group: DefaultProcessGroup? = null,
) : ProcessCycle {

    private val logger = LoggerFactory.getLogger(javaClass)

    @Volatile
    private var cycleJob: Job? = null

    private val _nowPlaying = MutableStateFlow<NowPlaying?>(null)

    /** právě přehrávaný segment; null = mezi segmenty, před startem a po zastavení */
    val nowPlaying: StateFlow<NowPlaying?> = _nowPlaying.asStateFlow()

    /**
     * Spustí cyklus. Prázdný výsledek [segments] → čekání [emptyRetry] a nový pokus.
     * Běžící cyklus → [IllegalStateException] — dva by hrály souběžně; nejdřív [stop]. Zastavená [group] → cyklus
     * nezačne.
     */
    @Synchronized
    fun start(
        jobName: String,
        emptyRetry: Duration = 30.seconds,
        segments: suspend () -> List<Segment>,
    ) {
        check(cycleJob?.isCompleted != false) { "Cycle is already running — call stop() first" }
        val context = Dispatchers.IO + CoroutineName(jobName) + (group?.let(::GroupWork) ?: EmptyCoroutineContext)
        // LAZY: skupina cyklus eviduje dřív, než začne — stop() skupiny ho tak nemine
        val job = scope.launch(context, CoroutineStart.LAZY) { play(emptyRetry, segments) }
        cycleJob = job
        if (group?.attach(job) != false) job.start()
    }

    /** Smyčka cyklu v aktuální korutině — do zrušení. */
    private suspend fun play(emptyRetry: Duration, segments: suspend () -> List<Segment>) {
        while (currentCoroutineContext().isActive) {
            // chyba provideru (I/O na síťovém mountu) cyklus nezabije — jako prázdný výsledek
            val list: List<Segment> = runSafely("Loading segments failed", emptyList()) { detached { segments() } }
            if (list.isEmpty()) {
                logger.warn("No segments to play — retrying in {}", emptyRetry)
                delay(emptyRetry)
                continue
            }
            for (segment in list) {
                if (!currentCoroutineContext().isActive) break
                // vadný segment (chybějící binárka) nesmí cyklus shodit ani roztočit naprázdno
                val ok = runSafely("Playing segment failed", false) {
                    playSegment(segment)
                    true
                }
                if (!ok) delay(minSegment)
            }
        }
    }

    private suspend fun playSegment(segment: Segment) {
        val duration = segment.duration.coerceAtLeast(minSegment)
        if (duration != segment.duration) {
            logger.warn("Segment duration {} — using minimum {}", segment.duration, minSegment)
        }

        runSafely("Segment prepare failed", Unit) { detached { segment.prepare() } }

        val startedAt = TimeSource.Monotonic.markNow()
        // coroutineScope → watchdog i souběžná akce jsou děti cyklu, zrušení cyklu je zruší taky
        coroutineScope {
            // bez restartu — životní cyklus řídí cyklus, ne watchdog
            val spec = segment.spec.copy(
                restart = RestartPolicy.NEVER,
            )
            val process = DefaultManagedProcess(spec, this).apply { start() }
            _nowPlaying.value = NowPlaying(segment, process, startedAt)
            val side: Job? = segment.whilePlaying?.let { action ->
                launch { runSafely("Segment side action failed", Unit) { action() } }
            }
            try {
                // spadlý nebo nezdravý proces (RestartPolicy.NEVER → GaveUp) segment ukončí dřív
                val gaveUp = withTimeoutOrNull(duration) {
                    process.state.filterIsInstance<ProcessState.GaveUp>().first()
                }
                if (gaveUp != null) {
                    val verb = when (gaveUp.cause) {
                        ExitCause.Exited -> "exited"
                        ExitCause.LaunchFailed -> "failed to start"
                        ExitCause.Unhealthy -> "became unhealthy"
                    }
                    logger.warn(
                        "Segment process {} {} after {} — skipping to the next segment",
                        process.spec.name,
                        verb,
                        startedAt.elapsedNow(),
                    )
                    // pojistka proti těsné smyčce, když padají všechny segmenty
                    delay(minSegment - startedAt.elapsedNow())
                }
            } finally {
                side?.cancel()
                // stop i po GaveUp — dorazí pozůstatky; NonCancellable, cyklus bývá zrušený
                withContext(NonCancellable) { process.stop() }
                _nowPlaying.value = null
            }
        }
    }

    private suspend inline fun <T> runSafely(failureMessage: String, default: T, block: () -> T): T = try {
        block()
    } catch (e: Throwable) {
        currentCoroutineContext().ensureActive()
        logger.error(failureMessage, e)
        default
    }

    /**
     * [block] mimo strukturu cyklu — zrušení cyklu na něj nečeká. Blokující I/O na spadlém síťovém mountu nejde
     * přerušit; bez toho by [stop] (a přepnutí akce) čekal, dokud mount neodpoví.
     */
    private suspend fun <T> detached(block: suspend () -> T): T {
        val task: Deferred<T> = detachedScope.async { block() }
        try {
            return task.await()
        } finally {
            task.cancel()
        }
    }

    /** Zruší cyklus a počká na jeho doběhnutí (`finally` zastaví běžící segment). */
    override suspend fun stop() {
        // bez nulování — souběžný start() by nový cyklus nechal nezastavitelný; dokončený job start nebrání
        cycleJob?.cancelAndJoin()
    }
}

/** Sdílený scope pro blokující I/O (CIFS/NFS mounty) — neblokuje omezený pool Dispatchers.IO. */
private val detachedScope = CoroutineScope(SupervisorJob() + virtualThreadDispatcher)
