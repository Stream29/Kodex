package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.postgres.DefaultPersonalWatermarkBatchSize
import io.github.stream29.kodex.agentsession.postgres.PersonalDurableAggregateReader
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Default bounded live-signal buffer capacity held while establishing an owner's initial baseline (§3.3). */
internal const val DefaultProjectionOwnerMaxBufferedLiveSignals: Int = DefaultLiveReaderMaxBufferedHints

/** Validated runtime limits for [ProjectionOwnerBindingRegistry]. */
internal data class ProjectionOwnerBindingConfig(
    val maxBufferedLiveSignals: Int = DefaultProjectionOwnerMaxBufferedLiveSignals,
) {
    init {
        require(maxBufferedLiveSignals > 0) {
            "maxBufferedLiveSignals must be positive, got $maxBufferedLiveSignals."
        }
    }
}

/** Fail-closed blocking reason preventing normal personal delta or pure-live publication (§2.6, §3.3, §3.5). */
internal sealed interface ProjectionOwnerBlockReason {
    /** Owner user or tenant is missing, deleting, or caller role drifted. */
    data class PrincipalUnavailable(
        val owner: ProjectionOwner,
    ) : ProjectionOwnerBlockReason

    /** An explicit personal Resync was required (e.g. version conflict) but U12 has not yet confirmed it. */
    data class PendingResync(
        val signal: JointResyncSignal,
    ) : ProjectionOwnerBlockReason

    /** U12 confirmed explicit Resync; binding remains blocked until a full baseline rebuild succeeds. */
    data class ResyncRequired(
        val reason: ProjectionResyncReason,
    ) : ProjectionOwnerBlockReason

    /** Initial coverage or cut buffer could not prove continuity; binding remains blocked until rebuilt. */
    data class RebuildRequired(
        val reason: InitialLiveCoverageRebuildReason,
    ) : ProjectionOwnerBlockReason

    /** Live observation is gate-closed, awaiting discovery, circuit-broken, or rotated to another generation. */
    data class ObservationUnavailable(
        val status: CloudLiveObservationStatus,
    ) : ProjectionOwnerBlockReason

    /** Owner's live fast-path remains paused until an RR barrier or replacement baseline clears it. */
    data class LivePaused(
        val reason: LiveObservationPauseReason,
    ) : ProjectionOwnerBlockReason

    /** Owner has no confirmed baseline watermark/generation yet. */
    data object BaselineRequired : ProjectionOwnerBlockReason
}

/** Derived lifecycle state of one active [ProjectionOwnerBinding] without duplicating cursor watermarks. */
internal sealed interface ProjectionOwnerBindingState {
    data object BufferingInitial : ProjectionOwnerBindingState

    data class Active(
        val watermark: AgentWatermark,
        val generation: LiveObservationGeneration,
    ) : ProjectionOwnerBindingState

    data class Blocked(
        val reason: ProjectionOwnerBlockReason,
    ) : ProjectionOwnerBindingState

    data object Closed : ProjectionOwnerBindingState
}

/** Result of attaching an owner subscription, buffering live signals, and running the initial cut. */
internal sealed interface ProjectionOwnerBindResult<out A> {
    /**
     * Initial baseline was incorporated by U12 and the identity-scoped [binding] is active (or
     * blocked if a post-cut buffered signal required resync/pause after baseline incorporation).
     */
    data class Bound<out A>(
        val binding: ProjectionOwnerBinding<A>,
        val initialOutcome: JointInitialBaselineOutcome.Established<A>,
    ) : ProjectionOwnerBindResult<A>

    /**
     * Initial baseline was not incorporated (`ObservationUnavailable`, `RebuildRequired`, `Resynced`,
     * `PrincipalUnavailable`, or `IncorporationFailed`); temporary live and scheduler registrations
     * were rolled back cleanly without leaking resources.
     */
    data class NotEstablished<out A>(
        val outcome: JointInitialBaselineOutcome<A>,
    ) : ProjectionOwnerBindResult<A> {
        init {
            require(outcome !is JointInitialBaselineOutcome.Established) {
                "NotEstablished requires a non-Established JointInitialBaselineOutcome."
            }
        }
    }
}

/**
 * Fail-closed exception thrown from [LiveOwnerSignalSink.onSignal] whenever a live signal (especially
 * [LiveOwnerSignal.PureLiveUpdate]) was not incorporated into U12, preventing [LiveChangeReader] from
 * prematurely advancing `confirmedActive` and prompting requeue/retention.
 */
internal class ProjectionLiveDeliveryRejectedException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** Fail-closed cause reported to [ProjectionOwnerScheduler] while an owner binding retains a block. */
internal class ProjectionOwnerBlockedException(
    val owner: ProjectionOwner,
    val reason: ProjectionOwnerBlockReason,
) : IllegalStateException("Personal projection binding for owner=$owner is blocked: $reason")

/** Identity-scoped active personal projection binding for one [ProjectionOwner] (U11). */
internal interface ProjectionOwnerBinding<out A> : CoroutineCloseable {
    val owner: ProjectionOwner
    val isActive: Boolean

    /** Current derived binding state computed strictly from lifecycle phase, cursor, and live gate. */
    fun state(): ProjectionOwnerBindingState

    /** Read-only snapshot of this binding's unique [JointOwnerCursor]. */
    fun snapshot(): JointOwnerSnapshot

    /**
     * Re-runs the subscribe-buffered initial cut and U12 baseline incorporation on this binding
     * (e.g. after Resync, rebuild, or circuit-breaker recovery). Preserves blocking state if the
     * rebuild does not establish a baseline.
     */
    suspend fun rebuildBaseline(): JointInitialBaselineOutcome<A>

    /**
     * Immediately unbinds this handle by object identity (`===`), closing the [LiveChangeReader]
     * subscription and revoking the [ProjectionOwnerScheduler] registration. Idempotent.
     */
    fun revoke(): Boolean

    /**
     * Unbinds this handle by object identity (`===`) and awaits completion of any cancelled
     * in-flight scheduler job. Idempotent.
     */
    override suspend fun close()
}

/**
 * Per-API personal owner subscription lifecycle registry connecting [JointProjectionReader],
 * [LiveChangeReader], [ProjectionOwnerScheduler], and [PostgresOwnerWatermarkChecker] (§2.6, §3.3,
 * §3.5, §4.2 U11).
 *
 * Invariants:
 * - Enforces at most one active binding and one unique [JointOwnerCursor] per [ProjectionOwner].
 * - Subscribes to [LiveChangeReader] in bounded buffering mode before running the initial cut.
 * - Serializes normal personal consumption, live signals, and baseline rebuilds per owner.
 * - Advances confirmed watermarks and live `ActiveSet` strictly through [JointProjectionReader]
 *   after U12 confirms incorporation via [JointProjectionIncorporationSink] with mandatory U13
 *   [PersonalDurableAggregateReader]; never fabricates aggregates, results, or second watermark copies.
 * - Throws [ProjectionLiveDeliveryRejectedException] whenever [LiveOwnerSignal.PureLiveUpdate] is
 *   not incorporated so [LiveChangeReader] never prematurely advances `confirmedActive`.
 * - Retains blocking on Resync, Rebuild, PrincipalUnavailable, and CircuitBreaker/Gate pauses.
 * - Unbinds strictly by object identity (`===`) without disturbing any newer binding for the same owner.
 */
