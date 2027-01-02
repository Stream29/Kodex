package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.postgres.ResourceProjectionReader
import io.github.stream29.kodex.agentsession.postgres.ResourceWatermarkReadResult
import io.github.stream29.kodex.app.backend.persistence.CloudCommitHints
import io.github.stream29.kodex.app.backend.persistence.ProjectionHintRecheckReason
import io.github.stream29.kodex.app.backend.persistence.ResourceProjectionHint
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionJournalLimits
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceContinuityResult
import io.github.stream29.kodex.app.sessioncatalog.contract.ResourceWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.verifyResourceWatermarkContinuity
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.ComparableTimeMark
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Initial healthy-state lightweight resource-watermark check interval per API process (§2.6). */
internal val DefaultTenantResourceWatermarkCheckInterval: Duration = 250.milliseconds

/** Initial independent per-tenant failure / pending-recheck retry backoff (§2.6). */
internal val DefaultTenantResourceInitialRetryBackoff: Duration = 250.milliseconds

/** Upper bound on independent per-tenant retry backoff (§2.6). */
internal val DefaultTenantResourceMaxRetryBackoff: Duration = 5_000.milliseconds

/** Default bounded concurrency across distinct registered tenants on one API process. */
internal const val DefaultTenantResourceMaxConcurrentTenants: Int = 4

/** Maximum consecutive immediate fair continuations before backing off unresolved pending rechecks. */
internal const val DefaultTenantResourceMaxImmediateContinuations: Int = 2

/** Validated configuration for [TenantResourceScheduler]. */
internal data class TenantResourceSchedulerConfig(
    val watermarkCheckInterval: Duration = DefaultTenantResourceWatermarkCheckInterval,
    val initialRetryBackoff: Duration = DefaultTenantResourceInitialRetryBackoff,
    val maxRetryBackoff: Duration = DefaultTenantResourceMaxRetryBackoff,
    val maxConcurrentTenants: Int = DefaultTenantResourceMaxConcurrentTenants,
    val maxEntriesPerPoll: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
    val maxImmediateContinuations: Int = DefaultTenantResourceMaxImmediateContinuations,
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
        require(maxConcurrentTenants >= 1) {
            "maxConcurrentTenants must be >= 1, got $maxConcurrentTenants."
        }
        require(maxEntriesPerPoll >= 1) {
            "maxEntriesPerPoll must be >= 1, got $maxEntriesPerPoll."
        }
        require(maxImmediateContinuations >= 1) {
            "maxImmediateContinuations must be >= 1, got $maxImmediateContinuations."
        }
    }
}

/** Wakeup reason tracked by [TenantResourceScheduler]; never replaces RR consumption or watermarks. */
internal enum class TenantResourceWakeReason {
    /** Independent per-tenant failure or pending-recheck retry backoff elapsed (§2.6). */
    RetryBackoff,

    /** Previous bounded poll left fresh pending recheck obligations; fair turn at ready-queue tail. */
    Continuation,

    /** Periodic lightweight resource-watermark check selected this tenant (§2.6). */
    WatermarkCheck,

    /** Fast post-commit resource hint woke this tenant immediately without a trailing window (§2.6). */
    CommitHint,

    /** Hint channel confirmed initial subscription; immediate verification closes subscribe/read gap. */
    SubscriptionConfirmed,

    /** Bounded resource hint capacity overflowed or wildcard/malformed hint arrived; verify immediately. */
    HintOverflow,

    /** Shared resource hint channel disconnected; immediate verification requested (§2.6). */
    NotificationDisconnected,

    /** Shared resource hint channel reconnected; immediate verification requested (§2.6). */
    NotificationReconnected,
}

/** Read-only snapshot of one active [TenantResourceLane]'s authoritative local resource state. */
internal data class TenantResourceLocalState(
    val confirmedWatermark: ResourceWatermark?,
    val needsRecheck: Boolean,
)

/**
 * Narrow callback for lightweight resource-watermark (`h_resource`) verification across currently
 * registered tenants on one API process (§2.6, W70).
 *
 * Must only inspect the supplied active registered [tenants], never advance watermarks, never use
 * PostgreSQL `LISTEN`/`NOTIFY`, and never read or block personal 8-lane `H_agent`.
 */
internal fun interface TenantResourceWatermarkChecker {
    suspend fun checkTenants(tenants: Map<TenantId, TenantResourceLocalState>): Set<TenantId>
}

/**
 * Evaluates whether a tenant's lightweight resource watermark snapshot [readResult] requires
 * scheduling [TenantResourceLane.pollOnce] against [localWatermark] and [hasPendingRecheck] (§2.6).
 *
 * Only a verified active tenant with intact continuous resource lane bounds and
 * `localWatermark == tail` with no pending recheck obligations returns `false`.
 */
