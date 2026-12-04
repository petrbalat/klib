package cz.petrbalat.klib.process.internal

import cz.petrbalat.klib.jdk.virtualThreadDispatcher
import cz.petrbalat.klib.process.ExitCause
import cz.petrbalat.klib.process.HealthCheck
import cz.petrbalat.klib.process.ManagedProcess
import cz.petrbalat.klib.process.ProbeResult
import cz.petrbalat.klib.process.ProcessHealth
import cz.petrbalat.klib.process.ProcessRun
import cz.petrbalat.klib.process.ProcessState
import cz.petrbalat.klib.process.RunProbe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource

/** Sdílený scope pro sondy zdraví — blokující nebo visící sonda neblokuje pool Dispatchers.IO ani watchdog. */
private val healthProbeScope = CoroutineScope(SupervisorJob() + virtualThreadDispatcher)

/**
 * Externí proces (Chromium, mpv, LibreOffice…) s watchdogem: restart při pádu nebo nezdravém běhu podle [RestartPolicy],
 * pak [ProcessState.GaveUp]. Watchdog je coroutine ve [scope]. Každý běh vzniká v odděleném PID namespace; jádro při
 * ukončení jeho initu uklidí i odpojené potomky. Provoz vyžaduje Linux, `unshare` a `/usr/bin/tini`.
 */