internal class ProjectionOwnerBindingRegistry(
    private val jointReader: JointProjectionReader,
    private val liveReader: LiveChangeReader,
    private val config: ProjectionOwnerBindingConfig = ProjectionOwnerBindingConfig(),
) : CoroutineCloseable {
    private val registryLock = Any()
    private val activeBindings = LinkedHashMap<ProjectionOwner, OwnerBindingEntry<*>>()
    private val retiringBindings = LinkedHashMap<ProjectionOwner, LinkedHashSet<OwnerBindingEntry<*>>>()
    private var closed: Boolean = false

    val isClosed: Boolean
        get() = synchronized(registryLock) { closed }

    /**
     * Read-only local watermark lookup for [PostgresOwnerWatermarkChecker], bound strictly to each
     * active registration's unique [JointOwnerCursor] without keeping a second watermark copy.
     */
    val localWatermarkLookup: OwnerLocalWatermarkLookup = OwnerLocalWatermarkLookup { owner ->
        val entry = synchronized(registryLock) { activeBindings[owner] } ?: return@OwnerLocalWatermarkLookup null
        entry.confirmedWatermarkOrNull()
    }

    /**
     * Serialized personal consumer callback for [ProjectionOwnerScheduler], bound strictly by active
     * registration identity (`===`).
     */
    val consumer: ProjectionOwnerConsumer = ProjectionOwnerConsumer { owner, _ ->
        consumeOwner(owner)
    }

    /** Creates a [PostgresOwnerWatermarkChecker] wired to this registry's read-only [localWatermarkLookup]. */
    fun createWatermarkChecker(
        database: PostgresDatabase,
        batchSize: Int = DefaultPersonalWatermarkBatchSize,
        dispatcher: CoroutineDispatcher = database.ioDispatcher,
    ): PostgresOwnerWatermarkChecker = PostgresOwnerWatermarkChecker(
        database = database,
        localWatermarkLookup = localWatermarkLookup,
        batchSize = batchSize,
        dispatcher = dispatcher,
    )

    /** Snapshot of currently bound [ProjectionOwner]s on this API process. */
    fun activeOwners(): Set<ProjectionOwner> = synchronized(registryLock) {
        if (activeBindings.isEmpty()) emptySet() else LinkedHashSet(activeBindings.keys)
    }

    /**
     * Attaches one unique personal subscription for [caller], buffers live signals from
     * [LiveChangeReader] before running the initial cut, registers with [scheduler], and returns
     * [ProjectionOwnerBindResult.Bound] strictly after U12 confirms initial baseline incorporation.
     *
     * Rolls back temporary live and scheduler registrations cleanly on non-established outcomes or
     * exceptions without leaking subscriptions.
     */
    suspend fun <A> bindOwner(
        caller: UserContext,
        scheduler: ProjectionOwnerScheduler,
        aggregateReader: PersonalDurableAggregateReader<A>,
        sink: JointProjectionIncorporationSink<A>,
    ): ProjectionOwnerBindResult<A> {
        currentCoroutineContext().ensureActive()
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        val entry = OwnerBindingEntry(
            owner = owner,
            caller = caller,
            aggregateReader = aggregateReader,
            cursor = JointOwnerCursor(owner),
        )
        entry.sink = IdentityFencedSink(registry = this, entry = entry, delegate = sink)
        registerActiveEntryAfterRetiringDrain(owner = owner, scheduler = scheduler, entry = entry)

        val initialOutcome = try {
            withSerializedExecution(
                entry = entry,
                onAlreadyClosed = { throw BackendStopping() },
            ) {
                if (!isCurrentEntry(entry)) {
                    throw BackendStopping()
                }
                // Step 1: Subscribe to LiveChangeReader in BufferingInitial mode BEFORE initial cut.
                val liveSub = liveReader.subscribeOwner(
                    owner = owner,
                    sink = LiveOwnerSignalSink { signalOwner, signal ->
                        onLiveSignal(entry, signalOwner, signal)
                    },
                )
                val attachedLive = synchronized(entry.stateLock) {
                    if (entry.closed) {
                        false
                    } else {
                        entry.liveSubscription = liveSub
                        true
                    }
                }
                if (!attachedLive) {
                    liveSub.close()
                    throw BackendStopping()
                }

                // Step 2: Register with ProjectionOwnerScheduler while serialMutex is held so
                // post-cut commit hints wait strictly behind initial baseline completion.
                val schedReg = scheduler.register(owner = owner, scheduleImmediately = false)
                val attachedSched = synchronized(entry.stateLock) {
                    if (entry.closed) {
                        false
                    } else {
                        entry.schedulerRegistration = schedReg
                        entry.pendingCloseRegistration = schedReg
                        true
                    }
                }
                if (!attachedSched) {
                    withContext(NonCancellable) {
                        schedReg.close()
                    }
                    throw BackendStopping()
                }

                // Step 3: Run initial cut (H_0 -> H_1 + U13 aggregates + U12 incorporation) and drain buffer.
                establishOrRebuildBaselineLocked(entry)
            }
        } catch (failure: Throwable) {
            closeEntrySuppressingOnFailure(entry, failure)
            throw failure
        }

        return when (initialOutcome) {
            is JointInitialBaselineOutcome.Established -> {
                if (!isCurrentEntry(entry)) {
                    val stopping = BackendStopping()
                    closeEntrySuppressingOnFailure(entry, stopping)
                    throw stopping
                }
                ProjectionOwnerBindResult.Bound(
                    binding = BindingHandle(this, entry),
                    initialOutcome = initialOutcome,
                )
            }
            else -> {
                withContext(NonCancellable) {
                    closeEntry(entry)
                }
                ProjectionOwnerBindResult.NotEstablished(initialOutcome)
            }
        }
    }

    override suspend fun close() {
        val entriesToClose = synchronized(registryLock) {
            closed = true
            val combined = LinkedHashSet<OwnerBindingEntry<*>>(activeBindings.size)
            combined.addAll(activeBindings.values)
            for (retiring in retiringBindings.values) {
                combined.addAll(retiring)
            }
            combined.toList()
        }
        var primaryFailure: Throwable? = null
        withContext(NonCancellable) {
            for (entry in entriesToClose) {
                try {
                    closeEntry(entry)
                } catch (failure: Throwable) {
                    val existing = primaryFailure
                    if (existing == null) primaryFailure = failure
                    else if (existing !== failure) existing.addSuppressed(failure)
                }
            }
        }
        primaryFailure?.let { throw it }
    }

    private suspend fun <A> rebuildBinding(entry: OwnerBindingEntry<A>): JointInitialBaselineOutcome<A> {
        currentCoroutineContext().ensureActive()
        if (isClosed) {
            throw BackendStopping()
        }
        check(isCurrentEntry(entry)) {
            "ProjectionOwnerBinding for owner=${entry.owner} is closed or no longer active."
        }
        return withSerializedExecution(
            entry = entry,
            onAlreadyClosed = {
                if (isClosed) throw BackendStopping()
                throw IllegalStateException("ProjectionOwnerBinding for owner=${entry.owner} is closed or no longer active.")
            },
        ) {
            if (isClosed) {
                throw BackendStopping()
            }
            check(isCurrentEntry(entry)) {
                "ProjectionOwnerBinding for owner=${entry.owner} is closed or no longer active."
            }
            synchronized(entry.stateLock) {
                check(!entry.closed) {
                    "ProjectionOwnerBinding for owner=${entry.owner} is closed."
                }
                entry.lifecyclePhase = OwnerBindingLifecyclePhase.BufferingInitial
                entry.bufferedSignals.clear()
                entry.overflowPause = null
                entry.initialBufferOverflowed = false
            }
            try {
                establishOrRebuildBaselineLocked(entry)
            } catch (failure: Throwable) {
                synchronized(entry.stateLock) {
                    if (!entry.closed) {
                        entry.lifecyclePhase = OwnerBindingLifecyclePhase.Active
                        entry.bufferedSignals.clear()
                        entry.overflowPause = null
                        entry.initialBufferOverflowed = false
                    }
                }
                throw failure
            }
        }
    }

    private suspend fun <A> establishOrRebuildBaselineLocked(
        entry: OwnerBindingEntry<A>,
    ): JointInitialBaselineOutcome<A> {
        val coverage = liveReader.captureOwnerInitialCoverage(
            caller = entry.caller,
            aggregateReader = entry.aggregateReader,
        )
        if (!isCurrentEntry(entry)) {
            throw BackendStopping()
        }
        when (coverage) {
            is OwnerInitialLiveCoverageResult.ObservationUnavailable -> {
                recordStatusPauseIfNonActiveLocked(entry, coverage.status)
                markInitialFailedLocked(entry, rebuild = null, unavailable = false)
                return JointInitialBaselineOutcome.ObservationUnavailable(coverage.status)
            }
            is OwnerInitialLiveCoverageResult.PrincipalUnavailable -> {
                markInitialFailedLocked(entry, rebuild = null, unavailable = true)
                return JointInitialBaselineOutcome.PrincipalUnavailable(coverage.owner)
            }
            is OwnerInitialLiveCoverageResult.RebuildRequired -> {
                markInitialFailedLocked(entry, rebuild = coverage.reason, unavailable = false)
                return JointInitialBaselineOutcome.RebuildRequired(coverage.reason)
            }
            is OwnerInitialLiveCoverageResult.ResyncRequired -> {
                val signal = JointResyncSignal(
                    scope = coverage.scope,
                    reason = coverage.reason,
                    currentWatermark = entry.cursor.snapshot().watermark,
                    currentBounds = coverage.currentBounds,
                    trimmedGapLanes = coverage.trimmedGapLanes,
                    aheadOfTailLanes = coverage.aheadOfTailLanes,
                )
                return incorporateInitialResyncLocked(entry, signal)
            }
            is OwnerInitialLiveCoverageResult.Ready -> {
                val preCheck = synchronized(entry.stateLock) {
                    val conflict = entry.findBufferedVersionConflictLocked()
                    when {
                        entry.closed -> PreIncorporateCheck.Closed
                        entry.initialBufferOverflowed -> PreIncorporateCheck.BufferOverflowed
                        conflict != null -> PreIncorporateCheck.VersionConflict(conflict)
                        else -> PreIncorporateCheck.Ready
                    }
                }
                when (preCheck) {
                    PreIncorporateCheck.Closed -> throw BackendStopping()
                    PreIncorporateCheck.BufferOverflowed -> {
                        val reason = InitialLiveCoverageRebuildReason.CutBufferOverflowed
                        markInitialFailedLocked(entry, rebuild = reason, unavailable = false)
                        return JointInitialBaselineOutcome.RebuildRequired(reason)
                    }
                    is PreIncorporateCheck.VersionConflict -> {
                        val signal = JointResyncSignal(
                            scope = ProjectionScope.Personal(entry.owner),
                            reason = ProjectionResyncReason.JournalCorruption,
                            currentWatermark = entry.cursor.snapshot().watermark,
                            currentBounds = coverage.consumedProjection.bounds,
                            conflictingAgentId = preCheck.conflict.agentId,
                        )
                        return incorporateInitialResyncLocked(entry, signal)
                    }
                    PreIncorporateCheck.Ready -> Unit
                }

                val incorporated = jointReader.incorporateInitialCoverage(
                    cursor = entry.cursor,
                    coverage = coverage,
                    sink = entry.sink,
                )
                return when (incorporated) {
                    is JointInitialBaselineOutcome.Established -> {
                        val postDrain = synchronized(entry.stateLock) {
                            if (entry.closed) {
                                PostIncorporateDrain.Closed
                            } else if (entry.initialBufferOverflowed) {
                                val pause = entry.overflowPause
                                entry.bufferedSignals.clear()
                                entry.overflowPause = null
                                entry.initialBufferOverflowed = false
                                entry.principalUnavailable = false
                                entry.pendingResync = null
                                entry.rebuildRequired = null
                                entry.lifecyclePhase = OwnerBindingLifecyclePhase.Active
                                PostIncorporateDrain.BufferOverflowed(pause)
                            } else {
                                val drained = entry.bufferedSignals.toList()
                                val pause = entry.overflowPause
                                entry.bufferedSignals.clear()
                                entry.overflowPause = null
                                entry.principalUnavailable = false
                                entry.pendingResync = null
                                entry.rebuildRequired = null
                                entry.lifecyclePhase = OwnerBindingLifecyclePhase.Active
                                PostIncorporateDrain.Signals(drained, pause)
                            }
                        }
                        when (postDrain) {
                            PostIncorporateDrain.Closed -> Unit
                            is PostIncorporateDrain.BufferOverflowed -> {
                                // Baseline was already incorporated by U12, but post-cut buffer overflowed:
                                // fail closed with explicit Resync rather than claiming continuous live coverage.
                                val conflict = postDrain.overflowPause as? LiveObservationPauseReason.VersionConflictRebuildRequired
                                val signal = JointResyncSignal(
                                    scope = ProjectionScope.Personal(entry.owner),
                                    reason = if (conflict != null) {
                                        ProjectionResyncReason.JournalCorruption
                                    } else {
                                        ProjectionResyncReason.DeltaBudgetExceeded
                                    },
                                    currentWatermark = incorporated.baseline.watermark,
                                    currentBounds = incorporated.baseline.bounds,
                                    conflictingAgentId = conflict?.agentId,
                                )
                                recordResyncAttemptLocked(entry, signal)
                            }
                            is PostIncorporateDrain.Signals -> {
                                drainBufferedPostCutSignalsLocked(
                                    entry = entry,
                                    establishedGeneration = incorporated.baseline.generation,
                                    buffered = postDrain.signals,
                                    extraPause = postDrain.overflowPause,
                                )
                            }
                        }
                        incorporated
                    }
                    is JointInitialBaselineOutcome.ObservationUnavailable -> {
                        recordStatusPauseIfNonActiveLocked(entry, incorporated.status)
                        markInitialFailedLocked(entry, rebuild = null, unavailable = false)
                        incorporated
                    }
                    is JointInitialBaselineOutcome.PrincipalUnavailable -> {
                        markInitialFailedLocked(entry, rebuild = null, unavailable = true)
                        incorporated
                    }
                    is JointInitialBaselineOutcome.RebuildRequired -> {
                        markInitialFailedLocked(entry, rebuild = incorporated.reason, unavailable = false)
                        incorporated
                    }
                    is JointInitialBaselineOutcome.Resynced -> {
                        synchronized(entry.stateLock) {
                            entry.pendingResync = null
                            entry.rebuildRequired = null
                        }
                        markInitialFailedLocked(entry, rebuild = null, unavailable = false)
                        incorporated
                    }
                    is JointInitialBaselineOutcome.IncorporationFailed -> {
                        markInitialFailedLocked(entry, rebuild = null, unavailable = false)
                        incorporated
                    }
                }
            }
        }
    }

    private suspend fun <A> drainBufferedPostCutSignalsLocked(
        entry: OwnerBindingEntry<A>,
        establishedGeneration: LiveObservationGeneration,
        buffered: List<LiveOwnerSignal>,
        extraPause: LiveObservationPauseReason?,
    ) {
        var stopNormalDrain = false
        for (signal in buffered) {
            if (!isCurrentEntry(entry)) return
            when (signal) {
                is LiveOwnerSignal.ObservationPaused -> {
                    applyObservationPausedLocked(entry, signal.reason)
                    if (signal.reason is LiveObservationPauseReason.VersionConflictRebuildRequired) {
                        stopNormalDrain = true
                    }
                }
                is LiveOwnerSignal.RrBarrierRequired -> {
                    if (!stopNormalDrain && signal.generation.sequence >= establishedGeneration.sequence) {
                        val ok = tryApplyLiveSignalLocked(entry, signal)
                        if (!ok) {
                            stopNormalDrain = true
                            if (!hasHardBlock(entry)) {
                                liveReader.requestRediscovery()
                            }
                        }
                    }
                }
                is LiveOwnerSignal.GenerationReplaced -> {
                    if (!stopNormalDrain) {
                        val ok = tryApplyLiveSignalLocked(entry, signal)
                        if (!ok) {
                            stopNormalDrain = true
                        }
                    }
                }
                is LiveOwnerSignal.PureLiveUpdate -> Unit
            }
        }
        if (extraPause != null && isCurrentEntry(entry)) {
            applyObservationPausedLocked(entry, extraPause)
        }
    }

    private suspend fun <A> onLiveSignal(
        entry: OwnerBindingEntry<A>,
        signalOwner: ProjectionOwner,
        signal: LiveOwnerSignal,
    ) {
        require(signalOwner == entry.owner) {
            "LiveOwnerSignal owner ($signalOwner) must match binding owner (${entry.owner})."
        }
        currentCoroutineContext().ensureActive()

        val fastPath = synchronized(entry.stateLock) {
            when {
                entry.closed -> SignalPreLockAction.Closed
                entry.lifecyclePhase == OwnerBindingLifecyclePhase.BufferingInitial ->
                    bufferSignalDuringInitialCutLocked(entry, signal)
                else -> SignalPreLockAction.ProcessSerialized
            }
        }
        when (fastPath) {
            SignalPreLockAction.Closed -> {
                if (signal !is LiveOwnerSignal.ObservationPaused) {
                    throw ProjectionLiveDeliveryRejectedException(
                        "Owner ${entry.owner} binding is closed; rejecting ${signal::class.simpleName}.",
                    )
                }
                return
            }
            SignalPreLockAction.Buffered -> return
            is SignalPreLockAction.Rejected -> throw ProjectionLiveDeliveryRejectedException(fastPath.message)
            SignalPreLockAction.ProcessSerialized -> Unit
        }

        withSerializedExecution(
            entry = entry,
            onAlreadyClosed = {
                if (signal !is LiveOwnerSignal.ObservationPaused) {
                    throw ProjectionLiveDeliveryRejectedException(
                        "Owner ${entry.owner} binding is closed; rejecting ${signal::class.simpleName}.",
                    )
                }
            },
        ) {
            if (!isCurrentEntry(entry)) {
                if (signal !is LiveOwnerSignal.ObservationPaused) {
                    throw ProjectionLiveDeliveryRejectedException(
                        "Owner ${entry.owner} binding is closed or superseded; rejecting ${signal::class.simpleName}.",
                    )
                }
                return@withSerializedExecution
            }
            val recheck = synchronized(entry.stateLock) {
                when {
                    entry.closed -> SignalPreLockAction.Closed
                    entry.lifecyclePhase == OwnerBindingLifecyclePhase.BufferingInitial ->
                        bufferSignalDuringInitialCutLocked(entry, signal)
                    else -> SignalPreLockAction.ProcessSerialized
                }
            }
            when (recheck) {
                SignalPreLockAction.Closed -> {
                    if (signal !is LiveOwnerSignal.ObservationPaused) {
                        throw ProjectionLiveDeliveryRejectedException(
                            "Owner ${entry.owner} binding is closed; rejecting ${signal::class.simpleName}.",
                        )
                    }
                    return@withSerializedExecution
                }
                SignalPreLockAction.Buffered -> return@withSerializedExecution
                is SignalPreLockAction.Rejected -> throw ProjectionLiveDeliveryRejectedException(recheck.message)
                SignalPreLockAction.ProcessSerialized -> Unit
            }

            when (signal) {
                is LiveOwnerSignal.ObservationPaused -> {
                    val outcome = applyObservationPausedLocked(entry, signal.reason)
                    if (outcome is JointObservationPauseOutcome.IncorporationFailed) {
                        throw ProjectionLiveDeliveryRejectedException(
                            outcome.detail ?: "Failed to incorporate ObservationPaused resync for owner=${entry.owner}.",
                            outcome.cause,
                        )
                    }
                }
                is LiveOwnerSignal.PureLiveUpdate,
                is LiveOwnerSignal.RrBarrierRequired,
                is LiveOwnerSignal.GenerationReplaced,
                -> {
                    val result = dispatchLiveMutationLocked(entry, signal)
                    if (result is LiveMutationDispatchResult.Rejected) {
                        throw ProjectionLiveDeliveryRejectedException(result.message, result.cause)
                    }
                }
            }
        }
    }

    private fun bufferSignalDuringInitialCutLocked(
        entry: OwnerBindingEntry<*>,
        signal: LiveOwnerSignal,
    ): SignalPreLockAction = when (signal) {
        is LiveOwnerSignal.PureLiveUpdate -> SignalPreLockAction.Rejected(
            "Owner ${entry.owner} is establishing initial baseline; rejecting unconfirmed PureLiveUpdate.",
        )
        is LiveOwnerSignal.GenerationReplaced -> SignalPreLockAction.Rejected(
            "Owner ${entry.owner} is establishing initial baseline; deferring GenerationReplaced(${signal.generation.sequence}).",
        )
        is LiveOwnerSignal.ObservationPaused -> {
            if (!entry.initialBufferOverflowed && entry.bufferedSignals.size < config.maxBufferedLiveSignals) {
                entry.bufferedSignals.addLast(signal)
            } else {
                entry.recordOverflowPauseLocked(signal.reason)
            }
            SignalPreLockAction.Buffered
        }
        is LiveOwnerSignal.RrBarrierRequired -> {
            if (entry.initialBufferOverflowed || entry.bufferedSignals.size >= config.maxBufferedLiveSignals) {
                entry.initialBufferOverflowed = true
                entry.bufferedSignals.clear()
                SignalPreLockAction.Rejected(
                    "Initial live signal buffer overflowed for owner=${entry.owner}; rebuilding baseline.",
                )
            } else {
                entry.bufferedSignals.addLast(signal)
                SignalPreLockAction.Buffered
            }
        }
    }

    private suspend fun <A> tryApplyLiveSignalLocked(
        entry: OwnerBindingEntry<A>,
        signal: LiveOwnerSignal,
    ): Boolean = dispatchLiveMutationLocked(entry, signal) is LiveMutationDispatchResult.Accepted

    private suspend fun <A> dispatchLiveMutationLocked(
        entry: OwnerBindingEntry<A>,
        signal: LiveOwnerSignal,
    ): LiveMutationDispatchResult {
        val hardBlock = currentHardBlockReason(entry)
        if (hardBlock != null) {
            return LiveMutationDispatchResult.Rejected(
                "Owner ${entry.owner} is blocked ($hardBlock); rejecting ${signal::class.simpleName}.",
            )
        }

        val snap = entry.cursor.snapshot()
        val confirmedGeneration = snap.generation
            ?: return LiveMutationDispatchResult.Rejected(
                "Owner ${entry.owner} has no confirmed generation; rejecting ${signal::class.simpleName}.",
            )

        // Already-covered replacement baseline for the current or older generation is a safe no-op;
        // throwing here would cause LiveChangeReader to retain pendingReplacementBaseline indefinitely.
        if (signal is LiveOwnerSignal.GenerationReplaced &&
            signal.generation.sequence <= confirmedGeneration.sequence
        ) {
            return LiveMutationDispatchResult.Accepted
        }

        val liveStatus = liveReader.observationStatus.value
        if (liveStatus !is CloudLiveObservationStatus.Active) {
            recordStatusPauseIfNonActiveLocked(entry, liveStatus)
            return LiveMutationDispatchResult.Rejected(
                "Live observation for owner=${entry.owner} is unavailable ($liveStatus); rejecting ${signal::class.simpleName}.",
            )
        }

        return when (
            val outcome = jointReader.handleLiveSignal(
                caller = entry.caller,
                cursor = entry.cursor,
                signal = signal,
                aggregateReader = entry.aggregateReader,
                sink = entry.sink,
            )
        ) {
            is JointSignalOutcome.PureLive -> when (val pure = outcome.outcome) {
                is JointPureLiveOutcome.Published,
                is JointPureLiveOutcome.NoChanges,
                -> LiveMutationDispatchResult.Accepted
                is JointPureLiveOutcome.Resynced -> LiveMutationDispatchResult.Rejected(
                    "PureLiveUpdate for owner=${entry.owner} triggered Resync(${pure.signal.reason}); not incorporated.",
                )
                is JointPureLiveOutcome.IncorporationFailed -> LiveMutationDispatchResult.Rejected(
                    pure.detail ?: "PureLiveUpdate incorporation failed for owner=${entry.owner}.",
                    pure.cause,
                )
                is JointPureLiveOutcome.BaselineRequired -> LiveMutationDispatchResult.Rejected(
                    "PureLiveUpdate for owner=${entry.owner} requires baseline (resync=${pure.pendingResyncReason}).",
                )
                is JointPureLiveOutcome.ObservationUnavailable -> {
                    recordStatusPauseIfNonActiveLocked(entry, pure.status)
                    LiveMutationDispatchResult.Rejected(
                        "PureLiveUpdate for owner=${entry.owner} blocked by observation status ${pure.status}.",
                    )
                }
                is JointPureLiveOutcome.RrBarrierRequired -> LiveMutationDispatchResult.Rejected(
                    "PureLiveUpdate for owner=${entry.owner} requires RR barrier; not incorporated.",
                )
            }
            is JointSignalOutcome.Delta -> when (val delta = outcome.outcome) {
                is JointDeltaStepOutcome.Published,
                is JointDeltaStepOutcome.NoChanges,
                -> LiveMutationDispatchResult.Accepted
                is JointDeltaStepOutcome.Resynced -> LiveMutationDispatchResult.Rejected(
                    "${signal::class.simpleName} for owner=${entry.owner} triggered Resync(${delta.signal.reason}).",
                )
                is JointDeltaStepOutcome.PrincipalUnavailable -> {
                    synchronized(entry.stateLock) {
                        entry.principalUnavailable = true
                    }
                    LiveMutationDispatchResult.Rejected(
                        "${signal::class.simpleName} rejected: principal unavailable for owner=${delta.owner}.",
                    )
                }
                is JointDeltaStepOutcome.ObservationUnavailable -> {
                    recordStatusPauseIfNonActiveLocked(entry, delta.status)
                    LiveMutationDispatchResult.Rejected(
                        "${signal::class.simpleName} for owner=${entry.owner} blocked by observation status ${delta.status}.",
                    )
                }
                is JointDeltaStepOutcome.BaselineRequired -> LiveMutationDispatchResult.Rejected(
                    "${signal::class.simpleName} for owner=${entry.owner} requires baseline (resync=${delta.pendingResyncReason}).",
                )
                is JointDeltaStepOutcome.IncorporationFailed -> LiveMutationDispatchResult.Rejected(
                    delta.detail ?: "${signal::class.simpleName} incorporation failed for owner=${entry.owner}.",
                    delta.cause,
                )
            }
            is JointSignalOutcome.ObservationPaused -> LiveMutationDispatchResult.Rejected(
                "Unexpected ObservationPaused outcome for ${signal::class.simpleName} on owner=${entry.owner}.",
            )
        }
    }

    private suspend fun <A> applyObservationPausedLocked(
        entry: OwnerBindingEntry<A>,
        reason: LiveObservationPauseReason,
    ): JointObservationPauseOutcome {
        if (synchronized(entry.stateLock) { entry.principalUnavailable }) {
            return JointObservationPauseOutcome.Paused(reason)
        }
        val outcome = jointReader.applyObservationPaused(
            cursor = entry.cursor,
            reason = reason,
            sink = entry.sink,
        )
        if (outcome is JointObservationPauseOutcome.IncorporationFailed &&
            reason is LiveObservationPauseReason.VersionConflictRebuildRequired
        ) {
            val resyncSignal = JointResyncSignal(
                scope = ProjectionScope.Personal(entry.owner),
                reason = ProjectionResyncReason.JournalCorruption,
                currentWatermark = entry.cursor.snapshot().watermark,
                conflictingAgentId = reason.agentId,
            )
            synchronized(entry.stateLock) {
                entry.pendingResync = resyncSignal
            }
        }
        return outcome
    }

    private suspend fun consumeOwner(owner: ProjectionOwner): ProjectionOwnerConsumeOutcome {
        currentCoroutineContext().ensureActive()
        val entry = synchronized(registryLock) { activeBindings[owner] }
            ?: return ProjectionOwnerConsumeOutcome.Completed
        return consumeEntry(entry)
    }

    private suspend fun <A> consumeEntry(entry: OwnerBindingEntry<A>): ProjectionOwnerConsumeOutcome =
        withSerializedExecution(
            entry = entry,
            onAlreadyClosed = { ProjectionOwnerConsumeOutcome.Completed },
        ) {
            if (!isCurrentEntry(entry)) {
                return@withSerializedExecution ProjectionOwnerConsumeOutcome.Completed
            }
            val phase = synchronized(entry.stateLock) { entry.lifecyclePhase }
            if (phase == OwnerBindingLifecyclePhase.BufferingInitial) {
                return@withSerializedExecution ProjectionOwnerConsumeOutcome.Failed(
                    ProjectionOwnerBlockedException(entry.owner, ProjectionOwnerBlockReason.BaselineRequired),
                )
            }

            val pendingResync = synchronized(entry.stateLock) { entry.pendingResync }
            if (pendingResync != null) {
                return@withSerializedExecution when (val retried = recordResyncAttemptLocked(entry, pendingResync)) {
                    is ResyncAttemptResult.Confirmed -> ProjectionOwnerConsumeOutcome.Failed(
                        ProjectionOwnerBlockedException(
                            entry.owner,
                            ProjectionOwnerBlockReason.ResyncRequired(retried.signal.reason),
                        ),
                    )
                    is ResyncAttemptResult.Failed -> ProjectionOwnerConsumeOutcome.Failed(
                        retried.cause ?: ProjectionOwnerBlockedException(
                            entry.owner,
                            ProjectionOwnerBlockReason.PendingResync(pendingResync),
                        ),
                    )
                }
            }

            val hardBlock = currentHardBlockReason(entry)
            if (hardBlock != null) {
                return@withSerializedExecution ProjectionOwnerConsumeOutcome.Failed(
                    ProjectionOwnerBlockedException(entry.owner, hardBlock),
                )
            }

            val snap = entry.cursor.snapshot()
            val confirmedGeneration = snap.generation
                ?: return@withSerializedExecution ProjectionOwnerConsumeOutcome.Failed(
                    ProjectionOwnerBlockedException(entry.owner, ProjectionOwnerBlockReason.BaselineRequired),
                )

            val liveStatus = liveReader.observationStatus.value
            if (liveStatus !is CloudLiveObservationStatus.Active || liveStatus.generation != confirmedGeneration) {
                recordStatusPauseIfNonActiveLocked(entry, liveStatus)
                return@withSerializedExecution ProjectionOwnerConsumeOutcome.Failed(
                    ProjectionOwnerBlockedException(
                        entry.owner,
                        ProjectionOwnerBlockReason.ObservationUnavailable(liveStatus),
                    ),
                )
            }

            when (
                val outcome = jointReader.consumePersonalDelta(
                    caller = entry.caller,
                    cursor = entry.cursor,
                    aggregateReader = entry.aggregateReader,
                    sink = entry.sink,
                )
            ) {
                is JointDeltaStepOutcome.Published,
                is JointDeltaStepOutcome.NoChanges,
                -> ProjectionOwnerConsumeOutcome.Completed
                is JointDeltaStepOutcome.Resynced -> ProjectionOwnerConsumeOutcome.Failed(
                    ProjectionOwnerBlockedException(
                        entry.owner,
                        ProjectionOwnerBlockReason.ResyncRequired(outcome.signal.reason),
                    ),
                )
                is JointDeltaStepOutcome.PrincipalUnavailable -> {
                    synchronized(entry.stateLock) {
                        entry.principalUnavailable = true
                    }
                    ProjectionOwnerConsumeOutcome.Failed(
                        ProjectionOwnerBlockedException(
                            entry.owner,
                            ProjectionOwnerBlockReason.PrincipalUnavailable(outcome.owner),
                        ),
                    )
                }
                is JointDeltaStepOutcome.ObservationUnavailable -> {
                    recordStatusPauseIfNonActiveLocked(entry, outcome.status)
                    ProjectionOwnerConsumeOutcome.Failed(
                        ProjectionOwnerBlockedException(
                            entry.owner,
                            ProjectionOwnerBlockReason.ObservationUnavailable(outcome.status),
                        ),
                    )
                }
                is JointDeltaStepOutcome.BaselineRequired -> {
                    val reason = outcome.pendingResyncReason?.let { ProjectionOwnerBlockReason.ResyncRequired(it) }
                        ?: ProjectionOwnerBlockReason.BaselineRequired
                    ProjectionOwnerConsumeOutcome.Failed(
                        ProjectionOwnerBlockedException(entry.owner, reason),
                    )
                }
                is JointDeltaStepOutcome.IncorporationFailed -> ProjectionOwnerConsumeOutcome.Failed(
                    outcome.cause ?: IllegalStateException(
                        outcome.detail ?: "U12 delta incorporation failed for owner=${entry.owner}.",
                    ),
                )
            }
        }

    private suspend fun <A> recordStatusPauseIfNonActiveLocked(
        entry: OwnerBindingEntry<A>,
        status: CloudLiveObservationStatus,
    ) {
        val pauseReason = status.toLivePauseReasonOrNull() ?: return
        jointReader.applyObservationPaused(
            cursor = entry.cursor,
            reason = pauseReason,
            sink = entry.sink,
        )
    }

    private suspend fun <A> incorporateInitialResyncLocked(
        entry: OwnerBindingEntry<A>,
        signal: JointResyncSignal,
    ): JointInitialBaselineOutcome<A> = when (val result = recordResyncAttemptLocked(entry, signal)) {
        is ResyncAttemptResult.Confirmed -> JointInitialBaselineOutcome.Resynced(result.signal)
        is ResyncAttemptResult.Failed -> JointInitialBaselineOutcome.IncorporationFailed(result.cause, result.detail)
    }

    private suspend fun <A> recordResyncAttemptLocked(
        entry: OwnerBindingEntry<A>,
        signal: JointResyncSignal,
    ): ResyncAttemptResult {
        val resynced = try {
            entry.sink.incorporateResync(signal)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            JointResyncIncorporationResult.Failed(cause = failure, detail = failure.message)
        }
        return when (resynced) {
            JointResyncIncorporationResult.ResyncConfirmed -> {
                entry.cursor.withLock {
                    entry.cursor.markResyncConfirmed(signal.reason)
                }
                synchronized(entry.stateLock) {
                    entry.pendingResync = null
                    entry.rebuildRequired = null
                    if (!entry.closed) {
                        entry.lifecyclePhase = OwnerBindingLifecyclePhase.Active
                    }
                    entry.bufferedSignals.clear()
                    entry.overflowPause = null
                    entry.initialBufferOverflowed = false
                }
                ResyncAttemptResult.Confirmed(signal)
            }
            is JointResyncIncorporationResult.Failed -> {
                synchronized(entry.stateLock) {
                    entry.pendingResync = signal
                    if (!entry.closed) {
                        entry.lifecyclePhase = OwnerBindingLifecyclePhase.Active
                    }
                    entry.bufferedSignals.clear()
                    entry.overflowPause = null
                    entry.initialBufferOverflowed = false
                }
                ResyncAttemptResult.Failed(cause = resynced.cause, detail = resynced.detail)
            }
        }
    }

    private fun markInitialFailedLocked(
        entry: OwnerBindingEntry<*>,
        rebuild: InitialLiveCoverageRebuildReason?,
        unavailable: Boolean,
    ) {
        synchronized(entry.stateLock) {
            if (!entry.closed) {
                entry.lifecyclePhase = OwnerBindingLifecyclePhase.Active
            }
            entry.bufferedSignals.clear()
            entry.overflowPause = null
            entry.initialBufferOverflowed = false
            if (rebuild != null) {
                entry.rebuildRequired = rebuild
            }
            if (unavailable) {
                entry.principalUnavailable = true
            }
        }
    }

    private fun hasHardBlock(entry: OwnerBindingEntry<*>): Boolean =
        currentHardBlockReason(entry) != null

    private fun currentHardBlockReason(entry: OwnerBindingEntry<*>): ProjectionOwnerBlockReason? {
        val (unavailable, pendingResync, rebuild) = synchronized(entry.stateLock) {
            Triple(entry.principalUnavailable, entry.pendingResync, entry.rebuildRequired)
        }
        if (unavailable) {
            return ProjectionOwnerBlockReason.PrincipalUnavailable(entry.owner)
        }
        if (pendingResync != null) {
            return ProjectionOwnerBlockReason.PendingResync(pendingResync)
        }
        val snap = entry.cursor.snapshot()
        val confirmedResync = snap.pendingResyncReason
        if (confirmedResync != null) {
            return ProjectionOwnerBlockReason.ResyncRequired(confirmedResync)
        }
        if (rebuild != null) {
            return ProjectionOwnerBlockReason.RebuildRequired(rebuild)
        }
        if (snap.watermark == null || snap.generation == null) {
            return ProjectionOwnerBlockReason.BaselineRequired
        }
        return null
    }

    private fun deriveBindingState(entry: OwnerBindingEntry<*>): ProjectionOwnerBindingState {
        val phase = synchronized(entry.stateLock) {
            if (entry.closed) return@synchronized OwnerBindingLifecyclePhase.Closed
            entry.lifecyclePhase
        }
        if (phase == OwnerBindingLifecyclePhase.Closed || !isCurrentEntry(entry)) {
            return ProjectionOwnerBindingState.Closed
        }
        if (phase == OwnerBindingLifecyclePhase.BufferingInitial) {
            return ProjectionOwnerBindingState.BufferingInitial
        }
        val hardBlock = currentHardBlockReason(entry)
        if (hardBlock != null) {
            return ProjectionOwnerBindingState.Blocked(hardBlock)
        }
        val snap = entry.cursor.snapshot()
        val watermark = snap.watermark ?: return ProjectionOwnerBindingState.Blocked(ProjectionOwnerBlockReason.BaselineRequired)
        val generation = snap.generation ?: return ProjectionOwnerBindingState.Blocked(ProjectionOwnerBlockReason.BaselineRequired)
        val liveStatus = liveReader.observationStatus.value
        if (liveStatus !is CloudLiveObservationStatus.Active || liveStatus.generation != generation) {
            return ProjectionOwnerBindingState.Blocked(ProjectionOwnerBlockReason.ObservationUnavailable(liveStatus))
        }
        val paused = snap.livePausedReason
        if (paused != null) {
            return ProjectionOwnerBindingState.Blocked(ProjectionOwnerBlockReason.LivePaused(paused))
        }
        return ProjectionOwnerBindingState.Active(watermark = watermark, generation = generation)
    }

    private suspend fun registerActiveEntryAfterRetiringDrain(
        owner: ProjectionOwner,
        scheduler: ProjectionOwnerScheduler,
        entry: OwnerBindingEntry<*>,
    ) {
        while (true) {
            currentCoroutineContext().ensureActive()
            val retiringToAwait = synchronized(registryLock) {
                if (closed || scheduler.isClosed) {
                    throw BackendStopping()
                }
                check(owner !in activeBindings) {
                    "ProjectionOwnerBindingRegistry already has an active binding for owner=$owner."
                }
                val retiring = retiringBindings[owner]
                if (retiring == null || retiring.isEmpty()) {
                    activeBindings[owner] = entry
                    null
                } else {
                    retiring.toList()
                }
            } ?: return

            val currentExecEntry = currentCoroutineContext()[ActiveBindingExecutionContext]?.entry
            for (retiringEntry in retiringToAwait) {
                check(currentExecEntry !== retiringEntry) {
                    "Cannot rebind owner=$owner from inside its own retiring execution."
                }
            }
            for (retiringEntry in retiringToAwait) {
                retiringEntry.rebindReady.await()
                joinPendingSchedulerClose(retiringEntry)
            }
        }
    }

    private suspend fun <T> withSerializedExecution(
        entry: OwnerBindingEntry<*>,
        onAlreadyClosed: () -> T,
        block: suspend () -> T,
    ): T {
        val currentExec = currentCoroutineContext()[ActiveBindingExecutionContext]
        check(currentExec?.entry !== entry) {
            "Re-entrant serialized execution on ProjectionOwnerBinding for owner=${entry.owner} is not permitted."
        }
        return entry.serialMutex.withLock {
            val entered = synchronized(entry.stateLock) {
                if (entry.closed) {
                    false
                } else {
                    entry.serialHolderActive = true
                    true
                }
            }
            if (!entered) {
                return@withLock onAlreadyClosed()
            }
            try {
                withContext(ActiveBindingExecutionContext(entry = entry)) {
                    block()
                }
            } finally {
                synchronized(registryLock) {
                    synchronized(entry.stateLock) {
                        entry.serialHolderActive = false
                        if (entry.closed) {
                            tryCompleteRetirementLocked(entry)
                        }
                    }
                }
            }
        }
    }

    private fun isCurrentEntry(entry: OwnerBindingEntry<*>): Boolean = synchronized(registryLock) {
        if (closed || activeBindings[entry.owner] !== entry) return@synchronized false
        synchronized(entry.stateLock) { !entry.closed }
    }

    private fun revokeEntry(entry: OwnerBindingEntry<*>): Boolean {
        val liveSub: AutoCloseable?
        val schedReg: ProjectionOwnerRegistration?
        synchronized(registryLock) {
            synchronized(entry.stateLock) {
                if (entry.closed) return false
                entry.closed = true
                entry.lifecyclePhase = OwnerBindingLifecyclePhase.Closed
                entry.bufferedSignals.clear()
                entry.overflowPause = null
                entry.initialBufferOverflowed = false
                liveSub = entry.liveSubscription.also { entry.liveSubscription = null }
                schedReg = entry.schedulerRegistration.also { entry.schedulerRegistration = null }
                if (liveSub == null) {
                    entry.liveSubClosed = true
                }
                if (schedReg == null) {
                    entry.schedRevoked = true
                }
                if (activeBindings[entry.owner] === entry) {
                    activeBindings.remove(entry.owner)
                }
                if (entry.isReadyForRebindLocked()) {
                    entry.rebindReady.complete(Unit)
                } else {
                    retiringBindings.getOrPut(entry.owner) { LinkedHashSet() }.add(entry)
                }
            }
        }
        var primaryFailure: Throwable? = null
        try {
            if (liveSub != null) {
                try {
                    liveSub.close()
                } catch (failure: Throwable) {
                    primaryFailure = failure
                }
            }
            if (schedReg != null) {
                try {
                    schedReg.revoke()
                } catch (failure: Throwable) {
                    val existing = primaryFailure
                    if (existing == null) primaryFailure = failure
                    else if (existing !== failure) existing.addSuppressed(failure)
                }
            }
        } finally {
            markRevokeSideEffectsDone(entry)
        }
        primaryFailure?.let { throw it }
        return true
    }

    private fun markRevokeSideEffectsDone(entry: OwnerBindingEntry<*>) {
        synchronized(registryLock) {
            synchronized(entry.stateLock) {
                entry.liveSubClosed = true
                entry.schedRevoked = true
                tryCompleteRetirementLocked(entry)
            }
        }
    }

    private fun tryCompleteRetirementLocked(entry: OwnerBindingEntry<*>) {
        if (!entry.isReadyForRebindLocked()) return
        val retiring = retiringBindings[entry.owner]
        if (retiring != null) {
            retiring.remove(entry)
            if (retiring.isEmpty()) {
                retiringBindings.remove(entry.owner)
            }
        }
        entry.rebindReady.complete(Unit)
    }

    private suspend fun joinPendingSchedulerClose(entry: OwnerBindingEntry<*>) {
        val regToJoin = synchronized(entry.stateLock) { entry.pendingCloseRegistration } ?: return
        regToJoin.close()
        synchronized(entry.stateLock) {
            if (entry.pendingCloseRegistration === regToJoin) {
                entry.pendingCloseRegistration = null
            }
        }
    }

    private suspend fun closeEntrySuppressingOnFailure(
        entry: OwnerBindingEntry<*>,
        primaryFailure: Throwable,
    ) {
        try {
            withContext(NonCancellable) {
                closeEntry(entry)
            }
        } catch (cleanupFailure: Throwable) {
            if (cleanupFailure !== primaryFailure) {
                primaryFailure.addSuppressed(cleanupFailure)
            }
        }
    }

    private suspend fun closeEntry(entry: OwnerBindingEntry<*>) {
        val isSelfExecution = currentCoroutineContext()[ActiveBindingExecutionContext]?.entry === entry
        var primaryFailure: Throwable? = null
        withContext(NonCancellable) {
            try {
                revokeEntry(entry)
            } catch (failure: Throwable) {
                primaryFailure = failure
            }
            if (!isSelfExecution) {
                entry.rebindReady.await()
                try {
                    joinPendingSchedulerClose(entry)
                } catch (failure: Throwable) {
                    val existing = primaryFailure
                    if (existing == null) primaryFailure = failure
                    else if (existing !== failure) existing.addSuppressed(failure)
                }
            }
        }
        primaryFailure?.let { throw it }
    }

    private class BindingHandle<A>(
        private val registry: ProjectionOwnerBindingRegistry,
        private val entry: OwnerBindingEntry<A>,
    ) : ProjectionOwnerBinding<A> {
        override val owner: ProjectionOwner
            get() = entry.owner

        override val isActive: Boolean
            get() = registry.isCurrentEntry(entry)

        override fun state(): ProjectionOwnerBindingState = registry.deriveBindingState(entry)

        override fun snapshot(): JointOwnerSnapshot = entry.cursor.snapshot()

        override suspend fun rebuildBaseline(): JointInitialBaselineOutcome<A> =
            registry.rebuildBinding(entry)

        override fun revoke(): Boolean = registry.revokeEntry(entry)

        override suspend fun close() = registry.closeEntry(entry)
    }

    private class IdentityFencedSink<A>(
        private val registry: ProjectionOwnerBindingRegistry,
        private val entry: OwnerBindingEntry<A>,
        private val delegate: JointProjectionIncorporationSink<A>,
    ) : JointProjectionIncorporationSink<A> {
        override suspend fun incorporateInitialBaseline(baseline: JointInitialBaseline<A>): JointIncorporationResult {
            if (!registry.isCurrentEntry(entry)) {
                return JointIncorporationResult.Failed(detail = "ProjectionOwnerBinding for ${entry.owner} is closed.")
            }
            val result = delegate.incorporateInitialBaseline(baseline)
            if (result == JointIncorporationResult.Incorporated && !registry.isCurrentEntry(entry)) {
                return JointIncorporationResult.Failed(
                    detail = "ProjectionOwnerBinding for ${entry.owner} closed during initial baseline incorporation.",
                )
            }
            return result
        }

        override suspend fun incorporateDelta(delta: JointWorkspaceDelta<A>): JointIncorporationResult {
            if (!registry.isCurrentEntry(entry)) {
                return JointIncorporationResult.Failed(detail = "ProjectionOwnerBinding for ${entry.owner} is closed.")
            }
            val result = delegate.incorporateDelta(delta)
            if (result == JointIncorporationResult.Incorporated && !registry.isCurrentEntry(entry)) {
                return JointIncorporationResult.Failed(
                    detail = "ProjectionOwnerBinding for ${entry.owner} closed during delta incorporation.",
                )
            }
            return result
        }

        override suspend fun incorporateResync(signal: JointResyncSignal): JointResyncIncorporationResult {
            if (!registry.isCurrentEntry(entry)) {
                return JointResyncIncorporationResult.Failed(detail = "ProjectionOwnerBinding for ${entry.owner} is closed.")
            }
            val result = delegate.incorporateResync(signal)
            if (result == JointResyncIncorporationResult.ResyncConfirmed && !registry.isCurrentEntry(entry)) {
                return JointResyncIncorporationResult.Failed(
                    detail = "ProjectionOwnerBinding for ${entry.owner} closed during resync incorporation.",
                )
            }
            return result
        }
    }
}

