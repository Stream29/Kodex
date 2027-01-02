package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Initial healthy-state merged personal-watermark check interval per API process (§2.6). */
internal val DefaultProjectionOwnerWatermarkCheckInterval: Duration = 250.milliseconds

/** Initial independent per-owner failure retry backoff (§2.6). */
internal val DefaultProjectionOwnerInitialRetryBackoff: Duration = 250.milliseconds

/** Upper bound on independent per-owner failure retry backoff (§2.6). */
internal val DefaultProjectionOwnerMaxRetryBackoff: Duration = 5_000.milliseconds

/** Default bounded concurrency across distinct registered owners on one API process. */
internal const val DefaultProjectionOwnerMaxConcurrentOwners: Int = 4

/** Validated configuration for [ProjectionOwnerScheduler]. */
internal data class ProjectionOwnerSchedulerConfig(
    val watermarkCheckInterval: Duration = DefaultProjectionOwnerWatermarkCheckInterval,
    val initialRetryBackoff: Duration = DefaultProjectionOwnerInitialRetryBackoff,
    val maxRetryBackoff: Duration = DefaultProjectionOwnerMaxRetryBackoff,
    val maxConcurrentOwners: Int = DefaultProjectionOwnerMaxConcurrentOwners,
) {
    init {
        require(watermarkCheckInterval > Duration.ZERO && watermarkCheckInterval < Duration.INFINITE) {
            "watermarkCheckInterval must be positive and finite, got $watermarkCheckInterval."
        }
        require(initialRetryBackoff > Duration.ZERO && initialRetryBackoff < Duration.INFINITE) {
            "initialRetryBackoff must be positive and finite, got $initialRetryBackoff."
        }
        require(maxRetryBackoff >= initialRetryBackoff && maxRetryBackoff < Duration.INFINITE) {
            "maxRetryBackoff ($maxRetryBackoff) must be finite and >= initialRetryBackoff ($initialRetryBackoff)."
        }
        require(maxConcurrentOwners >= 1) {
            "maxConcurrentOwners must be >= 1, got $maxConcurrentOwners."
        }
    }
}

/** Scheduling reason delivered to [ProjectionOwnerConsumer]; never replaces RR consumption or watermarks. */
internal enum class ProjectionOwnerWakeReason {
    /** Periodic merged lightweight personal-watermark check selected this owner (§2.6). */
    WatermarkCheck,

    /** Fast post-commit hint woke this owner immediately without a trailing window (§2.6). */
    CommitHint,

    /** Shared notification channel disconnected; immediate verification requested (§2.6). */
    NotificationDisconnected,

    /** Shared notification channel reconnected; immediate verification requested (§2.6). */
    NotificationReconnected,

    /** Previous bounded consume requested a fair follow-up turn at the ready-queue tail. */
    Continuation,

    /** Independent per-owner retry backoff elapsed after a previous failure (§2.6). */
    RetryBackoff,
}

/** Result of one serialized consumption step for a single [ProjectionOwner]. */
internal sealed interface ProjectionOwnerConsumeOutcome {
    /** Step completed cleanly; resets this owner's independent failure backoff. */
    data object Completed : ProjectionOwnerConsumeOutcome

    /** Step completed bounded work and wants one fair follow-up turn at the queue tail; resets backoff. */
    data object MoreWork : ProjectionOwnerConsumeOutcome

    /** Step failed transiently; caller keeps stored watermark unchanged and scheduler backs off this owner only. */
    data class Failed(val cause: Throwable? = null) : ProjectionOwnerConsumeOutcome
}

/**
 * Narrow callback for the per-API merged lightweight personal-watermark (`H_agent`) check (§2.6).
 *
 * Implementations check only the supplied active registered [owners], never scan catalog/history,
 * never use PostgreSQL `LISTEN`/`NOTIFY` (W70), and never block on tenant resource lanes.
 */