internal fun tenantNeedsResourceConsumption(
    localWatermark: ResourceWatermark?,
    hasPendingRecheck: Boolean,
    readResult: ResourceWatermarkReadResult?,
): Boolean {
    if (hasPendingRecheck || localWatermark == null || readResult == null) {
        return true
    }
    return when (readResult) {
        is ResourceWatermarkReadResult.TenantUnavailable -> true
        is ResourceWatermarkReadResult.RebuildResourceCoverageRequired -> true
        is ResourceWatermarkReadResult.Ready -> when (
            val continuity = verifyResourceWatermarkContinuity(
                previous = localWatermark,
                bounds = readResult.bounds,
            )
        ) {
            is ResourceContinuityResult.RebuildResourceCoverageRequired -> true
            is ResourceContinuityResult.Continuous -> continuity.hasChanges
        }
    }
}

/**
 * Default [TenantResourceWatermarkChecker] reusing [ResourceProjectionReader.readWatermark] without
 * maintaining a second watermark copy; tenants already carrying pending rechecks or uninitialized
 * cursors are marked dirty directly without an extra watermark read.
 */
internal class ReaderTenantResourceWatermarkChecker(
    private val reader: ResourceProjectionReader,
) : TenantResourceWatermarkChecker {
    override suspend fun checkTenants(
        tenants: Map<TenantId, TenantResourceLocalState>,
    ): Set<TenantId> {
        currentCoroutineContext().ensureActive()
        if (tenants.isEmpty()) return emptySet()
        val dirty = LinkedHashSet<TenantId>()
        for ((tenantId, localState) in tenants) {
            currentCoroutineContext().ensureActive()
            if (localState.needsRecheck || localState.confirmedWatermark == null) {
                dirty.add(tenantId)
                continue
            }
            val readResult = reader.readWatermark(tenantId)
            if (tenantNeedsResourceConsumption(localState.confirmedWatermark, localState.needsRecheck, readResult)) {
                dirty.add(tenantId)
            }
        }
        return dirty
    }
}

/** Identity-scoped active subscriber handle registered on [TenantResourceScheduler]. */
internal interface TenantResourceSchedulerRegistration : CoroutineCloseable {
    val tenantId: TenantId
    val owner: ProjectionOwner
    val caller: UserContext
    val isActive: Boolean
    val hasPendingRecheckObligation: Boolean

    /**
     * Revokes strictly this registration instance by object identity (`===`). Idempotent: repeated
     * calls or closing a superseded handle never disturb other active registrations.
     *
     * Releasing the last registration for [tenantId] cancels that tenant's in-flight poll job and
     * removes its lane; releasing the last registration across the scheduler cancels background
     * loops and releases the upstream resource hint subscription.
     */
    fun revoke(): Boolean

    /**
     * Revokes this registration by identity and awaits completion of any in-flight callback for
     * this handle, plus cancelled tenant/runtime teardown when releasing the last registration
     * (without deadlocking on re-entrant self-close).
     */
    override suspend fun close()
}

/**
 * Per-API multi-tenant scheduler driving independent [TenantResourceLane]s from
 * [CloudCommitHints.subscribeResourceProjectionHints] and lightweight `h_resource` watermark checks
 * (§2.6, §3.3, §3.5, §4.2, U11).
 *
 * Invariants:
 * - Strictly orthogonal to personal 8-lane `H_agent`: never reads, waits on, blocks, or advances
 *   personal projections or [ProjectionOwnerScheduler].
 * - Serves only currently registered tenants/subscribers; unregistered tenants are ignored.
 * - Serializes consumption strictly per tenant (including across unregister/re-register handoffs),
 *   delegating cursor and ticket confirmation exclusively to [TenantResourceLane.pollOnce].
 * - Merges fast post-commit resource hints with lightweight watermark verification; wakes
 *   immediately on commit hints, subscription confirmation, disconnect, reconnect, and overflow
 *   with no trailing delay window.
 * - Schedules distinct tenants fairly via FIFO round-robin with bounded concurrency and independent
 *   per-tenant exponential backoff on failures, `RebuildPending`, `TenantUnavailable`, or deferred
 *   rebuilds while preserving cursor position and pending recheck obligations.
 * - Tracks registrations strictly by object identity (`===`); releasing the last registration or
 *   entering drain / [close] cancels and joins in-flight coroutines and releases upstream hint
 *   subscriptions cleanly.
 */