private enum class OwnerBindingLifecyclePhase {
    BufferingInitial,
    Active,
    Closed,
}

private class OwnerBindingEntry<A>(
    val owner: ProjectionOwner,
    val caller: UserContext,
    val aggregateReader: PersonalDurableAggregateReader<A>,
    val cursor: JointOwnerCursor,
) {
    lateinit var sink: JointProjectionIncorporationSink<A>

    val serialMutex = Mutex()
    val stateLock = Any()
    val rebindReady = CompletableDeferred<Unit>()

    var lifecyclePhase: OwnerBindingLifecyclePhase = OwnerBindingLifecyclePhase.BufferingInitial
    var closed: Boolean = false
    var serialHolderActive: Boolean = false
    var liveSubClosed: Boolean = false
    var schedRevoked: Boolean = false
    var liveSubscription: AutoCloseable? = null
    var schedulerRegistration: ProjectionOwnerRegistration? = null
    var pendingCloseRegistration: ProjectionOwnerRegistration? = null

    val bufferedSignals = ArrayDeque<LiveOwnerSignal>()
    var overflowPause: LiveObservationPauseReason? = null
    var initialBufferOverflowed: Boolean = false

    var principalUnavailable: Boolean = false
    var pendingResync: JointResyncSignal? = null
    var rebuildRequired: InitialLiveCoverageRebuildReason? = null

    fun confirmedWatermarkOrNull(): AgentWatermark? {
        val eligible = synchronized(stateLock) {
            !closed &&
                lifecyclePhase == OwnerBindingLifecyclePhase.Active &&
                !principalUnavailable &&
                pendingResync == null &&
                rebuildRequired == null
        }
        if (!eligible) return null
        val snap = cursor.snapshot()
        return if (snap.requiresBaseline) null else snap.watermark
    }

    fun findBufferedVersionConflictLocked(): LiveObservationPauseReason.VersionConflictRebuildRequired? {
        val overflow = overflowPause as? LiveObservationPauseReason.VersionConflictRebuildRequired
        if (overflow != null) return overflow
        for (signal in bufferedSignals) {
            val paused = signal as? LiveOwnerSignal.ObservationPaused ?: continue
            val conflict = paused.reason as? LiveObservationPauseReason.VersionConflictRebuildRequired
            if (conflict != null) return conflict
        }
        return null
    }

    fun recordOverflowPauseLocked(reason: LiveObservationPauseReason) {
        if (overflowPause is LiveObservationPauseReason.VersionConflictRebuildRequired) {
            return
        }
        overflowPause = reason
    }

    fun isReadyForRebindLocked(): Boolean =
        closed && !serialHolderActive && liveSubClosed && schedRevoked
}