internal fun interface ProjectionOwnerWatermarkChecker {
    suspend fun checkOwners(owners: Set<ProjectionOwner>): Set<ProjectionOwner>
}

/**
 * Narrow callback executing one serialized personal consumption step for [owner] (§2.6, U11).
 *
 * The scheduler never stores or advances `H_agent`; the consumer advances its own position only
 * after confirming incorporation into canonical broadcast or completing an explicit resync.
 */
internal fun interface ProjectionOwnerConsumer {
    suspend fun consume(
        owner: ProjectionOwner,
        reason: ProjectionOwnerWakeReason,
    ): ProjectionOwnerConsumeOutcome
}

/** Identity-scoped active registration handle for one [ProjectionOwner] in [ProjectionOwnerScheduler]. */
internal interface ProjectionOwnerRegistration : CoroutineCloseable {
    val owner: ProjectionOwner
    val isActive: Boolean

    /**
     * Revokes only this registration instance by object identity. Idempotent: repeated calls or
     * closing a superseded handle never disturb another active registration for [owner].
     *
     * When releasing the last active registration for [owner], cancels that owner's in-flight Job;
     * when releasing the last registration across the scheduler, also cancels the background loops.
     */
    fun revoke(): Boolean

    /**
     * Revokes this registration by identity and awaits completion of any cancelled in-flight owner
     * Job and (when releasing the last owner) background runtime Jobs.
     */
    override suspend fun close()
}

/**
 * Lifecycle-bound per-API scheduler for actively registered [ProjectionOwner] subscriptions (§2.6, §4.2, U11).
 *
 * Invariants:
 * - Serves only currently registered [ProjectionOwner]s; unregistered owners are ignored.
 * - Merges lightweight personal-watermark checks at [ProjectionOwnerSchedulerConfig.watermarkCheckInterval]
 *   (healthy initial 250ms) and wakes immediately on commit hints, notification disconnect, and
 *   notification reconnect without any trailing delay.
 * - Serializes consumption per [ProjectionOwner] (including across close/re-register handoffs),
 *   retaining at most one coalesced pending signal while busy.
 * - Schedules distinct owners fairly via FIFO round-robin with bounded concurrency and independent
 *   per-owner exponential backoff on failure; never advances watermarks, scans catalog/history, or
 *   blocks tenant resource lanes.
 * - Tracks registrations and Jobs strictly by object identity (`===`) and tears down background
 *   loops completely when the last registration is released or [close] / parent cancellation occurs.
 */