internal class TenantResourceScheduler(
    parentScope: CoroutineScope,
    private val reader: ResourceProjectionReader,
    private val resourceHints: () -> Flow<ResourceProjectionHint>,
    private val watermarkChecker: TenantResourceWatermarkChecker = ReaderTenantResourceWatermarkChecker(reader),
    private val config: TenantResourceSchedulerConfig = TenantResourceSchedulerConfig(),
    private val timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
    private val isDraining: () -> Boolean = { false },
) : CoroutineCloseable {
    constructor(
        parentScope: CoroutineScope,
        reader: ResourceProjectionReader,
        hints: CloudCommitHints,
        watermarkChecker: TenantResourceWatermarkChecker = ReaderTenantResourceWatermarkChecker(reader),
        config: TenantResourceSchedulerConfig = TenantResourceSchedulerConfig(),
        timeSource: TimeSource.WithComparableMarks = TimeSource.Monotonic,
        isDraining: () -> Boolean = { false },
    ) : this(
        parentScope = parentScope,
        reader = reader,
        resourceHints = hints::subscribeResourceProjectionHints,
        watermarkChecker = watermarkChecker,
        config = config,
        timeSource = timeSource,
        isDraining = isDraining,
    )

    private val schedulerScope: CoroutineScope =
        parentScope.supervisorChildScope(CoroutineName("tenant-resource-scheduler"))
    private val stateLock: Any = Any()

    private val tenants: LinkedHashMap<TenantId, TenantEntry> = LinkedHashMap()
    private val readyQueue: ArrayDeque<TenantEntry> = ArrayDeque()
    private val retiringJobs: HashMap<TenantId, Job> = HashMap()
    private var activeRuntime: ActiveRuntime? = null
    private var inFlightCount: Int = 0
    private var closed: Boolean = false

    init {
        schedulerScope.coroutineContext.job.invokeOnCompletion {
            val (teardown, runtimeToClose) = synchronized(stateLock) {
                closed = true
                val entries = closeAllEntriesLocked()
                val runtime = activeRuntime.also { activeRuntime = null }
                entries to runtime
            }
            for (job in teardown.jobs) {
                job.cancel()
            }
            runtimeToClose?.closeChannels()
        }
    }

    val isClosed: Boolean
        get() = synchronized(stateLock) { closed || !schedulerScope.isActive }

    /** Snapshot of currently registered tenants on this API process. */
    fun registeredTenants(): Set<TenantId> = synchronized(stateLock) {
        if (tenants.isEmpty()) emptySet() else LinkedHashSet(tenants.keys)
    }

    /** Snapshot of currently registered owners across all active tenants on this API process. */
    fun registeredOwners(): Set<ProjectionOwner> = synchronized(stateLock) {
        if (tenants.isEmpty()) {
            emptySet()
        } else {
            val out = LinkedHashSet<ProjectionOwner>()
            for (entry in tenants.values) {
                out.addAll(entry.lane.registeredOwners())
            }
            out
        }
    }

    /** Read-only snapshot of one active tenant lane's local confirmed watermark, or `null`. */
    fun confirmedWatermarkOrNull(tenantId: TenantId): ResourceWatermark? = synchronized(stateLock) {
        tenants[tenantId]?.lane?.confirmedWatermark
    }

    /**
     * Registers an active subscriber on [caller.tenantId]'s [TenantResourceLane] and returns an
     * identity-scoped [TenantResourceSchedulerRegistration].
     *
     * @throws BackendStopping if this scheduler is closed, draining, or its parent scope is inactive.
     */
    fun register(
        caller: UserContext,
        subscriber: TenantResourceSubscriber,
        requiresInitialRecheck: Boolean = false,
        scheduleImmediately: Boolean = false,
    ): TenantResourceSchedulerRegistration {
        var startedNewRuntime = false
        var shouldWakeDispatch = false
        val (handle, runtime) = synchronized(stateLock) {
            if (closed || isDraining() || !schedulerScope.isActive) {
                throw BackendStopping()
            }
            val entry = tenants.getOrPut(caller.tenantId) {
                TenantEntry(
                    tenantId = caller.tenantId,
                    lane = TenantResourceLane(
                        tenantId = caller.tenantId,
                        reader = reader,
                    ),
                )
            }
            val laneRegistration = entry.lane.register(
                caller = caller,
                subscriber = subscriber,
                requiresInitialRecheck = requiresInitialRecheck,
            )
            val createdHandle = RegistrationHandle(
                scheduler = this,
                entry = entry,
                laneRegistration = laneRegistration,
            )
            entry.handles.add(createdHandle)
            val existingRuntime = activeRuntime
            val targetRuntime = if (existingRuntime != null) {
                existingRuntime
            } else {
                startedNewRuntime = true
                createRuntimeLocked()
            }
            if (scheduleImmediately) {
                shouldWakeDispatch = enqueueOrMarkPendingLocked(entry, TenantResourceWakeReason.WatermarkCheck)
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
     * Immediately wakes resource consumption for registered [tenantId] upon a post-commit resource
     * hint without any trailing window (§2.6). Returns `false` if closed, draining, or unregistered.
     */
    fun notifyCommitHint(tenantId: TenantId): Boolean {
        var shouldWakeDispatch = false
        val runtime = synchronized(stateLock) {
            if (closed || isDraining()) return false
            val entry = tenants[tenantId] ?: return false
            shouldWakeDispatch = enqueueOrMarkPendingLocked(entry, TenantResourceWakeReason.CommitHint)
            activeRuntime
        }
        if (shouldWakeDispatch) {
            runtime?.dispatchWake?.trySend(Unit)
        }
        return true
    }

    /**
     * Immediately wakes resource consumption for all currently registered tenants in [targetTenants]
     * without any trailing window (§2.6). Returns the count of registered tenants signaled.
     */
    fun notifyCommitHints(targetTenants: Collection<TenantId>): Int {
        if (targetTenants.isEmpty()) return 0
        var signaledCount = 0
        var shouldWakeDispatch = false
        val runtime = synchronized(stateLock) {
            if (closed || isDraining() || tenants.isEmpty()) return 0
            val seen = HashSet<TenantId>(targetTenants.size)
            for (tenantId in targetTenants) {
                if (!seen.add(tenantId)) continue
                val entry = tenants[tenantId] ?: continue
                signaledCount += 1
                if (enqueueOrMarkPendingLocked(entry, TenantResourceWakeReason.CommitHint)) {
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

    /** Immediately triggers lightweight watermark verification after resource hint disconnect (§2.6). */
    fun notifyNotificationDisconnected() {
        signalImmediateWatermarkCheck(TenantResourceWakeReason.NotificationDisconnected)
    }

    /** Immediately triggers lightweight watermark verification after resource hint recovery (§2.6). */
    fun notifyNotificationReconnected() {
        signalImmediateWatermarkCheck(TenantResourceWakeReason.NotificationReconnected)
    }

    /** Immediately triggers lightweight watermark verification after resource hint overflow (§2.6). */
    fun notifyHintOverflow() {
        signalImmediateWatermarkCheck(TenantResourceWakeReason.HintOverflow)
    }

    /**
     * Explicitly marks registered [tenantId]'s independent resource lane for resource-only rebuild
     * and schedules immediate consumption if not currently backing off. Returns `false` if closed,
     * draining, or unregistered.
     */
    fun markTenantRecheckRequired(
        tenantId: TenantId,
        reason: ProjectionResyncReason = ProjectionResyncReason.LaneDiscontinuity,
    ): Boolean {
        var shouldWakeDispatch = false
        val runtime = synchronized(stateLock) {
            if (closed || isDraining()) return false
            val entry = tenants[tenantId] ?: return false
            entry.lane.markResourceRecheckRequired(reason)
            shouldWakeDispatch = enqueueOrMarkPendingLocked(entry, TenantResourceWakeReason.WatermarkCheck)
            activeRuntime
        }
        if (shouldWakeDispatch) {
            runtime?.dispatchWake?.trySend(Unit)
        }
        return true
    }

    /**
     * Permanently closes this scheduler, cancelling background hint/watermark/dispatch loops and
     * all in-flight tenant poll jobs, releasing upstream hint subscriptions, and closing all lanes.
     */
    override suspend fun close() {
        val teardown: EntryTeardown
        val runtimeToClose: ActiveRuntime?
        synchronized(stateLock) {
            closed = true
            teardown = closeAllEntriesLocked()
            runtimeToClose = activeRuntime
            activeRuntime = null
        }
        for (job in teardown.jobs) {
            job.cancel()
        }
        runtimeToClose?.closeChannels()
        val selfDispatch = currentCoroutineContext()[SchedulerDispatchContext]
        if (selfDispatch?.scheduler === this) {
            schedulerScope.coroutineContext.job.cancel()
        } else {
            withContext(NonCancellable) {
                schedulerScope.cancelAndJoin()
            }
        }
        withContext(NonCancellable) {
            for (lane in teardown.lanes) {
                lane.close()
            }
        }
    }

    private fun signalImmediateWatermarkCheck(reason: TenantResourceWakeReason) {
        val runtime = synchronized(stateLock) {
            if (closed || isDraining() || tenants.isEmpty()) return
            val rt = activeRuntime ?: return
            rt.pendingWatermarkReason = mergeWakeReason(rt.pendingWatermarkReason, reason)
            for (entry in tenants.values) {
                if (!entry.closed && entry.running) {
                    entry.pendingRerun = true
                    entry.pendingReason = mergeWakeReason(entry.pendingReason, reason)
                }
            }
            rt
        }
        runtime.watermarkWake.trySend(Unit)
    }

    private fun createRuntimeLocked(): ActiveRuntime {
        val runtimeScope = schedulerScope.supervisorChildScope(CoroutineName("tenant-resource-scheduler-runtime"))
        val dispatchWake = Channel<Unit>(Channel.CONFLATED)
        val watermarkWake = Channel<Unit>(Channel.CONFLATED)
        lateinit var runtime: ActiveRuntime
        val dispatchJob = runtimeScope.launch(
            context = CoroutineName("tenant-resource-scheduler-dispatch"),
            start = CoroutineStart.LAZY,
        ) {
            runDispatchLoop(runtime)
        }
        val watermarkJob = runtimeScope.launch(
            context = CoroutineName("tenant-resource-scheduler-watermark"),
            start = CoroutineStart.LAZY,
        ) {
            runWatermarkLoop(runtime)
        }
        val hintJob = runtimeScope.launch(
            context = CoroutineName("tenant-resource-scheduler-hints"),
            start = CoroutineStart.LAZY,
        ) {
            runHintLoop(runtime)
        }
        runtime = ActiveRuntime(
            scope = runtimeScope,
            dispatchWake = dispatchWake,
            watermarkWake = watermarkWake,
            dispatchJob = dispatchJob,
            watermarkJob = watermarkJob,
            hintJob = hintJob,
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

    private suspend fun runHintLoop(runtime: ActiveRuntime) {
        var consecutiveFailures = 0
        while (currentCoroutineContext().isActive) {
            val stillActive = synchronized(stateLock) {
                !closed && !isDraining() && activeRuntime === runtime
            }
            if (!stillActive) return
            try {
                resourceHints().collect { hint ->
                    val active = synchronized(stateLock) {
                        !closed && !isDraining() && activeRuntime === runtime
                    }
                    if (!active) {
                        throw CancellationException("TenantResourceScheduler runtime stopped.")
                    }
                    consecutiveFailures = 0
                    handleResourceHint(hint)
                }
                val shouldReconnect = synchronized(stateLock) {
                    !closed && !isDraining() && activeRuntime === runtime
                }
                if (!shouldReconnect) return
                consecutiveFailures = nextCount(consecutiveFailures)
                signalImmediateWatermarkCheck(TenantResourceWakeReason.NotificationDisconnected)
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                val active = synchronized(stateLock) {
                    !closed && !isDraining() && activeRuntime === runtime
                }
                if (!active) return
                consecutiveFailures = nextCount(consecutiveFailures)
                serverLogger.warn(cancelled.forDiagnosticLog()) {
                    "Tenant resource hint subscription timed out; verifying watermarks and retrying."
                }
                signalImmediateWatermarkCheck(TenantResourceWakeReason.NotificationDisconnected)
            } catch (failure: Exception) {
                val active = synchronized(stateLock) {
                    !closed && !isDraining() && activeRuntime === runtime
                }
                if (!active) return
                consecutiveFailures = nextCount(consecutiveFailures)
                serverLogger.warn(failure.forDiagnosticLog()) {
                    "Tenant resource hint subscription failed; verifying watermarks and backing off."
                }
                signalImmediateWatermarkCheck(TenantResourceWakeReason.NotificationDisconnected)
            }
            delay(computeRetryBackoff(consecutiveFailures))
        }
    }

    private fun handleResourceHint(hint: ResourceProjectionHint) {
        when (hint) {
            is ResourceProjectionHint.Tenants -> notifyCommitHints(hint.tenantIds)
            is ResourceProjectionHint.RecheckAll -> when (hint.reason) {
                ProjectionHintRecheckReason.SubscriptionConfirmed ->
                    signalImmediateWatermarkCheck(TenantResourceWakeReason.SubscriptionConfirmed)
                ProjectionHintRecheckReason.NotificationDisconnected ->
                    signalImmediateWatermarkCheck(TenantResourceWakeReason.NotificationDisconnected)
                ProjectionHintRecheckReason.NotificationReconnected ->
                    signalImmediateWatermarkCheck(TenantResourceWakeReason.NotificationReconnected)
                ProjectionHintRecheckReason.Overflow ->
                    signalImmediateWatermarkCheck(TenantResourceWakeReason.HintOverflow)
            }
        }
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
            val eligibleTenants = synchronized(stateLock) {
                if (closed || isDraining() || activeRuntime !== runtime) return
                collectEligibleTenantsForWatermarkCheckLocked()
            }
            if (eligibleTenants.isEmpty()) {
                consecutiveFailures = 0
                continue
            }
            val dirtyTenants = try {
                watermarkChecker.checkTenants(eligibleTenants)
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                consecutiveFailures = nextCount(consecutiveFailures)
                serverLogger.warn(cancelled.forDiagnosticLog()) {
                    "Lightweight resource watermark check timed out for ${eligibleTenants.size} registered tenant(s); backing off."
                }
                continue
            } catch (failure: Exception) {
                consecutiveFailures = nextCount(consecutiveFailures)
                serverLogger.warn(failure.forDiagnosticLog()) {
                    "Lightweight resource watermark check failed for ${eligibleTenants.size} registered tenant(s); backing off."
                }
                continue
            }
            consecutiveFailures = 0
            if (dirtyTenants.isNotEmpty()) {
                var shouldWakeDispatch = false
                synchronized(stateLock) {
                    if (closed || isDraining() || activeRuntime !== runtime) return
                    for (tenantId in dirtyTenants) {
                        val entry = tenants[tenantId] ?: continue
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
    ): TenantResourceWakeReason? {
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
                return TenantResourceWakeReason.WatermarkCheck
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
                dispatchReadyTenantsLocked(runtime, jobsToStart)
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
                !hasDispatchableReadyTenantLocked()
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
        for (entry in tenants.values) {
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

    private fun dispatchReadyTenantsLocked(
        runtime: ActiveRuntime,
        jobsToStart: MutableList<Job>,
    ) {
        var index = 0
        while (inFlightCount < config.maxConcurrentTenants && index < readyQueue.size) {
            val entry = readyQueue[index]
            if (entry.closed || tenants[entry.tenantId] !== entry) {
                readyQueue.removeAt(index)
                entry.queued = false
                continue
            }
            val retiring = retiringJobs[entry.tenantId]
            if (retiring != null && !retiring.isCompleted) {
                index += 1
                continue
            }
            readyQueue.removeAt(index)
            entry.queued = false
            entry.running = true
            entry.pendingReason = null
            entry.pendingRerun = false
            inFlightCount += 1
            val job = createTenantPollJobLocked(runtime, entry)
            jobsToStart.add(job)
        }
    }

    private fun createTenantPollJobLocked(
        runtime: ActiveRuntime,
        entry: TenantEntry,
    ): Job {
        val slot = DispatchSlot()
        val job = runtime.scope.launch(
            context = CoroutineName("tenant-resource-${entry.tenantId.value}") +
                SchedulerDispatchContext(scheduler = this, tenantEntry = entry, runtime = runtime),
            start = CoroutineStart.LAZY,
        ) {
            runTenantPoll(entry, slot)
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
                if (retiringJobs[entry.tenantId] === job) {
                    retiringJobs.remove(entry.tenantId)
                    wakeRuntime = activeRuntime
                }
            }
            wakeRuntime?.dispatchWake?.trySend(Unit)
        }
        return job
    }

    private suspend fun runTenantPoll(
        entry: TenantEntry,
        slot: DispatchSlot,
    ) {
        val outcome = try {
            classifyPollResult(entry.lane.pollOnce(config.maxEntriesPerPoll))
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            serverLogger.warn(cancelled.forDiagnosticLog()) {
                "Tenant resource consumption timed out for tenant ${entry.tenantId.value}; keeping resource cursor unchanged."
            }
            TenantPollOutcome.Backoff
        } catch (stopping: BackendStopping) {
            val shuttingDown = synchronized(stateLock) {
                closed || isDraining() || entry.closed || tenants[entry.tenantId] !== entry
            }
            if (!shuttingDown) {
                serverLogger.warn(stopping.forDiagnosticLog()) {
                    "Tenant resource consumption stopped unexpectedly for tenant ${entry.tenantId.value}; backing off."
                }
            }
            TenantPollOutcome.Backoff
        } catch (failure: Exception) {
            serverLogger.warn(failure.forDiagnosticLog()) {
                "Tenant resource consumption failed for tenant ${entry.tenantId.value}; keeping resource cursor unchanged."
            }
            TenantPollOutcome.Backoff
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
                if (!closed && !isDraining() && !entry.closed && tenants[entry.tenantId] === entry) {
                    applyPollOutcomeLocked(entry, outcome)
                }
                wakeRuntime = activeRuntime
            }
        }
        wakeRuntime?.dispatchWake?.trySend(Unit)
    }

    private fun classifyPollResult(result: TenantResourceLanePollResult): TenantPollOutcome = when (result) {
        is TenantResourceLanePollResult.NoSubscribers -> TenantPollOutcome.Completed

        is TenantResourceLanePollResult.RebuildPending,
        is TenantResourceLanePollResult.TenantUnavailable,
        -> TenantPollOutcome.Backoff

        is TenantResourceLanePollResult.NoChanges -> when {
            result.deferredRebuildOwners.isNotEmpty() -> TenantPollOutcome.Backoff
            result.hasPendingRecheckObligations -> TenantPollOutcome.MoreWork
            else -> TenantPollOutcome.Completed
        }

        is TenantResourceLanePollResult.AdvancedWithoutEvent -> when {
            result.deferredRebuildOwners.isNotEmpty() -> TenantPollOutcome.Backoff
            result.hasPendingRecheckObligations -> TenantPollOutcome.MoreWork
            else -> TenantPollOutcome.Completed
        }

        is TenantResourceLanePollResult.Delivered -> when {
            result.deferredRebuildOwners.isNotEmpty() || result.unavailableOwners.isNotEmpty() ->
                TenantPollOutcome.Backoff
            result.hasPendingRecheckObligations -> TenantPollOutcome.MoreWork
            else -> TenantPollOutcome.Completed
        }

        is TenantResourceLanePollResult.Rebuilt -> when {
            result.hasPendingRecheckObligations -> TenantPollOutcome.MoreWork
            else -> TenantPollOutcome.Completed
        }
    }

    private fun applyPollOutcomeLocked(
        entry: TenantEntry,
        outcome: TenantPollOutcome,
    ) {
        when (outcome) {
            TenantPollOutcome.Completed -> {
                entry.consecutiveFailures = 0
                entry.consecutiveContinuations = 0
                entry.backoffUntil = null
                if (entry.pendingRerun) {
                    entry.pendingRerun = false
                    if (!entry.queued) {
                        entry.queued = true
                        readyQueue.addLast(entry)
                    }
                }
            }

            TenantPollOutcome.MoreWork -> {
                entry.consecutiveFailures = 0
                entry.backoffUntil = null
                entry.pendingRerun = false
                entry.consecutiveContinuations = nextCount(entry.consecutiveContinuations)
                if (entry.consecutiveContinuations <= config.maxImmediateContinuations) {
                    entry.pendingReason = mergeWakeReason(entry.pendingReason, TenantResourceWakeReason.Continuation)
                    if (!entry.queued) {
                        entry.queued = true
                        readyQueue.addLast(entry)
                    }
                } else {
                    entry.consecutiveContinuations = 0
                    entry.consecutiveFailures = nextCount(entry.consecutiveFailures)
                    entry.pendingReason = mergeWakeReason(entry.pendingReason, TenantResourceWakeReason.RetryBackoff)
                    entry.backoffUntil = timeSource.markNow() + computeRetryBackoff(entry.consecutiveFailures)
                }
            }

            TenantPollOutcome.Backoff -> {
                entry.consecutiveContinuations = 0
                entry.consecutiveFailures = nextCount(entry.consecutiveFailures)
                entry.pendingRerun = false
                entry.pendingReason = mergeWakeReason(entry.pendingReason, TenantResourceWakeReason.RetryBackoff)
                entry.backoffUntil = timeSource.markNow() + computeRetryBackoff(entry.consecutiveFailures)
            }
        }
    }

    private fun hasDispatchableReadyTenantLocked(): Boolean {
        if (inFlightCount >= config.maxConcurrentTenants || readyQueue.isEmpty()) return false
        for (entry in readyQueue) {
            if (entry.closed || tenants[entry.tenantId] !== entry) continue
            val retiring = retiringJobs[entry.tenantId]
            if (retiring == null || retiring.isCompleted) {
                return true
            }
        }
        return false
    }

    private fun collectEligibleTenantsForWatermarkCheckLocked(): Map<TenantId, TenantResourceLocalState> {
        val eligible = LinkedHashMap<TenantId, TenantResourceLocalState>()
        for (entry in tenants.values) {
            if (!entry.closed && !entry.running && !entry.queued && entry.backoffUntil == null) {
                eligible[entry.tenantId] = TenantResourceLocalState(
                    confirmedWatermark = entry.lane.confirmedWatermark,
                    needsRecheck = entry.lane.rebuildRequired || entry.lane.hasPendingRecheckObligations,
                )
            }
        }
        return eligible
    }

    private fun enqueueOrMarkPendingLocked(
        entry: TenantEntry,
        reason: TenantResourceWakeReason,
    ): Boolean {
        if (entry.closed || tenants[entry.tenantId] !== entry) return false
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

    private fun closeAllEntriesLocked(): EntryTeardown {
        val jobs = ArrayList<Job>(tenants.size)
        val lanes = ArrayList<TenantResourceLane>(tenants.size)
        for (entry in tenants.values) {
            entry.closed = true
            entry.queued = false
            entry.pendingRerun = false
            entry.backoffUntil = null
            for (handle in entry.handles) {
                handle.revoked = true
                handle.laneRegistration.revoke()
            }
            entry.handles.clear()
            entry.activeJob?.let { job ->
                if (!job.isCompleted) {
                    retiringJobs[entry.tenantId] = job
                    jobs.add(job)
                }
            }
            lanes.add(entry.lane)
        }
        tenants.clear()
        readyQueue.clear()
        return EntryTeardown(jobs = jobs, lanes = lanes)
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

    private fun nextCount(current: Int): Int =
        if (current < Int.MAX_VALUE) current + 1 else Int.MAX_VALUE

    private fun mergeWakeReason(
        existing: TenantResourceWakeReason?,
        incoming: TenantResourceWakeReason,
    ): TenantResourceWakeReason {
        if (existing == null) return incoming
        return if (incoming.priority() >= existing.priority()) incoming else existing
    }

    private fun TenantResourceWakeReason.priority(): Int = when (this) {
        TenantResourceWakeReason.RetryBackoff -> 0
        TenantResourceWakeReason.Continuation -> 1
        TenantResourceWakeReason.WatermarkCheck -> 2
        TenantResourceWakeReason.CommitHint -> 3
        TenantResourceWakeReason.SubscriptionConfirmed -> 4
        TenantResourceWakeReason.HintOverflow -> 5
        TenantResourceWakeReason.NotificationDisconnected -> 6
        TenantResourceWakeReason.NotificationReconnected -> 7
    }

    private enum class TenantPollOutcome {
        Completed,
        MoreWork,
        Backoff,
    }

    private class DispatchSlot {
        var released: Boolean = false
    }

    private class EntryTeardown(
        val jobs: List<Job>,
        val lanes: List<TenantResourceLane>,
    )

    private class ActiveRuntime(
        val scope: CoroutineScope,
        val dispatchWake: Channel<Unit>,
        val watermarkWake: Channel<Unit>,
        val dispatchJob: Job,
        val watermarkJob: Job,
        val hintJob: Job,
    ) {
        var pendingWatermarkReason: TenantResourceWakeReason? = null

        fun start() {
            dispatchJob.start()
            watermarkJob.start()
            hintJob.start()
        }

        fun closeChannels() {
            dispatchWake.close()
            watermarkWake.close()
        }
    }

    private class TenantEntry(
        val tenantId: TenantId,
        val lane: TenantResourceLane,
    ) {
        val handles: LinkedHashSet<RegistrationHandle> = LinkedHashSet()
        var closed: Boolean = false
        var queued: Boolean = false
        var running: Boolean = false
        var pendingRerun: Boolean = false
        var pendingReason: TenantResourceWakeReason? = null
        var activeJob: Job? = null
        var consecutiveFailures: Int = 0
        var consecutiveContinuations: Int = 0
        var backoffUntil: ComparableTimeMark? = null
    }

    private class SchedulerDispatchContext(
        val scheduler: TenantResourceScheduler,
        val tenantEntry: TenantEntry,
        val runtime: ActiveRuntime,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<SchedulerDispatchContext>
    }

    private class RegistrationHandle(
        private val scheduler: TenantResourceScheduler,
        private val entry: TenantEntry,
        val laneRegistration: TenantResourceRegistration,
    ) : TenantResourceSchedulerRegistration {
        var revoked: Boolean = false
        private var stopJob: Job? = null
        private var stopLane: TenantResourceLane? = null
        private var stopRuntime: ActiveRuntime? = null

        override val tenantId: TenantId
            get() = entry.tenantId

        override val owner: ProjectionOwner
            get() = laneRegistration.owner

        override val caller: UserContext
            get() = laneRegistration.caller

        override val isActive: Boolean
            get() = synchronized(scheduler.stateLock) {
                !scheduler.closed &&
                    !revoked &&
                    !entry.closed &&
                    scheduler.tenants[entry.tenantId] === entry &&
                    laneRegistration.isActive
            }

        override val hasPendingRecheckObligation: Boolean
            get() = synchronized(scheduler.stateLock) {
                !scheduler.closed &&
                    !revoked &&
                    !entry.closed &&
                    scheduler.tenants[entry.tenantId] === entry &&
                    laneRegistration.hasPendingRecheckObligation
            }

        override fun revoke(): Boolean {
            val capturedJob: Job?
            val capturedRuntime: ActiveRuntime?
            synchronized(scheduler.stateLock) {
                if (revoked) return false
                revoked = true
                laneRegistration.revoke()
                entry.handles.remove(this)
                if (entry.handles.isNotEmpty() || entry.closed) {
                    capturedJob = null
                    capturedRuntime = null
                } else {
                    entry.closed = true
                    if (entry.queued) {
                        entry.queued = false
                        scheduler.readyQueue.remove(entry)
                    }
                    entry.pendingRerun = false
                    entry.backoffUntil = null
                    if (scheduler.tenants[entry.tenantId] === entry) {
                        scheduler.tenants.remove(entry.tenantId)
                    }
                    capturedJob = entry.activeJob?.takeIf { !it.isCompleted }
                    if (capturedJob != null) {
                        scheduler.retiringJobs[entry.tenantId] = capturedJob
                    }
                    capturedRuntime = if (scheduler.tenants.isEmpty()) {
                        scheduler.activeRuntime.also { scheduler.activeRuntime = null }
                    } else {
                        null
                    }
                    stopJob = capturedJob
                    stopLane = entry.lane
                    stopRuntime = capturedRuntime
                }
            }
            capturedJob?.cancel()
            if (capturedRuntime != null) {
                capturedRuntime.closeChannels()
                capturedRuntime.scope.coroutineContext.job.cancel()
            }
            return true
        }

        override suspend fun close() {
            revoke()
            val (jobToJoin, laneToClose, runtimeToJoin) = synchronized(scheduler.stateLock) {
                Triple(stopJob, stopLane, stopRuntime)
            }
            val currentDispatch = currentCoroutineContext()[SchedulerDispatchContext]
            try {
                withContext(NonCancellable) {
                    laneRegistration.close()
                    if (currentDispatch?.tenantEntry !== entry) {
                        jobToJoin?.join()
                    }
                    laneToClose?.close()
                    if (currentDispatch?.runtime !== runtimeToJoin) {
                        runtimeToJoin?.scope?.cancelAndJoin()
                    }
                }
            } finally {
                synchronized(scheduler.stateLock) {
                    if (stopJob === jobToJoin) stopJob = null
                    if (stopLane === laneToClose) stopLane = null
                    if (stopRuntime === runtimeToJoin) stopRuntime = null
                }
            }
        }
    }
}