private class ActiveBindingExecutionContext(
    val entry: OwnerBindingEntry<*>,
) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ActiveBindingExecutionContext>
}

private sealed interface PreIncorporateCheck {
    data object Ready : PreIncorporateCheck
    data object Closed : PreIncorporateCheck
    data object BufferOverflowed : PreIncorporateCheck
    data class VersionConflict(
        val conflict: LiveObservationPauseReason.VersionConflictRebuildRequired,
    ) : PreIncorporateCheck
}

private sealed interface PostIncorporateDrain {
    data object Closed : PostIncorporateDrain
    data class BufferOverflowed(val overflowPause: LiveObservationPauseReason?) : PostIncorporateDrain
    data class Signals(
        val signals: List<LiveOwnerSignal>,
        val overflowPause: LiveObservationPauseReason?,
    ) : PostIncorporateDrain
}

private sealed interface SignalPreLockAction {
    data object Closed : SignalPreLockAction
    data object Buffered : SignalPreLockAction
    data class Rejected(val message: String) : SignalPreLockAction
    data object ProcessSerialized : SignalPreLockAction
}

private sealed interface LiveMutationDispatchResult {
    data object Accepted : LiveMutationDispatchResult
    data class Rejected(
        val message: String,
        val cause: Throwable? = null,
    ) : LiveMutationDispatchResult
}

private sealed interface ResyncAttemptResult {
    data class Confirmed(val signal: JointResyncSignal) : ResyncAttemptResult
    data class Failed(
        val cause: Throwable?,
        val detail: String?,
    ) : ResyncAttemptResult
}

private fun CloudLiveObservationStatus.toLivePauseReasonOrNull(): LiveObservationPauseReason? = when (this) {
    CloudLiveObservationStatus.GateClosed -> LiveObservationPauseReason.GateClosed
    is CloudLiveObservationStatus.AwaitingCompleteDiscovery ->
        LiveObservationPauseReason.AwaitingCompleteDiscovery(generation)
    is CloudLiveObservationStatus.CircuitBreakerOpen -> LiveObservationPauseReason.CircuitBreakerOpen(
        generation = generation,
        candidateCount = candidateCount,
        limit = limit,
        observedAtMs = observedAtMs,
    )
    is CloudLiveObservationStatus.Active -> null
}