internal class ProjectionOwnerScheduler(
    parentScope: CoroutineScope,
    private val watermarkChecker: ProjectionOwnerWatermarkChecker,
    private val consumer: ProjectionOwnerConsumer,
    private val config: ProjectionOwnerSchedulerConfig = ProjectionOwnerSchedulerConfig(),
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val isDraining: () -> Boolean = { false },
) : CoroutineCloseable {
    private val schedulerScope: CoroutineScope =
        parentScope.supervisorChildScope(CoroutineName("projection-owner-scheduler"))
    private val stateLock = Any()

    private val owners = LinkedHashMap<ProjectionOwner, OwnerEntry>()
    private val readyQueue = ArrayDeque<OwnerEntry>()
    private val retiringJobs = HashMap<ProjectionOwner, Job>()
    private var activeRuntime: ActiveRuntime? = null
    private var inFlightCount: Int = 0
    private var closed: Boolean = false

    init {
        schedulerScope.coroutineContext.job.invokeOnCompletion {
            val runtimeToClose = synchronized(stateLock) {
                closed = true
                closeAllEntriesLocked(jobsOut = null)
                activeRuntime.also { activeRuntime = null }
            }
            runtimeToClose?.closeChannels()
        }
    }

    val isClosed: Boolean
        get() = synchronized(stateLock) { closed || !schedulerScope.isActive }

    /** Snapshot of currently registered [ProjectionOwner]s on this API process. */
    fun registeredOwners(): Set<ProjectionOwner> = synchronized(stateLock) {
        if (owners.isEmpty()) emptySet() else LinkedHashSet(owners.keys)
    }

    /**
     * Registers an active subscription interest for [owner] and returns an identity-scoped handle.
     *
     * @throws BackendStopping if this scheduler is closed, draining, or its parent scope is inactive.
     */
    fun register(
        owner: ProjectionOwner,
        scheduleImmediately: Boolean = false,
    ): ProjectionOwnerRegistration {
        var startedNewRuntime = false
        var shouldWakeDispatch = false
        val (handle, runtime) = synchronized(stateLock) {
            if (closed || isDraining() || !schedulerScope.isActive) {
                throw BackendStopping()
            }
            val entry = owners.getOrPut(owner) { OwnerEntry(owner) }
            val createdHandle = RegistrationHandle(this, entry)
            entry.handles.add(createdHandle)
            val existingRuntime = activeRuntime
            val targetRuntime = if (existingRuntime != null) {
                existingRuntime
            } else {
                startedNewRuntime = true
                createRuntimeLocked()
            }
            if (scheduleImmediately) {
                shouldWakeDispatch = enqueueOrMarkPendingLocked(entry, ProjectionOwnerWakeReason.WatermarkCheck)
            }
            createdHandle to targetRuntime
        }
        if (startedNewRuntime) {
            runtime.start()
        }
        if (shouldWakeDispatch) {
            runtime.dispatchWake.trySend(Unit)
        }
        return handle
    }

    /**
     * Immediately wakes consumption for a registered [owner] upon a post-commit hint without any
     * trailing window (§2.6). Returns `false` if this scheduler is closed or [owner] is not registered.
     */
    fun notifyCommitHint(owner: ProjectionOwner): Boolean {
        var shouldWakeDispatch = false
        val runtime = synchronized(stateLock) {
            if (closed || isDraining()) return false
            val entry = owners[owner] ?: return false
            shouldWakeDispatch = enqueueOrMarkPendingLocked(entry, ProjectionOwnerWakeReason.CommitHint)
            activeRuntime
        }
        if (shouldWakeDispatch) {
            runtime?.dispatchWake?.trySend(Unit)
        }
        return true
    }

    /**
     * Immediately wakes consumption for all currently registered owners in [targetOwners] without any
     * trailing window (§2.6). Returns the count of registered owners signaled.
     */
    fun notifyCommitHints(targetOwners: Collection<ProjectionOwner>): Int {
        if (targetOwners.isEmpty()) return 0
        var signaledCount = 0
        var shouldWakeDispatch = false
        val runtime = synchronized(stateLock) {
            if (closed || isDraining() || owners.isEmpty()) return 0
            val seen = HashSet<ProjectionOwner>(targetOwners.size)
            for (owner in targetOwners) {
                if (!seen.add(owner)) continue
                val entry = owners[owner] ?: continue
                signaledCount += 1
                if (enqueueOrMarkPendingLocked(entry, ProjectionOwnerWakeReason.CommitHint)) {
                    shouldWakeDispatch = true
                }
            }
            activeRuntime
        }
        if (shouldWakeDispatch) {
            runtime?.dispatchWake?.trySend(Unit)
        }
        return signaledCount
    }

    /** Immediately triggers merged lightweight watermark verification after notification disconnect (§2.6). */
    fun notifyNotificationDisconnected() {
        signalImmediateWatermarkCheck(ProjectionOwnerWakeReason.NotificationDisconnected)
    }

    /** Immediately triggers merged lightweight watermark verification after notification recovery (§2.6). */
    fun notifyNotificationReconnected() {
        signalImmediateWatermarkCheck(ProjectionOwnerWakeReason.NotificationReconnected)
    }

    override suspend fun close() {
        val jobsToCancel = ArrayList<Job>()
        val runtimeToClose: ActiveRuntime?
        synchronized(stateLock) {
            closed = true
            closeAllEntriesLocked(jobsToCancel)
            runtimeToClose = activeRuntime
            activeRuntime = null
        }
        for (job in jobsToCancel) {
            job.cancel()
        }
        runtimeToClose?.closeChannels()
        schedulerScope.cancelAndJoin()
    }

    private fun signalImmediateWatermarkCheck(reason: ProjectionOwnerWakeReason) {
        val runtime = synchronized(stateLock) {
            if (closed || isDraining() || owners.isEmpty()) return
            val rt = activeRuntime ?: return
            rt.pendingWatermarkReason = mergeWakeReason(rt.pendingWatermarkReason, reason)
            for (entry in owners.values) {
                if (entry.closed) continue
                if (entry.running) {
                    entry.pendingRerun = true
                    entry.pendingReason = mergeWakeReason(entry.pendingReason, reason)
                } else if (entry.queued) {
                    entry.pendingReason = mergeWakeReason(entry.pendingReason, reason)
                }
            }
            rt
        }
        runtime.watermarkWake.trySend(Unit)
    }

    private fun createRuntimeLocked(): ActiveRuntime {
        val runtimeScope = schedulerScope.supervisorChildScope(CoroutineName("projection-owner-scheduler-runtime"))
        val dispatchWake = Channel<Unit>(Channel.CONFLATED)
        val watermarkWake = Channel<Unit>(Channel.CONFLATED)
        lateinit var runtime: ActiveRuntime
        val dispatchJob = runtimeScope.launch(
            context = CoroutineName("projection-owner-scheduler-dispatch"),
            start = CoroutineStart.LAZY,
        ) {
            runDispatchLoop(runtime)
        }
        val watermarkJob = runtimeScope.launch(
            context = CoroutineName("projection-owner-scheduler-watermark"),
            start = CoroutineStart.LAZY,
        ) {
            runWatermarkLoop(runtime)
        }
        runtime = ActiveRuntime(
            scope = runtimeScope,
            dispatchWake = dispatchWake,
            watermarkWake = watermarkWake,
            dispatchJob = dispatchJob,
            watermarkJob = watermarkJob,
        )
        activeRuntime = runtime
        runtimeScope.coroutineContext.job.invokeOnCompletion {
            synchronized(stateLock) {
                if (activeRuntime === runtime) {
                    activeRuntime = null
                }
            }
            runtime.closeChannels()
        }
        return runtime
    }

    private suspend fun runWatermarkLoop(runtime: ActiveRuntime) {
        var consecutiveFailures = 0
        while (currentCoroutineContext().isActive) {
            val waitDuration = if (consecutiveFailures == 0) {
                config.watermarkCheckInterval
            } else {
                computeRetryBackoff(consecutiveFailures)
            }
            val reason = awaitNextWatermarkTrigger(runtime, waitDuration) ?: return
            val eligibleOwners = synchronized(stateLock) {
                if (closed || isDraining() || activeRuntime !== runtime) return
                collectEligibleOwnersForWatermarkCheckLocked()
            }
            if (eligibleOwners.isEmpty()) {
                consecutiveFailures = 0
                continue
            }
            val dirtyOwners = try {
                watermarkChecker.checkOwners(eligibleOwners)
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                consecutiveFailures = nextFailureCount(consecutiveFailures)
                serverLogger.warn(cancelled.forDiagnosticLog()) {
                    "Merged personal watermark check timed out for ${eligibleOwners.size} registered owner(s); backing off."
                }
                continue
            } catch (failure: Exception) {
                consecutiveFailures = nextFailureCount(consecutiveFailures)
                serverLogger.warn(failure.forDiagnosticLog()) {
                    "Merged personal watermark check failed for ${eligibleOwners.size} registered owner(s); backing off."
                }
                continue
            }
            consecutiveFailures = 0
            if (dirtyOwners.isNotEmpty()) {
                var shouldWakeDispatch = false
                synchronized(stateLock) {
                    if (closed || isDraining() || activeRuntime !== runtime) return
                    for (owner in dirtyOwners) {
                        val entry = owners[owner] ?: continue
                        if (enqueueOrMarkPendingLocked(entry, reason)) {
                            shouldWakeDispatch = true
                        }
                    }
                }
                if (shouldWakeDispatch) {
                    runtime.dispatchWake.trySend(Unit)
                }
            }
        }
    }

    private suspend fun awaitNextWatermarkTrigger(
        runtime: ActiveRuntime,
        waitDuration: Duration,
    ): ProjectionOwnerWakeReason? {
        val deadline = timeSource.markNow() + waitDuration
        while (currentCoroutineContext().isActive) {
            val immediate = synchronized(stateLock) {
                if (closed || isDraining() || activeRuntime !== runtime) return null
                runtime.pendingWatermarkReason.also { runtime.pendingWatermarkReason = null }
            }
            if (immediate != null) {
                return immediate
            }
            val remaining = deadline - timeSource.markNow()
            if (remaining <= Duration.ZERO) {
                return ProjectionOwnerWakeReason.WatermarkCheck
            }
            val signal = withTimeoutOrNull(remaining) { runtime.watermarkWake.receiveCatching() }
            if (signal != null && signal.isClosed) {
                return null
            }
        }
        return null
    }

    private suspend fun runDispatchLoop(runtime: ActiveRuntime) {
        while (currentCoroutineContext().isActive) {
            runtime.dispatchWake.tryReceive()
            val now = timeSource.markNow()
            var nextBackoffDelay: Duration? = null
            val jobsToStart = ArrayList<Job>()
            synchronized(stateLock) {
                if (closed || isDraining() || activeRuntime !== runtime) return
                val earliestBackoff = promoteElapsedBackoffsLocked(now)
                dispatchReadyOwnersLocked(runtime, jobsToStart)
                if (earliestBackoff != null) {
                    val remaining = earliestBackoff - now
                    nextBackoffDelay = if (remaining > Duration.ZERO) remaining else Duration.ZERO
                }
            }
            for (job in jobsToStart) {
                job.start()
            }
            val shouldWait = synchronized(stateLock) {
                if (closed || isDraining() || activeRuntime !== runtime) return
                !hasDispatchableReadyOwnerLocked()
            }
            if (!shouldWait) {
                continue
            }
            val delayDuration = nextBackoffDelay
            if (delayDuration == null) {
                val signal = runtime.dispatchWake.receiveCatching()
                if (signal.isClosed) return
            } else if (delayDuration > Duration.ZERO) {
                val signal = withTimeoutOrNull(delayDuration) { runtime.dispatchWake.receiveCatching() }
                if (signal != null && signal.isClosed) return
            }
        }
    }

    private fun promoteElapsedBackoffsLocked(now: ComparableTimeMark): ComparableTimeMark? {
        var earliestPending: ComparableTimeMark? = null
        for (entry in owners.values) {
            if (entry.closed) continue
            val deadline = entry.backoffUntil ?: continue
            if (deadline <= now) {
                entry.backoffUntil = null
                if (!entry.running && !entry.queued) {
                    entry.queued = true
                    readyQueue.addLast(entry)
                }
            } else if (earliestPending == null || deadline < earliestPending) {
                earliestPending = deadline
            }
        }
        return earliestPending
    }

    private fun dispatchReadyOwnersLocked(
        runtime: ActiveRuntime,
        jobsToStart: MutableList<Job>,
    ) {
        var index = 0
        while (inFlightCount < config.maxConcurrentOwners && index < readyQueue.size) {
            val entry = readyQueue[index]
            if (entry.closed || owners[entry.owner] !== entry) {
                readyQueue.removeAt(index)
                entry.queued = false
                continue
            }
            val retiring = retiringJobs[entry.owner]
            if (retiring != null && !retiring.isCompleted) {
                index += 1
                continue
            }
            readyQueue.removeAt(index)
            entry.queued = false
            entry.running = true
            val reason = entry.pendingReason ?: ProjectionOwnerWakeReason.WatermarkCheck
            entry.pendingReason = null
            entry.pendingRerun = false
            inFlightCount += 1
            val job = createOwnerConsumeJobLocked(runtime, entry, reason)
            jobsToStart.add(job)
        }
    }

    private fun createOwnerConsumeJobLocked(
        runtime: ActiveRuntime,
        entry: OwnerEntry,
        reason: ProjectionOwnerWakeReason,
    ): Job {
        val slot = DispatchSlot()
        val job = runtime.scope.launch(
            context = CoroutineName("projection-owner-${entry.owner.tenantId.value}-${entry.owner.ownerUserId.value}"),
            start = CoroutineStart.LAZY,
        ) {
            runOwnerConsume(entry, reason, slot)
        }
        entry.activeJob = job
        job.invokeOnCompletion {
            var wakeRuntime: ActiveRuntime? = null
            synchronized(stateLock) {
                if (!slot.released) {
                    slot.released = true
                    inFlightCount -= 1
                    entry.running = false
                    if (entry.activeJob === job) {
                        entry.activeJob = null
                    }
                    wakeRuntime = activeRuntime
                }
                if (retiringJobs[entry.owner] === job) {
                    retiringJobs.remove(entry.owner)
                    wakeRuntime = activeRuntime
                }
            }
            wakeRuntime?.dispatchWake?.trySend(Unit)
        }
        return job
    }

    private suspend fun runOwnerConsume(
        entry: OwnerEntry,
        reason: ProjectionOwnerWakeReason,
        slot: DispatchSlot,
    ) {
        val outcome = try {
            consumer.consume(entry.owner, reason)
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            serverLogger.warn(cancelled.forDiagnosticLog()) {
                "Personal projection consumption timed out for owner ${entry.owner.tenantId.value}/${entry.owner.ownerUserId.value}; keeping watermark unchanged."
            }
            ProjectionOwnerConsumeOutcome.Failed(cancelled)
        } catch (failure: Exception) {
            serverLogger.warn(failure.forDiagnosticLog()) {
                "Personal projection consumption failed for owner ${entry.owner.tenantId.value}/${entry.owner.ownerUserId.value}; keeping watermark unchanged."
            }
            ProjectionOwnerConsumeOutcome.Failed(failure)
        }
        val myJob = currentCoroutineContext().job
        var wakeRuntime: ActiveRuntime? = null
        synchronized(stateLock) {
            if (!slot.released) {
                slot.released = true
                inFlightCount -= 1
                entry.running = false
                if (entry.activeJob === myJob) {
                    entry.activeJob = null
                }
                if (!closed && !isDraining() && !entry.closed && owners[entry.owner] === entry) {
                    applyConsumeOutcomeLocked(entry, outcome)
                }
                wakeRuntime = activeRuntime
            }
        }
        wakeRuntime?.dispatchWake?.trySend(Unit)
    }

    private fun applyConsumeOutcomeLocked(
        entry: OwnerEntry,
        outcome: ProjectionOwnerConsumeOutcome,
    ) {
        when (outcome) {
            ProjectionOwnerConsumeOutcome.Completed -> {
                entry.consecutiveFailures = 0
                entry.backoffUntil = null
                if (entry.pendingRerun) {
                    entry.pendingRerun = false
                    if (!entry.queued) {
                        entry.queued = true
                        readyQueue.addLast(entry)
                    }
                }
            }

            ProjectionOwnerConsumeOutcome.MoreWork -> {
                entry.consecutiveFailures = 0
                entry.backoffUntil = null
                entry.pendingRerun = false
                entry.pendingReason = mergeWakeReason(entry.pendingReason, ProjectionOwnerWakeReason.Continuation)
                if (!entry.queued) {
                    entry.queued = true
                    readyQueue.addLast(entry)
                }
            }

            is ProjectionOwnerConsumeOutcome.Failed -> {
                entry.consecutiveFailures = nextFailureCount(entry.consecutiveFailures)
                entry.pendingRerun = false
                entry.pendingReason = mergeWakeReason(entry.pendingReason, ProjectionOwnerWakeReason.RetryBackoff)
                entry.backoffUntil = timeSource.markNow() + computeRetryBackoff(entry.consecutiveFailures)
            }
        }
    }

    private fun hasDispatchableReadyOwnerLocked(): Boolean {
        if (inFlightCount >= config.maxConcurrentOwners || readyQueue.isEmpty()) return false
        for (entry in readyQueue) {
            if (entry.closed || owners[entry.owner] !== entry) continue
            val retiring = retiringJobs[entry.owner]
            if (retiring == null || retiring.isCompleted) {
                return true
            }
        }
        return false
    }

    private fun collectEligibleOwnersForWatermarkCheckLocked(): Set<ProjectionOwner> {
        val eligible = LinkedHashSet<ProjectionOwner>()
        for (entry in owners.values) {
            if (!entry.closed && !entry.running && !entry.queued && entry.backoffUntil == null) {
                eligible.add(entry.owner)
            }
        }
        return eligible
    }

    private fun enqueueOrMarkPendingLocked(
        entry: OwnerEntry,
        reason: ProjectionOwnerWakeReason,
    ): Boolean {
        if (entry.closed || owners[entry.owner] !== entry) return false
        entry.pendingReason = mergeWakeReason(entry.pendingReason, reason)
        if (entry.running) {
            entry.pendingRerun = true
            return false
        }
        if (entry.backoffUntil != null) {
            return false
        }
        if (entry.queued) {
            return false
        }
        entry.queued = true
        readyQueue.addLast(entry)
        return true
    }

    private fun closeAllEntriesLocked(jobsOut: MutableList<Job>?) {
        for (entry in owners.values) {
            entry.closed = true
            entry.queued = false
            entry.pendingRerun = false
            entry.backoffUntil = null
            for (handle in entry.handles) {
                handle.revoked = true
            }
            entry.handles.clear()
            entry.activeJob?.let { job ->
                if (!job.isCompleted) {
                    retiringJobs[entry.owner] = job
                    jobsOut?.add(job)
                }
            }
        }
        owners.clear()
        readyQueue.clear()
    }

    private fun isHandleActive(handle: RegistrationHandle): Boolean = synchronized(stateLock) {
        val entry = handle.entry
        !closed && !handle.revoked && !entry.closed && owners[entry.owner] === entry
    }

    private fun revokeHandle(handle: RegistrationHandle): Boolean {
        val capturedJob: Job?
        val capturedRuntime: ActiveRuntime?
        synchronized(stateLock) {
            if (handle.revoked) return false
            handle.revoked = true
            val entry = handle.entry
            entry.handles.remove(handle)
            if (entry.handles.isNotEmpty() || entry.closed) {
                capturedJob = null
                capturedRuntime = null
            } else {
                entry.closed = true
                if (entry.queued) {
                    entry.queued = false
                    readyQueue.remove(entry)
                }
                entry.pendingRerun = false
                entry.backoffUntil = null
                if (owners[entry.owner] === entry) {
                    owners.remove(entry.owner)
                }
                capturedJob = entry.activeJob?.takeIf { !it.isCompleted }
                if (capturedJob != null) {
                    retiringJobs[entry.owner] = capturedJob
                }
                capturedRuntime = if (owners.isEmpty()) {
                    activeRuntime.also { activeRuntime = null }
                } else {
                    null
                }
                handle.stopJob = capturedJob
                handle.stopRuntime = capturedRuntime
            }
        }
        capturedJob?.cancel()
        if (capturedRuntime != null) {
            capturedRuntime.closeChannels()
            capturedRuntime.scope.coroutineContext.job.cancel()
        }
        return true
    }

    private suspend fun closeHandle(handle: RegistrationHandle) {
        revokeHandle(handle)
        val (jobToJoin, runtimeToJoin) = synchronized(stateLock) {
            handle.stopJob to handle.stopRuntime
        }
        try {
            jobToJoin?.join()
            runtimeToJoin?.scope?.cancelAndJoin()
        } finally {
            synchronized(stateLock) {
                if (handle.stopJob === jobToJoin) handle.stopJob = null
                if (handle.stopRuntime === runtimeToJoin) handle.stopRuntime = null
            }
        }
    }

    private fun computeRetryBackoff(consecutiveFailures: Int): Duration {
        var current = config.initialRetryBackoff
        val doublings = (consecutiveFailures - 1).coerceAtLeast(0)
        repeat(doublings) {
            if (current >= config.maxRetryBackoff) return config.maxRetryBackoff
            val doubled = current * 2
            current = if (doubled >= config.maxRetryBackoff || doubled < current) {
                config.maxRetryBackoff
            } else {
                doubled
            }
        }
        return current
    }

    private fun nextFailureCount(current: Int): Int =
        if (current < Int.MAX_VALUE) current + 1 else Int.MAX_VALUE

    private fun mergeWakeReason(
        existing: ProjectionOwnerWakeReason?,
        incoming: ProjectionOwnerWakeReason,
    ): ProjectionOwnerWakeReason {
        if (existing == null) return incoming
        return if (incoming.priority() >= existing.priority()) incoming else existing
    }

    private fun ProjectionOwnerWakeReason.priority(): Int = when (this) {
        ProjectionOwnerWakeReason.RetryBackoff -> 0
        ProjectionOwnerWakeReason.Continuation -> 1
        ProjectionOwnerWakeReason.WatermarkCheck -> 2
        ProjectionOwnerWakeReason.CommitHint -> 3
        ProjectionOwnerWakeReason.NotificationDisconnected -> 4
        ProjectionOwnerWakeReason.NotificationReconnected -> 5
    }

    private class DispatchSlot {
        var released: Boolean = false
    }

    private class ActiveRuntime(
        val scope: CoroutineScope,
        val dispatchWake: Channel<Unit>,
        val watermarkWake: Channel<Unit>,
        val dispatchJob: Job,
        val watermarkJob: Job,
    ) {
        var pendingWatermarkReason: ProjectionOwnerWakeReason? = null

        fun start() {
            dispatchJob.start()
            watermarkJob.start()
        }

        fun closeChannels() {
            dispatchWake.close()
            watermarkWake.close()
        }
    }

    private class OwnerEntry(val owner: ProjectionOwner) {
        val handles = LinkedHashSet<RegistrationHandle>()
        var closed: Boolean = false
        var queued: Boolean = false
        var running: Boolean = false
        var pendingRerun: Boolean = false
        var pendingReason: ProjectionOwnerWakeReason? = null
        var activeJob: Job? = null
        var consecutiveFailures: Int = 0
        var backoffUntil: ComparableTimeMark? = null
    }

    private class RegistrationHandle(
        private val scheduler: ProjectionOwnerScheduler,
        val entry: OwnerEntry,
    ) : ProjectionOwnerRegistration {
        var revoked: Boolean = false
        var stopJob: Job? = null
        var stopRuntime: ActiveRuntime? = null

        override val owner: ProjectionOwner
            get() = entry.owner

        override val isActive: Boolean
            get() = scheduler.isHandleActive(this)

        override fun revoke(): Boolean = scheduler.revokeHandle(this)

        override suspend fun close() = scheduler.closeHandle(this)
    }
}