internal class DefaultManagedProcess(
    val spec: ProcessSpec,
    /** rodič watchdogu — zrušení scope proces zastaví, takže ani selhaný start nenechá proces restartovat navždy */
    private val scope: CoroutineScope,
    /**
     * Každá změna [state], synchronně a **před** zápisem do [state] (kdo čeká na stav procesu, vidí už stav skupiny).
     * Volá se z vlákna watchdogu, nikdy pod zámkem; při [ProcessState.GaveUp] smí volat [stop] (i synchronně přes
     * `runBlocking`) i nový [start].
     */
    private val onStateChange: (ProcessState) -> Unit = {},
) : ManagedProcess {
    private val logger = LoggerFactory.getLogger(javaClass)

    override val name: String get() = spec.name

    private val _state = MutableStateFlow<ProcessState>(ProcessState.Idle)
    override val state: StateFlow<ProcessState> = _state.asStateFlow()

    private val _health = MutableStateFlow<ProcessHealth>(ProcessHealth.Unchecked)
    override val health: StateFlow<ProcessHealth> = _health.asStateFlow()

    // start/stop vs. přepnutí spuštění — stop() uprostřed startu by minul proces, kterému se teprve zakládá watchdog
    private val lock = Any()

    /** poslední spuštění watchdogu; mění se jen pod [lock] */
    @Volatile
    private var current: Run? = null

    /** proces aktuálního spuštění; null = před startem, po zastavení nebo po selhaném restartu */
    val process: Process? get() = current?.launched?.process

    override val isAlive: Boolean get() = process?.isAlive == true

    /** watchdog běží (i mezi restarty) a nevzdal se — nový [start] by selhal */
    val isRunning: Boolean get() = current?.isRunning == true

    /**
     * Spustí proces s watchdogem. Selhání prvního spuštění vyhodí výjimku. Běžící proces (i mezi restarty)
     * → [IllegalStateException]; po [ProcessState.GaveUp] nebo [stop] jde spustit znovu, i z [onStateChange].
     */
    fun start(): Unit = synchronized(lock) {
        val previous = current
        check(previous?.isRunning != true) { "Process ${spec.name} is already running" }
        val run = Run()
        current = run
        try {
            run.start()
        } catch (e: Throwable) {
            current = previous
            throw e
        }
    }

    /** Zruší watchdog a počká na ukončení aktuálního PID namespace. */
    override suspend fun stop() {
        val run = synchronized(lock) { current } ?: return
        run.stop()
    }

    override fun toString(): String = "ManagedProcess(${spec.name}, ${state.value})"

    private data class RunEnd(
        val exitCode: Int?,
        val cause: ExitCause,
        /** null = proces nikdy nedosáhl stavu Healthy (nesmí vynulovat počítadlo restartů) */
        val stableDuration: Duration?,
    )

    /** Sledování nejdelšího souvislého úseku ve stavu [ProcessHealth.Healthy] během jednoho spuštění. */
    private class HealthyStreak {
        private var everHealthy = false
        private var healthySince: ComparableTimeMark? = null
        private var lastHealthyAt: ComparableTimeMark? = null
        private var maxStreak: Duration = Duration.ZERO

        fun onHealthy() {
            val now = TimeSource.Monotonic.markNow()
            if (healthySince == null) healthySince = now
            lastHealthyAt = now
            everHealthy = true
        }

        fun onNotHealthy() {
            val since = healthySince
            val last = lastHealthyAt
            if (since != null && last != null) {
                maxStreak = maxOf(maxStreak, last - since)
            }
            healthySince = null
            lastHealthyAt = null
        }

        fun finish(exitedNormally: Boolean): Duration? {
            if (!everHealthy) return null
            if (exitedNormally) {
                healthySince?.let { since -> maxStreak = maxOf(maxStreak, since.elapsedNow()) }
            }
            return maxStreak
        }
    }

    /**
     * Jedno spuštění watchdogu — vlastní proces, příznak vzdání se a job. Watchdog předchozího
     * spuštění tak po novém [start] (např. z [onStateChange] při GaveUp) nezastaví nový proces ani nepřepíše jeho stav.
     */
    private inner class Run {
        /** poslední spuštění pro čtení procesu i zastavení namespace */
        @Volatile
        var launched: Launched? = null
            private set

        /** nastavený dřív než stav GaveUp — [stop] volaný z [onStateChange] tak nečeká sám na sebe */
        @Volatile
        private var gaveUp = false

        @Volatile
        private var job: Job? = null

        @Volatile
        private var starting = false

        /** watchdog běží (včetně prvního startu a zastavování během gracefulStop) a nevzdal se */
        val isRunning: Boolean get() = starting || (job?.isCompleted == false && !gaveUp)

        @OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
        fun start() {
            starting = true
            try {
                val first: Launched = launchProcess(restarts = 0)
                // ATOMIC: finally proběhne i ve zrušeném scope, callback ale neběží pod startovacími zámky volajícího.
                job = scope.launch(Dispatchers.IO + CoroutineName("watchdog-${spec.name}"), CoroutineStart.ATOMIC) {
                    watch(first)
                }
            } finally {
                starting = false
            }
        }

        suspend fun stop() {
            val job = job ?: return
            // po GaveUp proces neběží a není na co čekat — stop() z onStateChange (vlákno watchdogu) by jinak čekal sám na sebe
            if (gaveUp) {
                job.cancel()
            } else {
                job.cancelAndJoin()
            }
        }

        private suspend fun watch(first: Launched) {
            var next: Launched? = first
            val budget = RestartBudget(spec.restart)
            try {
                while (true) {
                    val end: RunEnd = next?.let { started ->
                        val result = awaitEnd(started, budget.restarts)
                        val restarts = budget.restarts
                        if (result.stableDuration != null && budget.resetIfStable(result.stableDuration)) {
                            logger.info("Process {} ran stable for {} — resetting restart counter ({})", spec.name, result.stableDuration, restarts)
                        }
                        result
                    } ?: RunEnd(exitCode = null, cause = ExitCause.LaunchFailed, stableDuration = null)

                    currentCoroutineContext().ensureActive()
                    val restarts: Int = budget.next() ?: return giveUp(budget.restarts, end.cause)
                    setHealth(ProcessHealth.Unchecked)
                    setState(ProcessState.Restarting(restarts, end.exitCode, end.cause))
                    logger.info("Restarting process {} (#{}, cause={}) in {}", spec.name, restarts, end.cause, budget.delay)
                    delay(budget.delay)
                    currentCoroutineContext().ensureActive()
                    next = relaunch(restarts)
                }
            } finally {
                // po GaveUp běh příkazu skončil; init namespace při tom uklidí jeho potomky.
                val active = launched
                if (!gaveUp && active != null) withContext(NonCancellable) { active.terminate(spec.gracefulStop) }
                launched = null
                if (!gaveUp) {
                    setHealth(ProcessHealth.Unchecked)
                    setState(ProcessState.Stopped)
                }
            }
        }

        /** Počká na konec procesu nebo verdikt sondy zdraví; zabíjí výhradně zde bez souběhu s monitor korutinou. */
        private suspend fun awaitEnd(started: Launched, restarts: Int): RunEnd {
            val check = spec.health
            val startedAt = TimeSource.Monotonic.markNow()
            if (check == null) {
                started.process.onExit().await()
                val ran = startedAt.elapsedNow()
                val exitCode = started.process.exitValue()
                logger.warn("Process {} ({}) exited with code {} after {}", spec.name, started.process.pid(), exitCode, ran)
                return RunEnd(exitCode, ExitCause.Exited, ran)
            }

            val logFile = (spec.output as? ProcessOutput.ToFile)?.file
            val run = ProcessRun(spec.name, logFile, started.process.toHandle(), restarts, startedAt)
            val tracker = HealthTracker(check.failures, check.startup)
            val streak = HealthyStreak()
            val unhealthySignal = CompletableDeferred<String>()

            return coroutineScope {
                val exitDeferred = async { started.process.onExit().await() }
                val monitor = launch { monitorHealth(check, run, tracker, unhealthySignal, streak) }
                val decided: ExitCause = select {
                    exitDeferred.onAwait { ExitCause.Exited }
                    unhealthySignal.onAwait { reason ->
                        logger.warn("Process {} ({}) is unhealthy ({}) — terminating", spec.name, started.process.pid(), reason)
                        ExitCause.Unhealthy
                    }
                }
                monitor.cancelAndJoin()
                if (decided == ExitCause.Unhealthy) {
                    started.terminate(spec.gracefulStop)
                }
                exitDeferred.await()

                val ran = startedAt.elapsedNow()
                val exitCode = started.process.exitValue()
                if (decided == ExitCause.Exited) {
                    logger.warn("Process {} ({}) exited with code {} after {}", spec.name, started.process.pid(), exitCode, ran)
                } else {
                    logger.warn("Process {} ({}) terminated as unhealthy (exit code {}) after {}", spec.name, started.process.pid(), exitCode, ran)
                }
                RunEnd(exitCode, decided, streak.finish(decided == ExitCause.Exited))
            }
        }

        private suspend fun monitorHealth(
            check: HealthCheck,
            run: ProcessRun,
            tracker: HealthTracker,
            unhealthySignal: CompletableDeferred<String>,
            streak: HealthyStreak,
        ) {
            val probe: RunProbe = try {
                check.probe.attach(run)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                val reason = "probe attach failed: ${e.message ?: e.javaClass.simpleName}"
                logger.warn("Health probe attach for {} failed: {}", spec.name, reason, e)
                unhealthySignal.complete(reason)
                return
            }

            var inFlight: Deferred<ProbeResult>? = null
            var hungLogged = false
            try {
                while (currentCoroutineContext().isActive) {
                    delay(nextDelay(check, tracker, run.uptime))
                    val result: ProbeResult = if (inFlight?.isCompleted == false) {
                        if (!hungLogged) {
                            hungLogged = true
                            logger.warn("Previous health probe for {} is still running — skipping overlapping check", spec.name)
                        }
                        ProbeResult.Unhealthy("previous probe still blocked")
                    } else {
                        hungLogged = false
                        val task = healthProbeScope.async { probe.check() }
                        inFlight = task
                        runProbeWithTimeout(task, check.timeout)
                    }

                    val previousHealth = tracker.current
                    when (val decision = tracker.record(result, run.uptime)) {
                        is HealthTracker.Decision.Continue -> {
                            when (val nextHealth = decision.health) {
                                ProcessHealth.Healthy -> {
                                    streak.onHealthy()
                                    if (previousHealth is ProcessHealth.Starting) {
                                        logger.info("Process {} ({}) is healthy", spec.name, run.pid)
                                    } else if (previousHealth is ProcessHealth.Failing) {
                                        logger.info("Process {} ({}) recovered to healthy", spec.name, run.pid)
                                    }
                                }

                                ProcessHealth.Starting -> {
                                    val reason = (result as? ProbeResult.Unhealthy)?.reason
                                    logger.debug("Process {} ({}) is still starting ({})", spec.name, run.pid, reason ?: "probe returned unhealthy")
                                }

                                is ProcessHealth.Failing -> {
                                    streak.onNotHealthy()
                                    logger.warn(
                                        "Health check for {} ({}) failed ({}/{}){}",
                                        spec.name,
                                        run.pid,
                                        nextHealth.failures,
                                        check.failures,
                                        nextHealth.reason?.let { ": $it" }.orEmpty(),
                                    )
                                }

                                ProcessHealth.Unchecked -> {}
                            }
                            setHealth(decision.health)
                        }

                        is HealthTracker.Decision.Unhealthy -> {
                            streak.onNotHealthy()
                            unhealthySignal.complete(decision.reason)
                            return
                        }
                    }
                }
            } finally {
                inFlight?.cancel()
                withContext(NonCancellable) {
                    runCatching { probe.close() }
                        .onFailure { logger.warn("Closing health probe for {} failed", spec.name, it) }
                }
            }
        }

        private suspend fun runProbeWithTimeout(task: Deferred<ProbeResult>, timeout: Duration): ProbeResult = try {
            withTimeout(timeout) { task.await() }
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            task.cancel()
            ProbeResult.Unhealthy("timed out after $timeout")
        } catch (e: CancellationException) {
            task.cancel()
            throw e
        } catch (e: Throwable) {
            ProbeResult.Unhealthy(e.message ?: e.javaClass.simpleName)
        }

        private fun nextDelay(check: HealthCheck, tracker: HealthTracker, uptime: Duration): Duration {
            if (!tracker.inStartupGrace) return check.every
            if (!check.startup.isFinite()) return check.startupEvery
            val remaining = check.startup - uptime
            if (remaining <= Duration.ZERO) return Duration.ZERO
            return minOf(check.startupEvery, remaining).coerceAtLeast(1.milliseconds)
        }

        private fun giveUp(restarts: Int, cause: ExitCause) {
            logger.error("Process {} reached the limit of {} restarts ({}) — giving up", spec.name, spec.restart.maxRestarts, cause)
            gaveUp = true
            setHealth(ProcessHealth.Unchecked)
            setState(ProcessState.GaveUp(restarts, cause))
        }

        /** selhání spuštění (chybějící binárka, chyba beforeStart) je další pokus, ne konec watchdogu */
        private fun relaunch(restarts: Int): Launched? = try {
            launchProcess(restarts)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("Restart of process ${spec.name} failed", e)
            null
        }

        private fun launchProcess(restarts: Int): Launched {
            spec.beforeStart?.invoke()
            logger.info("Starting process {}: {}", spec.name, spec.command.joinToString(" "))

            // OS redirect (ne pumpa v JVM) — výstup nejde přes rouru, takže ji nemá kdo zaplnit
            val redirect = spec.output.prepareRedirect()
            val started = launch(spec.command, spec.environment, spec.workingDirectory, spec.name) {
                redirectOutput(redirect)
            }
            launched = started
            runCatching { started.process.outputStream.close() }
                .onFailure { logger.warn("Could not close stdin of process ${spec.name}", it) }
            if (restarts == 0 || job?.isCancelled != true) {
                setHealth(if (spec.health != null) ProcessHealth.Starting else ProcessHealth.Unchecked)
                setState(ProcessState.Running(started.process.pid(), restarts))
            }
            logger.info("Process {} started, PID {}", spec.name, started.process.pid())
            return started
        }

        private fun setHealth(value: ProcessHealth) {
            synchronized(lock) { if (current === this) _health.value = value }
        }

        /** Stav hlásí jen aktuální spuštění — stav předchozího watchdogu po novém [start] se zahodí. */
        private fun setState(state: ProcessState) {
            if (current !== this) return
            runCatching { onStateChange(state) }.onFailure { logger.error("State listener of process ${spec.name} failed", it) }
            synchronized(lock) { if (current === this) _state.value = state }
        }
    }
}
