package cz.petrbalat.klib.process.internal

import cz.petrbalat.klib.process.EndReason
import cz.petrbalat.klib.process.IntervalBuilder
import cz.petrbalat.klib.process.IntervalHandle
import cz.petrbalat.klib.process.IntervalScheduler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Instant
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Výchozí implementace [IntervalScheduler] s párovanými start/end callbacky a hlídáním skoku hodin.
 */
internal class DefaultIntervalScheduler<K : Any>(
    private val clock: Clock = Clock.systemDefaultZone(),
    private val callbackTimeout: Duration = 30.seconds,
    private val clockCheck: Duration = 30.seconds,
) : IntervalScheduler<K> {

    /**
     * Naplánovaný interval: [running] (onStart už proběhl) + [replaced] (zrušen kvůli
     * replace-on-reschedule, ne definitivně). AtomicBoolean — nastavují se z jiných vláken.
     */
    private inner class Interval(val id: K, val previousJobs: List<Job>) : IntervalHandle {
        lateinit var job: Job
        val running = AtomicBoolean(false)
        val replaced = AtomicBoolean(false)

        override suspend fun cancelAndJoin() {
            // odebrání jen této instance — novější verzi téhož id (replace) nechá být
            synchronized(lock) {
                val slot = slots[id]
                if (slot?.active === this) {
                    slot.active = null
                    if (slot.jobs.isEmpty()) slots.remove(id)
                }
            }
            job.cancel(CancellationException("Interval $id preempted"))
            previousJobs.joinAll()
            job.join()
        }
    }

    private inner class Slot(
        var active: Interval? = null,
        val jobs: MutableSet<Job> = LinkedHashSet(),
    )

    // SupervisorJob → pád jednoho intervalu nezruší ostatní.
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + CoroutineName("interval-scheduler")
    )

    // Aktivní intervaly a jejich dosud nedoběhlé joby podle id (včetně dobíhajícího onEnd) pod [lock].
    private val slots = HashMap<K, Slot>()

    /** nastavený před zrušením scope — konec intervalů pak hlásí [EndReason.Shutdown] */
    private val shuttingDown = AtomicBoolean(false)

    // Serializuje remove+put v schedule/cancel — dva souběžné schedule(id) by
    // jinak mohly založit dva joby a jeden by zůstal běžet mimo mapu (nezrušitelný).
    private val lock = Any()

    private val logger = LoggerFactory.getLogger(javaClass)

    override fun schedule(id: K, start: LocalDateTime, end: LocalDateTime?, block: IntervalBuilder.() -> Unit) {
        val callbacks = IntervalBuilder().apply(block)
        schedule(id, start, end, callbacks.startCallback(), callbacks.onEnd, callbacks.awaitReady)
    }

    private fun schedule(
        id: K,
        start: LocalDateTime,
        end: LocalDateTime?,
        onStart: suspend (IntervalHandle) -> Unit,
        onEnd: suspend (EndReason) -> Unit,
        awaitReady: suspend () -> Unit,
    ): Unit = synchronized(lock) {
        // Defenzivní guard proti stale datům: end už uplynul → není co plánovat.
        val skipped = end != null && end.toInstant() <= clock.instant()

        // Replace-on-reschedule: zruš předchozí instanci (jeho onEnd doběhne, pokud běžel).
        // replaced jen když opravdu vznikne nástupce — jinak by konzument čekal restart, který nepřijde.
        // Nastavit PŘED cancel — finally starého jobu ho čte z jiného vlákna.
        val slot: Slot? = slots[id]
        val previous: Interval? = slot?.active
        if (slot != null) {
            slot.active = null
            if (slot.jobs.isEmpty()) slots.remove(id)
        }
        if (!skipped) previous?.replaced?.set(true)
        previous?.job?.cancel(CancellationException(if (skipped) "Interval $id cancelled" else "Interval $id replaced"))

        if (skipped) {
            logger.info("Interval {} skipped — end {} already passed (now={})", id, end, LocalDateTime.now(clock))
            return
        }

        val targetSlot = slots.getOrPut(id) { Slot() }
        val interval = Interval(id, targetSlot.jobs.toList())
        // LAZY: job odstartuje až po zápisu do mapy — bleskově dokončený job by
        // jinak mohl přes invokeOnCompletion „odstranit" záznam dřív, než tam je.
        // Ve zrušeném scope (po shutdown) je ale job dokončený už teď — proto níže
        // nejdřív zápis, pak invokeOnCompletion (na dokončeném jobu proběhne hned).
        interval.job = scope.launch(CoroutineName("interval-$id"), start = CoroutineStart.LAZY) {
            runInterval(interval, start, end, awaitReady, onStart, onEnd)
        }

        targetSlot.active = interval
        targetSlot.jobs += interval.job
        interval.job.invokeOnCompletion {
            synchronized(lock) {
                val current = slots[id] ?: return@synchronized
                if (current.active === interval) current.active = null
                current.jobs.remove(interval.job)
                if (current.active == null && current.jobs.isEmpty()) slots.remove(id)
            }
        }
        interval.job.start()
    }

    private suspend fun runInterval(
        interval: Interval,
        start: LocalDateTime,
        end: LocalDateTime?,
        awaitReady: suspend () -> Unit,
        onStart: suspend (IntervalHandle) -> Unit,
        onEnd: suspend (EndReason) -> Unit,
    ) {
        val id = interval.id
        // Počkej na úplné doběhnutí všech předchozích jobů téhož id (včetně onEnd po cancel/skip/replace).
        interval.previousJobs.joinAll()
        currentCoroutineContext().ensureActive()
        delayUntil(start)

        val ready = try {
            awaitReadyBefore(end, awaitReady)
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive()
            logger.error("awaitReady of interval $id failed", e)
            return
        }
        if (!ready) {
            logger.info("Interval {} skipped — not ready before its end {}", id, end)
            return
        }

        // NonCancellable kolem onStart: cancel během běžícího start handleru nesmí přeskočit úklid v onEnd.
        var reason: EndReason? = null
        val self = currentCoroutineContext().job
        try {
            val started = withContext(NonCancellable) {
                if (self.isCancelled) return@withContext false
                reason = EndReason.StartFailed
                // strop — zaseknutý handler by jinak blokoval cancel i replace téhož id navždy
                if (withTimeoutOrNull(callbackTimeout) { onStart(interval) } == null) {
                    logger.error("onStart of interval {} timed out after {}", id, callbackTimeout)
                    return@withContext false
                }
                interval.running.set(true)
                true
            }
            if (!started) return
            reason = null
            logger.debug("Interval {}: onStart done", id)

            currentCoroutineContext().ensureActive()
            if (end != null) delayUntil(end) else awaitCancellation()
            reason = EndReason.Ended
        } catch (e: Throwable) {
            currentCoroutineContext().ensureActive() // propustí zrušení intervalu; TimeoutCancellationException z onStart zaloguje
            logger.error("Interval $id failed", e)
        } finally {
            if (reason != null || interval.running.get()) {
                val finalReason = reason ?: when {
                    interval.replaced.get() -> EndReason.Replaced
                    shuttingDown.get() -> EndReason.Shutdown
                    else -> EndReason.Cancelled
                }
                withContext(NonCancellable) {
                    runCatching { withTimeout(callbackTimeout) { onEnd(finalReason) } }
                        .onFailure { logger.error("onEnd of interval $id failed", it) }
                }
                logger.debug("Interval {}: onEnd({}) done", id, finalReason)
            }
        }
    }

    override fun cancel(id: K): Boolean = removeAndCancel(id) != null

    override suspend fun cancelAndJoin(id: K): Boolean {
        val pending = removeAndCancel(id) ?: return false
        pending.joinAll()
        return true
    }

    private fun removeAndCancel(id: K): List<Job>? {
        val (interval, pending) = synchronized(lock) {
            val slot = slots[id] ?: return null
            val removed = slot.active ?: return null
            slot.active = null
            val snapshot = slot.jobs.toList()
            if (snapshot.isEmpty()) slots.remove(id)
            removed to snapshot
        }
        interval.job.cancel(CancellationException("Interval $id cancelled"))
        return pending
    }

    override fun isActive(id: K): Boolean = synchronized(lock) { slots[id]?.active?.job?.isActive == true }

    override fun activeIds(): Set<K> = synchronized(lock) { slots.filterValues { it.active != null }.keys.toSet() }

    override fun runningIds(): Set<K> = synchronized(lock) { slots.filterValues { it.active?.running?.get() == true }.keys.toSet() }

    override fun shutdown() {
        logger.info("Shutting down IntervalScheduler — cancelling {} intervals", activeIds().size)
        val job = scope.coroutineContext.job
        shuttingDown.set(true)
        job.cancel(CancellationException("IntervalScheduler shutdown"))
        // blokující callback strop nezastaví — po limitu jen přestaneme čekat
        val limit = callbackTimeout * 2
        if (runBlocking { withTimeoutOrNull(limit) { job.join() } } == null) {
            logger.warn("IntervalScheduler callbacks did not finish within {}", limit)
        }
    }

    /** Suspenduje do [target] (podle [clock], po krocích [clockCheck]); minulost/přítomnost → vrací se hned. */
    private suspend fun delayUntil(target: LocalDateTime) {
        val deadline = target.toInstant()
        var millis = millisUntil(deadline)
        while (millis > 0) {
            delay(millis.milliseconds.coerceAtMost(clockCheck))
            millis = millisUntil(deadline)
        }
    }

    /** Čeká na [awaitReady] nejvýš do [end] (null = bez limitu); false = nestihlo se. */
    private suspend fun awaitReadyBefore(end: LocalDateTime?, awaitReady: suspend () -> Unit): Boolean {
        if (end == null) {
            awaitReady()
            return true
        }
        if (millisUntil(end.toInstant()) <= 0) return false
        return coroutineScope {
            val ready = async { awaitReady() }
            val timer = async { delayUntil(end) }
            try {
                select {
                    ready.onAwait { true }
                    timer.onAwait { false }
                }
            } finally {
                ready.cancel()
                timer.cancel()
            }
        }
    }

    /** Lokální čas v zóně [clock] → okamžik; v mezeře přechodu letního času se posune dopředu. */
    private fun LocalDateTime.toInstant(): Instant = atZone(clock.zone).toInstant()

    private fun millisUntil(target: Instant): Long = clock.instant().until(target, ChronoUnit.MILLIS)
}
