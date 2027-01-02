package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.postgres.PersonalAlignedAgentSnapshot
import io.github.stream29.kodex.agentsession.postgres.PersonalDurableAggregateReader
import io.github.stream29.kodex.agentsession.postgres.PersonalInitialCutResult
import io.github.stream29.kodex.agentsession.postgres.PersonalProjectionConsumeResult
import io.github.stream29.kodex.agentsession.postgres.PersonalProjectionReader
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.CommittedPgTurn
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCheck
import io.github.stream29.kodex.agentturn.contract.LiveTurnCompanionCorruption
import io.github.stream29.kodex.agentturn.contract.LiveTurnConfirmResult
import io.github.stream29.kodex.agentturn.contract.LiveTurnMergeResult
import io.github.stream29.kodex.agentturn.contract.LiveTurnObservationSnapshot
import io.github.stream29.kodex.agentturn.contract.LiveTurnPhase
import io.github.stream29.kodex.agentturn.contract.LiveTurnResolution
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.agentturn.contract.LiveTurnVersion
import io.github.stream29.kodex.agentturn.contract.mergeLiveTurnState
import io.github.stream29.kodex.agentturn.contract.resolveWith
import io.github.stream29.kodex.agentturn.redis.LiveDiscoveryMaxBatchSize
import io.github.stream29.kodex.agentturn.redis.LiveDiscoveryMaxRetainedCandidates
import io.github.stream29.kodex.agentturn.redis.LiveRetainedCandidatesResult
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjectionLane
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedAgentChange
import io.github.stream29.kodex.app.sessioncatalog.contract.IdentifiedLiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.app.sessioncatalog.contract.owner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

internal const val DefaultLiveReaderMaxBufferedHints: Int = LiveDiscoveryMaxRetainedCandidates
internal const val DefaultLiveReaderMaxCoverageBufferIds: Int = LiveDiscoveryMaxRetainedCandidates
internal const val DefaultLiveReaderMaxCoverageDrainRounds: Int = 3
internal const val DefaultLiveReaderInitialBackoffMs: Long = 250L
internal const val DefaultLiveReaderMaxBackoffMs: Long = 5_000L

/** Validated runtime limits for the single API-process [LiveChangeReader] (§3.3). */
internal data class LiveChangeReaderConfig(
    val maxRetainedCandidates: Int = LiveDiscoveryMaxRetainedCandidates,
    val batchSize: Int = LiveDiscoveryMaxBatchSize,
    val maxBufferedHints: Int = DefaultLiveReaderMaxBufferedHints,
    val maxCoverageBufferIds: Int = DefaultLiveReaderMaxCoverageBufferIds,
    val maxCoverageDrainRounds: Int = DefaultLiveReaderMaxCoverageDrainRounds,
    val initialRetryBackoffMs: Long = DefaultLiveReaderInitialBackoffMs,
    val maxRetryBackoffMs: Long = DefaultLiveReaderMaxBackoffMs,
) {
    init {
        require(maxRetainedCandidates in 1..LiveDiscoveryMaxRetainedCandidates) {
            "maxRetainedCandidates must be in 1..$LiveDiscoveryMaxRetainedCandidates, got $maxRetainedCandidates."
        }
        require(batchSize in 1..LiveDiscoveryMaxBatchSize) {
            "batchSize must be in 1..$LiveDiscoveryMaxBatchSize, got $batchSize."
        }
        require(maxBufferedHints > 0) { "maxBufferedHints must be positive, got $maxBufferedHints." }
        require(maxCoverageBufferIds > 0) { "maxCoverageBufferIds must be positive, got $maxCoverageBufferIds." }
        require(maxCoverageDrainRounds > 0) { "maxCoverageDrainRounds must be positive, got $maxCoverageDrainRounds." }
        require(initialRetryBackoffMs > 0L) { "initialRetryBackoffMs must be positive, got $initialRetryBackoffMs." }
        require(maxRetryBackoffMs >= initialRetryBackoffMs) {
            "maxRetryBackoffMs ($maxRetryBackoffMs) must be >= initialRetryBackoffMs ($initialRetryBackoffMs)."
        }
    }
}

/**
 * Narrow PostgreSQL routing and turn-issuance fact for one live candidate (§3.3).
 *
 * Strictly carries `(identity, committedTurn)` (`committedTurnClock`, `turnOpen`,
 * `cancellingHandoffPending`); never reads or injects an independent-snapshot `DurableAgentState`.
 */
internal data class LivePgTurnFact(
    val identity: AgentIdentity,
    val committedTurn: CommittedPgTurn,
) {
    val owner: ProjectionOwner
        get() = identity.owner

    val agentId: AgentId
        get() = identity.agentId

    val committedTurnClock: TurnClock
        get() = committedTurn.turnClock

    val turnOpen: Boolean
        get() = committedTurn.turnOpen

    val cancellingHandoffPending: Boolean
        get() = committedTurn.cancellingHandoffPending
}

/** Authoritative narrow PG lookup result for one live candidate in a bounded `<= 128` batch (§3.3). */
internal sealed interface LivePgTurnLookup {
    /** Physically present agent with active non-deleting owner and tenant. */
    data class Present(val fact: LivePgTurnFact) : LivePgTurnLookup

    /** Confirmed physically deleted (`agents` row absent); never used for `OwnerDeleting` or unauthorized rows. */
    data object PhysicallyAbsent : LivePgTurnLookup

    /** Owner/tenant is deleting or row visibility is uncertain; keep conservative without fabricating `Idle`. */
    data object OwnerDeletingOrUnavailable : LivePgTurnLookup
}

/**
 * Required upstream PG batch read port for [LiveChangeReader] (§3.3).
 *
 * Resolves strictly `(identity, committedTurnClock, turnOpen, cancellingHandoffPending)` for up to
 * [LiveDiscoveryMaxBatchSize] (`128`) candidates without reading or injecting `DurableAgentState`.
 * Any omitted ID is treated as uncertain (never guessed absent or `Idle`).
 */
internal fun interface LiveTurnPgBindingReader {
    suspend fun readTurnBindings(agentIds: Set<AgentId>): Map<AgentId, LivePgTurnLookup>
}

/** Candidate entering or replacing an owner's `ActiveSet`; requires §2.6 RR alignment before publication (§3.3). */
internal data class LiveActiveEntryCandidate(
    val identity: AgentIdentity,
    val state: LiveTurnState.Active,
    val previousActive: LiveTurnState.Active? = null,
    val observedAtMs: Long,
) {
    val agentId: AgentId
        get() = identity.agentId

    val owner: ProjectionOwner
        get() = identity.owner
}

/**
 * Proven terminal exit evidence for an agent currently in an owner's `ActiveSet` (§3.3).
 *
 * Hands verified `!turnOpen && !cancellingHandoffPending && isCleanlyAbsentForRecovery()` evidence
 * to U12 so U12 runs §2.6 RR catch-up and exits `ActiveSet` atomically with `H_new` without
 * emitting a premature `Running -> Idle -> Error/AwaitingReply` frame.
 */
internal data class LiveTerminationCandidate(
    val identity: AgentIdentity,
    val previousActive: LiveTurnState.Active,
    val verifiedTurnClock: TurnClock,
    val observedAtMs: Long,
) {
    val agentId: AgentId
        get() = identity.agentId

    val owner: ProjectionOwner
        get() = identity.owner
}

/** Reason an owner candidate requires §2.6 RR catch-up before live resolution can settle (§3.3). */
internal enum class LiveRefreshPgReason {
    /** Redis issued turn clock is ahead of narrow PG `committedTurnClock` (`RefreshPgRequired`). */
    RedisAheadOfPg,

    /** Previously active agent became physically absent in PG; RR must consume `AgentRemoved`/`TreeRemoved`. */
    PhysicallyAbsentInPg,
}

/** Candidate requiring §2.6 RR catch-up to align `D`, deletions, or `committedTurnClock`. */
internal data class LiveRefreshPgCandidate(
    val agentId: AgentId,
    val identity: AgentIdentity?,
    val reason: LiveRefreshPgReason,
    val observedAtMs: Long,
)

/** Cause for pausing live publication for subscribed owners without closing unrelated owners (§3.3, §3.5). */
internal sealed interface LiveObservationPauseReason {
    data object GateClosed : LiveObservationPauseReason

    data class AwaitingCompleteDiscovery(
        val generation: LiveObservationGeneration,
    ) : LiveObservationPauseReason

    data class CircuitBreakerOpen(
        val generation: LiveObservationGeneration,
        val candidateCount: Long,
        val limit: Int,
        val observedAtMs: Long,
    ) : LiveObservationPauseReason

    data class VersionConflictRebuildRequired(
        val generation: LiveObservationGeneration,
        val agentId: AgentId,
        val version: LiveTurnVersion,
    ) : LiveObservationPauseReason
}

/**
 * Owner-isolated downstream signal delivered by [LiveChangeReader] to a U12 Owner Observer
 * (§3.3, §3.5, §4.2).
 *
 * Never carries replay rings, SSE offsets, independent-snapshot `DurableAgentState`, or cross-owner IDs.
 */
internal sealed interface LiveOwnerSignal {
    /**
     * Pure Live Fast Path (§3.3, §4.2): strictly limited to an agent already confirmed in this
     * owner's `ActiveSet` undergoing a same-turnClock non-terminal `Active -> Active` change within
     * the same valid [generation] (`oldH == newH`, zero durable `D`).
     */
    data class PureLiveUpdate(
        val generation: LiveObservationGeneration,
        val previous: IdentifiedLiveTurnState,
        val current: IdentifiedLiveTurnState,
        val observedAtMs: Long,
    ) : LiveOwnerSignal {
        init {
            require(previous.identity == current.identity) {
                "PureLiveUpdate requires matching AgentIdentity."
            }
            val prevActive = requireNotNull(previous.state as? LiveTurnState.Active) {
                "PureLiveUpdate requires Active previous state."
            }
            val nextActive = requireNotNull(current.state as? LiveTurnState.Active) {
                "PureLiveUpdate requires Active next state."
            }
            require(nextActive.turnClock == prevActive.turnClock) {
                "PureLiveUpdate forbids turnClock advance (${prevActive.turnClock} -> ${nextActive.turnClock}); use RrBarrierRequired."
            }
            require(nextActive.version > prevActive.version) {
                "PureLiveUpdate requires strictly advancing LiveTurnVersion."
            }
        }
    }

    /**
     * ActiveSet entry, successor-turn replacement, proven termination exit, or PG-refresh candidate
     * batch requiring §2.6 RR catch-up and joint atomic publication before updating the owner's
     * canonical `ActiveSet` (§3.3).
     *
     * Downstream must call [LiveChangeReader.confirmOwnerActiveSet] only after its RR alignment and
     * canonical publication succeed; [LiveChangeReader] never advances unconfirmed state.
     */
    data class RrBarrierRequired(
        val generation: LiveObservationGeneration,
        val baselineMode: LiveBaselineMode,
        val entries: List<LiveActiveEntryCandidate>,
        val terminations: List<LiveTerminationCandidate>,
        val refreshPgCandidates: List<LiveRefreshPgCandidate>,
        val unconfirmedAgentIds: Set<AgentId>,
        val observedAtMs: Long,
    ) : LiveOwnerSignal {
        val isEmpty: Boolean
            get() = entries.isEmpty() && terminations.isEmpty() && refreshPgCandidates.isEmpty()
    }

    /**
     * §3.5 `ReplaceLiveBaseline` generation boundary: prior generation's `L` and `ActiveSet` lose
     * merge eligibility immediately (`LiveBaselineMode.Replace`). Carries strictly this owner's
     * verified replacement candidates; U12 must align via RR and confirm via
     * [LiveChangeReader.confirmOwnerActiveSet].
     */
    data class GenerationReplaced(
        val generation: LiveObservationGeneration,
        val observedAtMs: Long,
        val activeCandidates: List<LiveActiveEntryCandidate>,
        val verifiedIdleClocks: Map<AgentId, TurnClock>,
        val refreshPgCandidates: List<LiveRefreshPgCandidate>,
        val baselineMode: LiveBaselineMode = LiveBaselineMode.Replace,
    ) : LiveOwnerSignal {
        init {
            require(baselineMode == LiveBaselineMode.Replace) {
                "GenerationReplaced requires LiveBaselineMode.Replace, got $baselineMode."
            }
        }
    }

    /** Live observation paused (gate closed, awaiting reconnect rediscovery, circuit-breaker, or version conflict). */
    data class ObservationPaused(
        val reason: LiveObservationPauseReason,
    ) : LiveOwnerSignal
}

/** Downstream U12 Owner Observer sink strictly isolated to one [ProjectionOwner]. */
internal fun interface LiveOwnerSignalSink {
    suspend fun onSignal(owner: ProjectionOwner, signal: LiveOwnerSignal)
}

/** Reason §3.3 initial coverage anti-miss sequence could not prove continuity and must rebuild. */
internal enum class InitialLiveCoverageRebuildReason {
    GenerationChangedOrClosed,
    CutBufferOverflowed,
    CutBufferUnsettledAfterMaxRounds,
    PostCutBeyondH1Coverage,
}

/** Result of executing the §3.3 steps 1–6 initial owner live-coverage anti-miss sequence. */
internal sealed interface OwnerInitialLiveCoverageResult<out A> {
    /**
     * Complete proof-gated initial coverage for [owner] under [generation] jointly aligned to one
     * primary `REPEATABLE READ READ ONLY` [consumedProjection] cut (`H_0 -> H_1`):
     * - [initialWatermark] (`H_0`) and owner's `turn_status <> 'parked' OR cancelling_handoff_pending` rows were
     *   captured via [PersonalProjectionReader.captureInitialPersonalCut];
     * - Union with complete `HKEYS watchdog:turn_states` was verified in `<= 128` batches;
     * - [consumedProjection] advanced `(H_0, H_1]` via [PersonalProjectionReader.consumePersonalProjection]
     *   with real owner-scoped `alignedAgents` (`D + committedTurnClock`) and real U13 `durableAggregates`;
     * - Every entry in [activeEntries] and [verifiedIdleClocks] is proven aligned to [consumedProjection]
     *   at `H_1` (never splicing post-`H_1` live `L` with older `D`).
     *
     * Cold entities absent from [activeEntries] may receive `Idle(committedTurnClock, FINAL_SEQ)`
     * ONLY when absent from [unconfirmedTurnAgentIds] (§3.3 step 6). Downstream advances its stored
     * watermark to [newWatermark] and calls [LiveChangeReader.confirmOwnerActiveSet]
     * only after atomic baseline publication succeeds.
     */
    data class Ready<out A>(
        val owner: ProjectionOwner,
        val generation: LiveObservationGeneration,
        val observedAtMs: Long,
        val initialWatermark: AgentWatermark,
        val consumedProjection: PersonalProjectionConsumeResult.Consumed<A>,
        val activeEntries: Map<AgentId, IdentifiedLiveTurnState>,
        val verifiedIdleClocks: Map<AgentId, TurnClock>,
        val unconfirmedTurnAgentIds: Set<AgentId>,
    ) : OwnerInitialLiveCoverageResult<A> {
        init {
            require(consumedProjection.owner == owner) {
                "Initial coverage owner ($owner) must match consumedProjection.owner (${consumedProjection.owner})."
            }
            require(consumedProjection.previousWatermark == initialWatermark) {
                "Initial coverage initialWatermark ($initialWatermark) must match consumedProjection.previousWatermark (${consumedProjection.previousWatermark})."
            }
            for ((agentId, entry) in activeEntries) {
                require(entry.identity.agentId == agentId && entry.identity.owner == owner) {
                    "Active entry $agentId must belong to owner $owner."
                }
                val active = requireNotNull(entry.state as? LiveTurnState.Active) {
                    "Initial coverage activeEntries must carry LiveTurnState.Active for $agentId."
                }
                val aligned = requireNotNull(consumedProjection.alignedAgents[agentId]) {
                    "Initial coverage active entry $agentId must have H1-aligned durable snapshot in consumedProjection.alignedAgents."
                }
                require(isActiveAlignedToSnapshot(entry.identity, active, aligned)) {
                    "Initial coverage active entry $agentId (clock=${active.turnClock}, phase=${active.phase}) must align with H1 snapshot (clock=${aligned.committedTurnClock}, turnOpen=${aligned.turnOpen}, handoff=${aligned.cancellingHandoffPending})."
                }
            }
            for ((agentId, idleClock) in verifiedIdleClocks) {
                val aligned = requireNotNull(consumedProjection.alignedAgents[agentId]) {
                    "Initial coverage verifiedIdleClocks entry $agentId must have H1-aligned durable snapshot in consumedProjection.alignedAgents."
                }
                require(!aligned.turnOpen && !aligned.cancellingHandoffPending && aligned.committedTurnClock == idleClock) {
                    "Initial coverage verifiedIdleClocks entry $agentId (clock=$idleClock) must match closed H1 snapshot."
                }
            }
        }

        val alignedAgents: Map<AgentId, PersonalAlignedAgentSnapshot>
            get() = consumedProjection.alignedAgents

        val durableAggregates: A
            get() = consumedProjection.durableAggregates

        val newWatermark: AgentWatermark
            get() = consumedProjection.newWatermark
    }

    /** Live observation is currently paused or gate is closed; cannot build complete initial coverage. */
    data class ObservationUnavailable(
        val status: CloudLiveObservationStatus,
    ) : OwnerInitialLiveCoverageResult<Nothing>

    /** Authenticated caller or tenant is missing, deleting, or role-mismatched. */
    data class PrincipalUnavailable(
        val owner: ProjectionOwner,
    ) : OwnerInitialLiveCoverageResult<Nothing>

    /** Personal journal lane discontinuity, corruption, or resync marker detected during RR read. */
    data class ResyncRequired(
        val scope: ProjectionScope.Personal,
        val reason: ProjectionResyncReason,
        val currentBounds: AgentWatermarkBounds? = null,
        val trimmedGapLanes: Set<AgentProjectionLane> = emptySet(),
        val aheadOfTailLanes: Set<AgentProjectionLane> = emptySet(),
    ) : OwnerInitialLiveCoverageResult<Nothing>

    /** Generation rotated, circuit-breaker tripped, or cut buffer overflowed; caller must rebuild baseline. */
    data class RebuildRequired(
        val reason: InitialLiveCoverageRebuildReason,
    ) : OwnerInitialLiveCoverageResult<Nothing>
}

/**
 * Single process-shared API live discovery reader (§3.3, §3.5, §4.2 U11).
 *
 * Reuses U10 [CloudTurnRecoveryGate.observationStatus], [CloudTurnRecoveryCoordinator] events
 * (including its 500ms healthy process-level `HKEYS` fingerprint, same-generation rediscovery,
 * observation circuit-breaker, and `ReplaceLiveBaseline`), [RedisTurnStoreHandle], and
 * [PersonalProjectionReader] without duplicating recovery coordination, creating extra Redis
 * clients, running per-agent polling, injecting independent-snapshot `D`, synthesizing empty
 * aggregates, or writing U12 replay rings.
 */
internal class LiveChangeReader(
    private val scope: CoroutineScope,
    private val gate: CloudTurnRecoveryGate,
    private val database: PostgresDatabase,
    private val turnStore: RedisTurnStoreHandle,
    private val pgBindingReader: LiveTurnPgBindingReader,
    private val config: LiveChangeReaderConfig = LiveChangeReaderConfig(),
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
) : CoroutineCloseable {
    private val stateLock = Any()
    private val closed = AtomicBoolean(false)
    private val wakeChannel = Channel<Unit>(Channel.CONFLATED)

    private var readerScope: CoroutineScope? = null
    private var loopJob: Job? = null

    private val ownerSubscriptions = LinkedHashMap<ProjectionOwner, OwnerSubscriptionState>()
    private val activeCoverageBuffers = LinkedHashSet<OwnerCoverageBuffer>()

    private var currentGeneration: LiveObservationGeneration? = null
    private var lastKnownRetainedIds: Set<AgentId> = emptySet()
    private var pendingHintIds = LinkedHashSet<AgentId>()
    private var pendingUnconfirmedIds = LinkedHashSet<AgentId>()
    private var fullRediscoveryNeeded: Boolean = false
    private var pendingRediscoveryCandidates: Set<AgentId>? = null
    private var pendingRediscoveryObservedAtMs: Long? = null
    private var pendingReplacementBaseline: CloudLiveReplacementBaseline? = null
    private var lastDeliveredPause: LiveObservationPauseReason? = null

    /** Single shared observation completeness status delegated directly from [gate] (no second state source). */
    val observationStatus: StateFlow<CloudLiveObservationStatus>
        get() = gate.observationStatus

    /** Starts the single shared live discovery loop under a child scope of [scope]. */
    fun start(): Job = synchronized(stateLock) {
        check(!closed.get()) { "LiveChangeReader is closed." }
        check(loopJob == null) { "LiveChangeReader is already started." }
        val childScope = scope.supervisorChildScope(CoroutineName("cloud-live-change-reader"))
        readerScope = childScope
        val job = childScope.launch(CoroutineName("cloud-live-change-reader-loop")) {
            runReaderLoop(childScope)
        }
        loopJob = job
        job
    }

    /**
     * Registers one strictly owner-isolated downstream U12 observer sink. Closing the returned
     * handle removes only this registration by object identity.
     */
    fun subscribeOwner(
        owner: ProjectionOwner,
        sink: LiveOwnerSignalSink,
    ): AutoCloseable {
        check(!closed.get()) { "LiveChangeReader is closed." }
        val entry = OwnerSubscriptionState(sink = sink)
        synchronized(stateLock) {
            check(owner !in ownerSubscriptions) {
                "LiveChangeReader already has an active subscription for owner=$owner."
            }
            ownerSubscriptions[owner] = entry
        }
        return AutoCloseable {
            synchronized(stateLock) {
                if (ownerSubscriptions[owner] === entry) {
                    ownerSubscriptions.remove(owner)
                }
            }
        }
    }

    /**
     * Confirms [owner]'s post-RR aligned `ActiveSet` under [generation].
     *
     * Only entries confirmed here are eligible for [LiveOwnerSignal.PureLiveUpdate] fast-path
     * delivery; returns `false` without mutating state if [generation] is no longer current or
     * [owner] is not subscribed.
     */
    fun confirmOwnerActiveSet(
        owner: ProjectionOwner,
        generation: LiveObservationGeneration,
        activeEntries: Map<AgentId, IdentifiedLiveTurnState>,
    ): Boolean {
        for ((agentId, entry) in activeEntries) {
            require(entry.identity.agentId == agentId) {
                "ActiveSet entry key $agentId disagreed with identity.agentId ${entry.identity.agentId}."
            }
            require(entry.identity.owner == owner) {
                "Cross-owner ActiveSet entry rejected: expected $owner, got ${entry.identity.owner}."
            }
            require(entry.state is LiveTurnState.Active) {
                "Confirmed ActiveSet may contain only LiveTurnState.Active, got ${entry.state}."
            }
        }
        return synchronized(stateLock) {
            if (!gate.isObservationGenerationValid(generation)) return@synchronized false
            if (currentGeneration != null && currentGeneration != generation) return@synchronized false
            val subscription = ownerSubscriptions[owner] ?: return@synchronized false
            subscription.confirmedGeneration = generation
            subscription.confirmedActive.clear()
            subscription.confirmedActive.putAll(activeEntries)
            true
        }
    }

    /**
     * Upstream event hook wired directly to `CloudTurnRecoveryCoordinator(..., onEvent = reader::onCoordinatorEvent)`.
     * Reuses the coordinator's shared invalidation channel, 500ms healthy `HKEYS` fingerprint,
     * same-generation rediscovery, circuit-breaker, and `ReplaceLiveBaseline` without duplicating
     * recovery loops or Redis polling.
     */
    fun onCoordinatorEvent(event: CloudTurnRecoveryCoordinatorEvent) {
        if (closed.get()) return
        when (event) {
            is CloudTurnRecoveryCoordinatorEvent.SharedChannelHintObserved ->
                onSharedInvalidationHint(event.agentIds)
            is CloudTurnRecoveryCoordinatorEvent.HealthFingerprintVerified ->
                onHealthFingerprintVerified(event)
            is CloudTurnRecoveryCoordinatorEvent.SameGenerationRediscovered ->
                onSameGenerationRediscovered(event.generation, event.candidateAgentIds, event.observedAtMs)
            is CloudTurnRecoveryCoordinatorEvent.ObservationCircuitBreakerRecovered ->
                onSameGenerationRediscovered(event.generation, event.candidateAgentIds, event.observedAtMs)
            is CloudTurnRecoveryCoordinatorEvent.RecoveryReopened ->
                onReplacementBaselineReady(event.generation, event.baseline)
            is CloudTurnRecoveryCoordinatorEvent.ObservationCircuitBreakerOpened ->
                onObservationCircuitBreakerOpened(event.generation)
            is CloudTurnRecoveryCoordinatorEvent.SharedChannelDisconnected,
            is CloudTurnRecoveryCoordinatorEvent.FaultTriggered,
            is CloudTurnRecoveryCoordinatorEvent.HealthCheckFailed,
            -> onObservationDisrupted()
            is CloudTurnRecoveryCoordinatorEvent.RecoveryBlocked,
            is CloudTurnRecoveryCoordinatorEvent.RecoverySuperseded,
            is CloudTurnRecoveryCoordinatorEvent.RecoveryAttemptUnbound,
            is CloudTurnRecoveryCoordinatorEvent.RecoveryNotActive,
            is CloudTurnRecoveryCoordinatorEvent.RunIdUnavailable,
            is CloudTurnRecoveryCoordinatorEvent.RunIdVerificationFailed,
            -> Unit
        }
    }

    /**
     * Buffers per-agent invalidation hints from the shared `activeAgentIdInvalidations()` channel
     * (`null` requests immediate full same-generation rediscovery). Overflow sets
     * `fullRediscoveryNeeded` and never drops silently.
     */
    fun onSharedInvalidationHint(agentIds: Set<AgentId>?) {
        if (closed.get()) return
        synchronized(stateLock) {
            if (agentIds == null) {
                fullRediscoveryNeeded = true
                pendingHintIds.clear()
                for (buffer in activeCoverageBuffers) {
                    buffer.markOverflowed()
                }
            } else if (agentIds.isNotEmpty()) {
                if (!fullRediscoveryNeeded) {
                    if (pendingHintIds.size + agentIds.size > config.maxBufferedHints) {
                        fullRediscoveryNeeded = true
                        pendingHintIds.clear()
                    } else {
                        pendingHintIds.addAll(agentIds)
                    }
                }
                for (buffer in activeCoverageBuffers) {
                    buffer.recordHints(agentIds, config.maxCoverageBufferIds)
                }
            }
        }
        signalWake()
    }

    /** Requests immediate bounded rediscovery under the current valid observation generation. */
    fun requestRediscovery() {
        onSharedInvalidationHint(null)
    }

    /**
     * Executes the §3.3 steps 1–6 initial owner live-coverage anti-miss sequence:
     * 1. Attaches a bounded post-cut change buffer before touching PG or Redis.
     * 2. Captures `H_0` and owner's `turn_status <> 'parked' OR cancelling_handoff_pending` candidates in one
     *    primary `REPEATABLE READ READ ONLY` snapshot via [PersonalProjectionReader.captureInitialPersonalCut].
     * 3. Takes the union with complete `HKEYS watchdog:turn_states` (`HLEN <= 1024`) and verifies
     *    in bounded `<= 128` batches (reusing `resolveWith` and standalone `confirmLiveTurnIssued`).
     * 4. Advances `H_0 -> H_1` in one primary RR RO snapshot via [PersonalProjectionReader.consumePersonalProjection]
     *    with mandatory [aggregateReader], obtaining exact aligned `D + committedTurnClock`, folded
     *    `(H_0, H_1]` changes, and real U13 durable aggregate replacements without advancing any
     *    stored consumer watermark or synthesizing empty aggregates.
     * 5. Re-verifies unconfirmed / `(H_0, H_1]` candidates and drains the bounded cut buffer; if any
     *    post-cut candidate exceeds `H_1`'s proven durable coverage, re-aligns `(H_0, H_next]` within
     *    [LiveChangeReaderConfig.maxCoverageDrainRounds] or fails closed with
     *    [OwnerInitialLiveCoverageResult.RebuildRequired] (never combining cross-snapshot `L` with
     *    older `D`).
     * 6. Exposes jointly `H_1`-aligned [OwnerInitialLiveCoverageResult.Ready] without filling
     *    [OwnerInitialLiveCoverageResult.Ready.unconfirmedTurnAgentIds] with fabricated `Idle`.
     */
    suspend fun <A> captureOwnerInitialCoverage(
        caller: UserContext,
        aggregateReader: PersonalDurableAggregateReader<A>,
    ): OwnerInitialLiveCoverageResult<A> {
        currentCoroutineContext().ensureActive()
        check(!closed.get()) { "LiveChangeReader is closed." }
        val initialStatus = gate.observationStatus.value
        val generation = (initialStatus as? CloudLiveObservationStatus.Active)?.generation
            ?: return OwnerInitialLiveCoverageResult.ObservationUnavailable(initialStatus)
        val owner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
        val buffer = OwnerCoverageBuffer(generation = generation)
        synchronized(stateLock) {
            activeCoverageBuffers.add(buffer)
        }
        try {
            // Step 2: Capture H_0 + owner open/handoff candidates in ONE primary RR RO snapshot.
            val captured = when (
                val initialCut = PersonalProjectionReader.captureInitialPersonalCut(
                    database = database,
                    caller = caller,
                    dispatcher = dispatcher,
                )
            ) {
                is PersonalInitialCutResult.PrincipalUnavailable ->
                    return OwnerInitialLiveCoverageResult.PrincipalUnavailable(initialCut.owner)
                is PersonalInitialCutResult.ResyncRequired ->
                    return OwnerInitialLiveCoverageResult.ResyncRequired(
                        scope = initialCut.scope,
                        reason = initialCut.reason,
                        currentBounds = initialCut.currentBounds,
                    )
                is PersonalInitialCutResult.Captured -> initialCut
            }

            checkCoverageGenerationIntact(generation, buffer)?.let { return it }

            // Step 3: Complete bounded HKEYS watchdog:turn_states discovery + union verification.
            val discovery = turnStore.listRetainedTurnCandidates(config.maxRetainedCandidates)
            val (redisRetainedIds, baseObservedAtMs) = when (discovery) {
                is LiveRetainedCandidatesResult.Complete -> discovery.agentIds to discovery.observedAtMs
                is LiveRetainedCandidatesResult.CircuitBreakerTripped -> {
                    gate.reportObservationCircuitBreaker(
                        generation = generation,
                        candidateCount = discovery.candidateCount,
                        limit = discovery.limit,
                        observedAtMs = discovery.observedAtMs,
                    )
                    return OwnerInitialLiveCoverageResult.ObservationUnavailable(gate.observationStatus.value)
                }
                is LiveRetainedCandidatesResult.Corrupted -> {
                    gate.reportCompanionCorruption(discovery.reason)
                    return OwnerInitialLiveCoverageResult.ObservationUnavailable(gate.observationStatus.value)
                }
            }

            val activeById = LinkedHashMap<AgentId, IdentifiedLiveTurnState>()
            val idleClocksById = LinkedHashMap<AgentId, TurnClock>()
            val unconfirmedIds = LinkedHashSet<AgentId>()
            var latestObservedAtMs = baseObservedAtMs

            val capturedCandidateIds = captured.candidateAgentIds
            val initialUnion = LinkedHashSet<AgentId>(capturedCandidateIds.size + redisRetainedIds.size)
            initialUnion.addAll(capturedCandidateIds)
            initialUnion.addAll(redisRetainedIds)

            when (
                val initialEval = verifyCandidatesForOwner(
                    owner = owner,
                    generation = generation,
                    candidateIds = initialUnion,
                    activeById = activeById,
                    idleClocksById = idleClocksById,
                    unconfirmedIds = unconfirmedIds,
                )
            ) {
                is OwnerEvalStep.Completed -> {
                    if (initialEval.maxObservedAtMs > latestObservedAtMs) {
                        latestObservedAtMs = initialEval.maxObservedAtMs
                    }
                }
                OwnerEvalStep.GenerationInvalidated ->
                    return OwnerInitialLiveCoverageResult.RebuildRequired(InitialLiveCoverageRebuildReason.GenerationChangedOrClosed)
                is OwnerEvalStep.CorruptionReported ->
                    return OwnerInitialLiveCoverageResult.ObservationUnavailable(gate.observationStatus.value)
            }

            // Steps 4–5: Jointly align (H_0, H_1] via PersonalProjectionReader.consumePersonalProjection
            // (including aligned D + real U13 aggregates) and drain bounded post-cut hints. Any candidate
            // exceeding H_1's proven durable coverage triggers bounded re-alignment or explicit RebuildRequired.
            val requestedAlignedIds = LinkedHashSet<AgentId>(
                capturedCandidateIds.size + activeById.size + idleClocksById.size + unconfirmedIds.size,
            )
            requestedAlignedIds.addAll(capturedCandidateIds)
            var round = 0
            while (true) {
                checkCoverageGenerationIntact(generation, buffer)?.let { return it }
                round++
                val preConsumeHints = synchronized(stateLock) { buffer.drainHints() }
                    ?: return OwnerInitialLiveCoverageResult.RebuildRequired(
                        InitialLiveCoverageRebuildReason.CutBufferOverflowed,
                    )
                if (preConsumeHints.isNotEmpty()) {
                    when (
                        val preEval = verifyCandidatesForOwner(
                            owner = owner,
                            generation = generation,
                            candidateIds = preConsumeHints,
                            activeById = activeById,
                            idleClocksById = idleClocksById,
                            unconfirmedIds = unconfirmedIds,
                        )
                    ) {
                        is OwnerEvalStep.Completed -> {
                            if (preEval.maxObservedAtMs > latestObservedAtMs) {
                                latestObservedAtMs = preEval.maxObservedAtMs
                            }
                        }
                        OwnerEvalStep.GenerationInvalidated ->
                            return OwnerInitialLiveCoverageResult.RebuildRequired(
                                InitialLiveCoverageRebuildReason.GenerationChangedOrClosed,
                            )
                        is OwnerEvalStep.CorruptionReported ->
                            return OwnerInitialLiveCoverageResult.ObservationUnavailable(gate.observationStatus.value)
                    }
                }
                checkCoverageGenerationIntact(generation, buffer)?.let { return it }

                requestedAlignedIds.addAll(activeById.keys)
                requestedAlignedIds.addAll(idleClocksById.keys)
                requestedAlignedIds.addAll(unconfirmedIds)

                val consumed = when (
                    val consumeResult = PersonalProjectionReader.consumePersonalProjection(
                        database = database,
                        caller = caller,
                        fromWatermark = captured.watermark,
                        aggregateReader = aggregateReader,
                        alignedAgentIds = requestedAlignedIds.toSet(),
                        dispatcher = dispatcher,
                    )
                ) {
                    is PersonalProjectionConsumeResult.PrincipalUnavailable ->
                        return OwnerInitialLiveCoverageResult.PrincipalUnavailable(consumeResult.owner)
                    is PersonalProjectionConsumeResult.ResyncRequired ->
                        return OwnerInitialLiveCoverageResult.ResyncRequired(
                            scope = consumeResult.scope,
                            reason = consumeResult.reason,
                            currentBounds = consumeResult.currentBounds,
                            trimmedGapLanes = consumeResult.trimmedGapLanes,
                            aheadOfTailLanes = consumeResult.aheadOfTailLanes,
                        )
                    is PersonalProjectionConsumeResult.Consumed -> consumeResult
                }

                for (missingId in consumed.missingAlignedAgentIds) {
                    activeById.remove(missingId)
                    idleClocksById.remove(missingId)
                    unconfirmedIds.remove(missingId)
                }
                val reverifyIds = LinkedHashSet<AgentId>(unconfirmedIds.size + consumed.folded.agentChanges.size)
                reverifyIds.addAll(unconfirmedIds)
                for ((agentId, change) in consumed.folded.agentChanges) {
                    when (change) {
                        is FoldedAgentChange.TurnBindingOnly -> reverifyIds.add(agentId)
                        is FoldedAgentChange.Upsert -> {
                            if (change.committedTurnClock.value > 0L ||
                                agentId in activeById ||
                                agentId in idleClocksById ||
                                agentId in unconfirmedIds
                            ) {
                                reverifyIds.add(agentId)
                            }
                        }
                        is FoldedAgentChange.Removed -> {
                            activeById.remove(agentId)
                            idleClocksById.remove(agentId)
                            unconfirmedIds.remove(agentId)
                        }
                    }
                }
                if (consumed.folded.treeRemovals.isNotEmpty()) {
                    val removedRoots = consumed.folded.treeRemovals.keys
                    val activeIter = activeById.entries.iterator()
                    while (activeIter.hasNext()) {
                        val entry = activeIter.next()
                        if (entry.value.identity.rootAgentId in removedRoots) {
                            activeIter.remove()
                            idleClocksById.remove(entry.key)
                            unconfirmedIds.remove(entry.key)
                        }
                    }
                }
                for ((agentId, aligned) in consumed.alignedAgents) {
                    val activeEntry = activeById[agentId]
                    val activeState = activeEntry?.state as? LiveTurnState.Active
                    if (activeEntry != null && activeState != null && !isActiveAlignedToSnapshot(activeEntry.identity, activeState, aligned)) {
                        reverifyIds.add(agentId)
                    }
                    val idleClock = idleClocksById[agentId]
                    if (idleClock != null &&
                        (aligned.turnOpen || aligned.cancellingHandoffPending || aligned.committedTurnClock != idleClock)
                    ) {
                        reverifyIds.add(agentId)
                    }
                    if (activeEntry == null && idleClock == null && agentId !in unconfirmedIds &&
                        (aligned.turnOpen || aligned.cancellingHandoffPending)
                    ) {
                        reverifyIds.add(agentId)
                    }
                }

                val postConsumeHints = synchronized(stateLock) { buffer.drainHints() }
                    ?: return OwnerInitialLiveCoverageResult.RebuildRequired(
                        InitialLiveCoverageRebuildReason.CutBufferOverflowed,
                    )
                reverifyIds.addAll(postConsumeHints)

                if (reverifyIds.isNotEmpty()) {
                    when (
                        val recheck = verifyCandidatesForOwner(
                            owner = owner,
                            generation = generation,
                            candidateIds = reverifyIds,
                            activeById = activeById,
                            idleClocksById = idleClocksById,
                            unconfirmedIds = unconfirmedIds,
                        )
                    ) {
                        is OwnerEvalStep.Completed -> {
                            if (recheck.maxObservedAtMs > latestObservedAtMs) {
                                latestObservedAtMs = recheck.maxObservedAtMs
                            }
                        }
                        OwnerEvalStep.GenerationInvalidated ->
                            return OwnerInitialLiveCoverageResult.RebuildRequired(
                                InitialLiveCoverageRebuildReason.GenerationChangedOrClosed,
                            )
                        is OwnerEvalStep.CorruptionReported ->
                            return OwnerInitialLiveCoverageResult.ObservationUnavailable(gate.observationStatus.value)
                    }
                }

                // Drain any hints that arrived while recheck ran (filtered strictly to owner).
                val trailingHints = synchronized(stateLock) { buffer.drainHints() }
                    ?: return OwnerInitialLiveCoverageResult.RebuildRequired(
                        InitialLiveCoverageRebuildReason.CutBufferOverflowed,
                    )
                if (trailingHints.isNotEmpty()) {
                    when (
                        val trailingEval = verifyCandidatesForOwner(
                            owner = owner,
                            generation = generation,
                            candidateIds = trailingHints,
                            activeById = activeById,
                            idleClocksById = idleClocksById,
                            unconfirmedIds = unconfirmedIds,
                        )
                    ) {
                        is OwnerEvalStep.Completed -> {
                            if (trailingEval.maxObservedAtMs > latestObservedAtMs) {
                                latestObservedAtMs = trailingEval.maxObservedAtMs
                            }
                        }
                        OwnerEvalStep.GenerationInvalidated ->
                            return OwnerInitialLiveCoverageResult.RebuildRequired(
                                InitialLiveCoverageRebuildReason.GenerationChangedOrClosed,
                            )
                        is OwnerEvalStep.CorruptionReported ->
                            return OwnerInitialLiveCoverageResult.ObservationUnavailable(gate.observationStatus.value)
                    }
                }

                checkCoverageGenerationIntact(generation, buffer)?.let { return it }
                val beyondH1 = findIdsBeyondH1Coverage(consumed, activeById, idleClocksById, unconfirmedIds)
                val hasMoreBufferedHints = synchronized(stateLock) { buffer.hasPendingHintsOrOverflow() }
                if (beyondH1.isEmpty() && !hasMoreBufferedHints) {
                    // Step 6: Jointly aligned at H_1 = consumed.newWatermark; never splice cross-snapshot L with old D.
                    return OwnerInitialLiveCoverageResult.Ready(
                        owner = owner,
                        generation = generation,
                        observedAtMs = latestObservedAtMs,
                        initialWatermark = captured.watermark,
                        consumedProjection = consumed,
                        activeEntries = activeById.toMap(),
                        verifiedIdleClocks = idleClocksById.toMap(),
                        unconfirmedTurnAgentIds = unconfirmedIds.toSet(),
                    )
                }
                requestedAlignedIds.addAll(beyondH1)
                // Only retry re-alignment if bounded rounds remain; otherwise explicitly fail closed with RebuildRequired.
                if (round >= config.maxCoverageDrainRounds) {
                    val reason = if (beyondH1.isNotEmpty()) {
                        InitialLiveCoverageRebuildReason.PostCutBeyondH1Coverage
                    } else {
                        InitialLiveCoverageRebuildReason.CutBufferUnsettledAfterMaxRounds
                    }
                    return OwnerInitialLiveCoverageResult.RebuildRequired(reason)
                }
            }
        } finally {
            synchronized(stateLock) {
                activeCoverageBuffers.remove(buffer)
            }
        }
    }

    private fun <A> findIdsBeyondH1Coverage(
        consumed: PersonalProjectionConsumeResult.Consumed<A>,
        activeById: Map<AgentId, IdentifiedLiveTurnState>,
        idleClocksById: Map<AgentId, TurnClock>,
        unconfirmedIds: Set<AgentId>,
    ): Set<AgentId> {
        val beyond = LinkedHashSet<AgentId>()
        for ((agentId, entry) in activeById) {
            val aligned = consumed.alignedAgents[agentId]
            val active = entry.state as? LiveTurnState.Active
            if (aligned == null || active == null || !isActiveAlignedToSnapshot(entry.identity, active, aligned)) {
                beyond.add(agentId)
            }
        }
        for ((agentId, idleClock) in idleClocksById) {
            val aligned = consumed.alignedAgents[agentId]
            if (aligned == null ||
                aligned.turnOpen ||
                aligned.cancellingHandoffPending ||
                aligned.committedTurnClock != idleClock
            ) {
                beyond.add(agentId)
            }
        }
        for (agentId in unconfirmedIds) {
            if (agentId !in consumed.alignedAgents && agentId !in consumed.missingAlignedAgentIds) {
                beyond.add(agentId)
            }
        }
        for ((agentId, aligned) in consumed.alignedAgents) {
            if ((aligned.turnOpen || aligned.cancellingHandoffPending) &&
                agentId !in activeById &&
                agentId !in idleClocksById &&
                agentId !in unconfirmedIds
            ) {
                beyond.add(agentId)
            }
        }
        return beyond
    }

    override suspend fun close() {
        val scopeToClose = synchronized(stateLock) {
            closed.set(true)
            for (buffer in activeCoverageBuffers) {
                buffer.markGenerationInvalidated()
            }
            activeCoverageBuffers.clear()
            ownerSubscriptions.clear()
            pendingHintIds.clear()
            pendingUnconfirmedIds.clear()
            lastKnownRetainedIds = emptySet()
            pendingRediscoveryCandidates = null
            pendingReplacementBaseline = null
            readerScope
        }
        wakeChannel.close()
        scopeToClose?.cancelAndJoin()
    }

    private fun onHealthFingerprintVerified(event: CloudTurnRecoveryCoordinatorEvent.HealthFingerprintVerified) {
        val fp = event.fingerprint
        synchronized(stateLock) {
            if (currentGeneration != fp.generation) {
                currentGeneration = fp.generation
                lastKnownRetainedIds = emptySet()
                fullRediscoveryNeeded = true
                pendingRediscoveryCandidates = fp.candidateAgentIds
                pendingRediscoveryObservedAtMs = fp.observedAtMs
                for (buffer in activeCoverageBuffers) {
                    if (buffer.generation != fp.generation) {
                        buffer.markGenerationInvalidated()
                    }
                }
            } else {
                val added = fp.candidateAgentIds - lastKnownRetainedIds
                val removed = lastKnownRetainedIds - fp.candidateAgentIds
                val disappearedActive = collectDisappearedActiveIdsLocked(fp.generation, fp.candidateAgentIds)
                val diff = LinkedHashSet<AgentId>(added.size + removed.size + disappearedActive.size)
                diff.addAll(added)
                diff.addAll(removed)
                diff.addAll(disappearedActive)
                lastKnownRetainedIds = fp.candidateAgentIds
                if (diff.isNotEmpty()) {
                    if (!fullRediscoveryNeeded) {
                        if (pendingHintIds.size + diff.size > config.maxBufferedHints) {
                            fullRediscoveryNeeded = true
                            pendingHintIds.clear()
                        } else {
                            pendingHintIds.addAll(diff)
                        }
                    }
                    for (buffer in activeCoverageBuffers) {
                        buffer.recordHints(diff, config.maxCoverageBufferIds)
                    }
                }
            }
        }
        signalWake()
    }

    private fun onSameGenerationRediscovered(
        generation: LiveObservationGeneration,
        candidateAgentIds: Set<AgentId>,
        observedAtMs: Long,
    ) {
        synchronized(stateLock) {
            currentGeneration = generation
            fullRediscoveryNeeded = true
            pendingRediscoveryCandidates = candidateAgentIds
            pendingRediscoveryObservedAtMs = observedAtMs
            pendingHintIds.clear()
            for (buffer in activeCoverageBuffers) {
                buffer.markOverflowed()
            }
        }
        signalWake()
    }

    private fun onReplacementBaselineReady(
        generation: LiveObservationGeneration,
        baseline: CloudLiveReplacementBaseline,
    ) {
        synchronized(stateLock) {
            currentGeneration = generation
            lastKnownRetainedIds = emptySet()
            pendingHintIds.clear()
            pendingUnconfirmedIds.clear()
            fullRediscoveryNeeded = false
            pendingRediscoveryCandidates = null
            pendingRediscoveryObservedAtMs = null
            pendingReplacementBaseline = baseline
            lastDeliveredPause = null
            for (subscription in ownerSubscriptions.values) {
                subscription.confirmedGeneration = null
                subscription.confirmedActive.clear()
            }
            for (buffer in activeCoverageBuffers) {
                buffer.markGenerationInvalidated()
            }
        }
        signalWake()
    }

    private fun onObservationCircuitBreakerOpened(generation: LiveObservationGeneration) {
        synchronized(stateLock) {
            if (currentGeneration == generation) {
                lastKnownRetainedIds = emptySet()
                pendingHintIds.clear()
                pendingRediscoveryCandidates = null
            }
            for (buffer in activeCoverageBuffers) {
                if (buffer.generation == generation) {
                    buffer.markGenerationInvalidated()
                }
            }
        }
        signalWake()
    }

    private fun onObservationDisrupted() {
        synchronized(stateLock) {
            lastKnownRetainedIds = emptySet()
            pendingHintIds.clear()
            pendingRediscoveryCandidates = null
            for (buffer in activeCoverageBuffers) {
                buffer.markGenerationInvalidated()
            }
        }
        signalWake()
    }

    private suspend fun runReaderLoop(childScope: CoroutineScope) {
        val statusObserverJob = childScope.launch(
            CoroutineName("cloud-live-change-reader-status"),
            start = CoroutineStart.UNDISPATCHED,
        ) {
            gate.observationStatus.collect { status ->
                synchronized(stateLock) {
                    when (status) {
                        CloudLiveObservationStatus.GateClosed,
                        is CloudLiveObservationStatus.AwaitingCompleteDiscovery,
                        is CloudLiveObservationStatus.CircuitBreakerOpen,
                        -> {
                            for (buffer in activeCoverageBuffers) {
                                buffer.markGenerationInvalidated()
                            }
                        }
                        is CloudLiveObservationStatus.Active -> {
                            val gen = status.generation
                            if (currentGeneration != gen) {
                                val replacement = gate.currentReplacementBaseline(gen)
                                currentGeneration = gen
                                lastKnownRetainedIds = emptySet()
                                pendingHintIds.clear()
                                pendingUnconfirmedIds.clear()
                                if (replacement != null && gen.baselineMode == LiveBaselineMode.Replace) {
                                    pendingReplacementBaseline = replacement
                                } else {
                                    fullRediscoveryNeeded = true
                                }
                                for (subscription in ownerSubscriptions.values) {
                                    subscription.confirmedGeneration = null
                                    subscription.confirmedActive.clear()
                                }
                                for (buffer in activeCoverageBuffers) {
                                    buffer.markGenerationInvalidated()
                                }
                            }
                        }
                    }
                }
                signalWake()
            }
        }
        try {
            var retryBackoffMs = config.initialRetryBackoffMs
            while (currentCoroutineContext().isActive && !closed.get()) {
                wakeChannel.receiveCatching().getOrNull() ?: break
                currentCoroutineContext().ensureActive()
                val succeeded = try {
                    processPendingWork()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (closed.get()) return
                    serverLogger.warn(failure) {
                        "LiveChangeReader processing failed; retaining pending work and backing off ${retryBackoffMs}ms."
                    }
                    false
                }
                if (succeeded) {
                    retryBackoffMs = config.initialRetryBackoffMs
                } else if (!closed.get()) {
                    delay(retryBackoffMs)
                    retryBackoffMs = (retryBackoffMs * 2L).coerceAtMost(config.maxRetryBackoffMs)
                    signalWake()
                }
            }
        } finally {
            statusObserverJob.cancel()
        }
    }

    private suspend fun processPendingWork(): Boolean {
        when (val status = gate.observationStatus.value) {
            CloudLiveObservationStatus.GateClosed -> {
                deliverPauseIfChanged(LiveObservationPauseReason.GateClosed)
                return true
            }
            is CloudLiveObservationStatus.AwaitingCompleteDiscovery -> {
                deliverPauseIfChanged(LiveObservationPauseReason.AwaitingCompleteDiscovery(status.generation))
                return true
            }
            is CloudLiveObservationStatus.CircuitBreakerOpen -> {
                deliverPauseIfChanged(
                    LiveObservationPauseReason.CircuitBreakerOpen(
                        generation = status.generation,
                        candidateCount = status.candidateCount,
                        limit = status.limit,
                        observedAtMs = status.observedAtMs,
                    ),
                )
                return true
            }
            is CloudLiveObservationStatus.Active -> {
                val generation = status.generation
                val replacement = synchronized(stateLock) {
                    lastDeliveredPause = null
                    val pending = pendingReplacementBaseline
                    if (pending != null && pending.runId == generation.runId) {
                        pendingReplacementBaseline = null
                        pending
                    } else {
                        null
                    }
                }
                if (replacement != null) {
                    return try {
                        deliverReplacementBaseline(generation, replacement)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        synchronized(stateLock) {
                            if (currentGeneration == generation && pendingReplacementBaseline == null) {
                                pendingReplacementBaseline = replacement
                            }
                        }
                        throw failure
                    }
                }
                val work = synchronized(stateLock) {
                    if (ownerSubscriptions.isEmpty()) {
                        pendingHintIds.clear()
                        pendingRediscoveryCandidates = null
                        fullRediscoveryNeeded = false
                        return@synchronized null
                    }
                    val rediscover = fullRediscoveryNeeded
                    val rediscoverIds = pendingRediscoveryCandidates
                    val rediscoverObservedAt = pendingRediscoveryObservedAtMs
                    val hints = if (rediscover) emptySet() else pendingHintIds.toSet()
                    val unconfirmed = pendingUnconfirmedIds.toSet()
                    fullRediscoveryNeeded = false
                    pendingRediscoveryCandidates = null
                    pendingRediscoveryObservedAtMs = null
                    pendingHintIds.clear()
                    PendingWork(
                        rediscover = rediscover,
                        rediscoveryCandidates = rediscoverIds,
                        rediscoveryObservedAtMs = rediscoverObservedAt,
                        hintIds = hints,
                        unconfirmedIds = unconfirmed,
                    )
                } ?: return true

                if (!work.rediscover && work.hintIds.isEmpty() && work.unconfirmedIds.isEmpty()) {
                    return true
                }
                return try {
                    executeLiveInspectionBatch(generation, work)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    synchronized(stateLock) {
                        if (currentGeneration == generation) {
                            fullRediscoveryNeeded = true
                        }
                    }
                    throw failure
                }
            }
        }
    }

    private suspend fun deliverReplacementBaseline(
        generation: LiveObservationGeneration,
        baseline: CloudLiveReplacementBaseline,
    ): Boolean {
        val subscribers = snapshotSubscribers()
        if (subscribers.isEmpty()) return true
        val byOwnerActive = LinkedHashMap<ProjectionOwner, MutableList<LiveActiveEntryCandidate>>()
        val byOwnerIdle = LinkedHashMap<ProjectionOwner, MutableMap<AgentId, TurnClock>>()
        val byOwnerRefresh = LinkedHashMap<ProjectionOwner, MutableList<LiveRefreshPgCandidate>>()
        val allBaselineIds = baseline.entries.keys.sortedBy { it.value }
        for (batch in allBaselineIds.chunked(config.batchSize)) {
            currentCoroutineContext().ensureActive()
            if (!isGenerationActive(generation)) return true
            val batchSet = LinkedHashSet(batch)
            val pgLookups = pgBindingReader.readTurnBindings(batchSet)
            if (!isGenerationActive(generation)) return true
            for (agentId in batch) {
                val verified = baseline.entries[agentId] ?: continue
                val lookup = pgLookups[agentId] ?: continue
                val fact = (lookup as? LivePgTurnLookup.Present)?.fact ?: continue
                val owner = fact.owner
                if (owner !in subscribers) continue
                when (val state = verified.state) {
                    is LiveTurnState.Active -> {
                        if (fact.committedTurnClock == state.turnClock) {
                            byOwnerActive.getOrPut(owner) { mutableListOf() }.add(
                                LiveActiveEntryCandidate(
                                    identity = fact.identity,
                                    state = state,
                                    previousActive = null,
                                    observedAtMs = baseline.observedAtMs,
                                ),
                            )
                        } else {
                            byOwnerRefresh.getOrPut(owner) { mutableListOf() }.add(
                                LiveRefreshPgCandidate(
                                    agentId = agentId,
                                    identity = fact.identity,
                                    reason = LiveRefreshPgReason.RedisAheadOfPg,
                                    observedAtMs = baseline.observedAtMs,
                                ),
                            )
                        }
                    }
                    is LiveTurnState.Idle -> {
                        if (!fact.turnOpen && !fact.cancellingHandoffPending && fact.committedTurnClock == state.turnClock) {
                            byOwnerIdle.getOrPut(owner) { LinkedHashMap() }[agentId] = state.turnClock
                        }
                    }
                }
            }
        }
        if (!isGenerationActive(generation)) return true
        var allDelivered = true
        for ((owner, sink) in subscribers) {
            currentCoroutineContext().ensureActive()
            val signal = LiveOwnerSignal.GenerationReplaced(
                generation = generation,
                observedAtMs = baseline.observedAtMs,
                activeCandidates = byOwnerActive[owner]?.toList().orEmpty(),
                verifiedIdleClocks = byOwnerIdle[owner]?.toMap().orEmpty(),
                refreshPgCandidates = byOwnerRefresh[owner]?.toList().orEmpty(),
                baselineMode = LiveBaselineMode.Replace,
            )
            if (!deliverToOwnerBestEffort(owner, sink, signal)) {
                allDelivered = false
            }
        }
        if (!allDelivered) {
            synchronized(stateLock) {
                if (currentGeneration == generation && pendingReplacementBaseline == null) {
                    pendingReplacementBaseline = baseline
                }
            }
        }
        return allDelivered
    }

    private suspend fun executeLiveInspectionBatch(
        generation: LiveObservationGeneration,
        work: PendingWork,
    ): Boolean {
        val candidateIds = LinkedHashSet<AgentId>()
        var maxObservedAtMs = work.rediscoveryObservedAtMs ?: 0L
        if (work.rediscover) {
            val discovered = work.rediscoveryCandidates ?: when (
                val result = turnStore.listRetainedTurnCandidates(config.maxRetainedCandidates)
            ) {
                is LiveRetainedCandidatesResult.Complete -> {
                    if (result.observedAtMs > maxObservedAtMs) maxObservedAtMs = result.observedAtMs
                    result.agentIds
                }
                is LiveRetainedCandidatesResult.CircuitBreakerTripped -> {
                    gate.reportObservationCircuitBreaker(
                        generation = generation,
                        candidateCount = result.candidateCount,
                        limit = result.limit,
                        observedAtMs = result.observedAtMs,
                    )
                    return true
                }
                is LiveRetainedCandidatesResult.Corrupted -> {
                    gate.reportCompanionCorruption(result.reason)
                    return true
                }
            }
            synchronized(stateLock) {
                if (currentGeneration == generation) {
                    lastKnownRetainedIds = discovered
                }
                for (sub in ownerSubscriptions.values) {
                    if (sub.confirmedGeneration == generation) {
                        candidateIds.addAll(sub.confirmedActive.keys)
                    }
                }
            }
            candidateIds.addAll(discovered)
        }
        candidateIds.addAll(work.hintIds)
        candidateIds.addAll(work.unconfirmedIds)
        if (candidateIds.isEmpty()) return true

        val subscribers = snapshotSubscribers()
        if (subscribers.isEmpty()) return true

        val pureUpdatesByOwner = LinkedHashMap<ProjectionOwner, MutableList<LiveOwnerSignal.PureLiveUpdate>>()
        val entriesByOwner = LinkedHashMap<ProjectionOwner, MutableList<LiveActiveEntryCandidate>>()
        val terminationsByOwner = LinkedHashMap<ProjectionOwner, MutableList<LiveTerminationCandidate>>()
        val refreshByOwner = LinkedHashMap<ProjectionOwner, MutableList<LiveRefreshPgCandidate>>()
        val unconfirmedByOwner = LinkedHashMap<ProjectionOwner, MutableSet<AgentId>>()
        val conflictsByOwner = LinkedHashMap<ProjectionOwner, LiveObservationPauseReason.VersionConflictRebuildRequired>()
        val nextUnconfirmed = LinkedHashSet<AgentId>()
        val resolvedIds = LinkedHashSet<AgentId>()

        val sortedIds = candidateIds.sortedBy { it.value }
        for (batch in sortedIds.chunked(config.batchSize)) {
            currentCoroutineContext().ensureActive()
            if (!isGenerationActive(generation)) return true
            val batchSet = LinkedHashSet(batch)
            val obsMap = turnStore.inspectLiveTurnObservations(batch)
            val pgMap = pgBindingReader.readTurnBindings(batchSet)
            if (!isGenerationActive(generation)) return true

            for (agentId in batch) {
                val snapshot = obsMap[agentId]
                val pgLookup = pgMap[agentId]
                if (snapshot == null || pgLookup == null) {
                    nextUnconfirmed.add(agentId)
                    continue
                }
                if (snapshot.observedAtMs > maxObservedAtMs) {
                    maxObservedAtMs = snapshot.observedAtMs
                }
                val check = snapshot.companionCheck
                if (check is LiveTurnCompanionCheck.Corrupted) {
                    gate.reportCompanionCorruption(check.reason, agentId)
                    return true
                }
                when (pgLookup) {
                    LivePgTurnLookup.PhysicallyAbsent -> {
                        val priorOwnerEntry = findConfirmedActiveEntry(generation, agentId)
                        if (priorOwnerEntry != null) {
                            val (owner, prior) = priorOwnerEntry
                            refreshByOwner.getOrPut(owner) { mutableListOf() }.add(
                                LiveRefreshPgCandidate(
                                    agentId = agentId,
                                    identity = prior.identity,
                                    reason = LiveRefreshPgReason.PhysicallyAbsentInPg,
                                    observedAtMs = snapshot.observedAtMs,
                                ),
                            )
                        }
                        resolvedIds.add(agentId)
                    }
                    LivePgTurnLookup.OwnerDeletingOrUnavailable -> {
                        nextUnconfirmed.add(agentId)
                        findConfirmedActiveEntry(generation, agentId)?.first?.let { owner ->
                            unconfirmedByOwner.getOrPut(owner) { LinkedHashSet() }.add(agentId)
                        }
                    }
                    is LivePgTurnLookup.Present -> {
                        val fact = pgLookup.fact
                        val owner = fact.owner
                        if (owner !in subscribers) {
                            resolvedIds.add(agentId)
                            continue
                        }
                        val priorEntry = confirmedActiveEntryFor(owner, generation, agentId)
                        val priorActive = priorEntry?.state as? LiveTurnState.Active
                        val resolution = resolveCandidateWithStandaloneConfirm(
                            agentId = agentId,
                            pg = fact.committedTurn,
                            snapshot = snapshot,
                            previousConfirmed = priorActive?.version,
                        )
                        when (resolution) {
                            is ResolvedCandidate.Corrupted -> {
                                gate.reportCompanionCorruption(resolution.reason, agentId)
                                return true
                            }
                            is ResolvedCandidate.Active -> {
                                resolvedIds.add(agentId)
                                classifyActiveCandidate(
                                    generation = generation,
                                    fact = fact,
                                    freshActive = resolution.state,
                                    priorEntry = priorEntry,
                                    observedAtMs = snapshot.observedAtMs,
                                    pureUpdatesByOwner = pureUpdatesByOwner,
                                    entriesByOwner = entriesByOwner,
                                    conflictsByOwner = conflictsByOwner,
                                )
                            }
                            ResolvedCandidate.ProvenTerminalIdle -> {
                                resolvedIds.add(agentId)
                                if (priorActive != null) {
                                    terminationsByOwner.getOrPut(owner) { mutableListOf() }.add(
                                        LiveTerminationCandidate(
                                            identity = fact.identity,
                                            previousActive = priorActive,
                                            verifiedTurnClock = fact.committedTurnClock,
                                            observedAtMs = snapshot.observedAtMs,
                                        ),
                                    )
                                }
                            }
                            ResolvedCandidate.RefreshPg -> {
                                nextUnconfirmed.add(agentId)
                                refreshByOwner.getOrPut(owner) { mutableListOf() }.add(
                                    LiveRefreshPgCandidate(
                                        agentId = agentId,
                                        identity = fact.identity,
                                        reason = LiveRefreshPgReason.RedisAheadOfPg,
                                        observedAtMs = snapshot.observedAtMs,
                                    ),
                                )
                                unconfirmedByOwner.getOrPut(owner) { LinkedHashSet() }.add(agentId)
                            }
                            ResolvedCandidate.Unconfirmed -> {
                                nextUnconfirmed.add(agentId)
                                unconfirmedByOwner.getOrPut(owner) { LinkedHashSet() }.add(agentId)
                            }
                        }
                    }
                }
            }
        }

        if (!isGenerationActive(generation)) return true
        synchronized(stateLock) {
            if (currentGeneration == generation) {
                pendingUnconfirmedIds.removeAll(resolvedIds)
                pendingUnconfirmedIds.addAll(nextUnconfirmed)
            }
        }

        for ((owner, sink) in subscribers) {
            currentCoroutineContext().ensureActive()
            val conflict = conflictsByOwner[owner]
            if (conflict != null) {
                deliverToOwnerBestEffort(owner, sink, LiveOwnerSignal.ObservationPaused(conflict))
                continue
            }
            val pureUpdates = pureUpdatesByOwner[owner]
            if (pureUpdates != null) {
                for (update in pureUpdates) {
                    val delivered = deliverToOwnerBestEffort(owner, sink, update)
                    if (delivered) {
                        advanceConfirmedActiveEntryIfMatching(owner, generation, update.previous, update.current)
                    } else {
                        requeueUnconfirmed(generation, setOf(update.current.identity.agentId))
                    }
                }
            }
            val entries = entriesByOwner[owner]?.toList().orEmpty()
            val terminations = terminationsByOwner[owner]?.toList().orEmpty()
            val refreshes = refreshByOwner[owner]?.toList().orEmpty()
            val unconfirmed = unconfirmedByOwner[owner]?.toSet().orEmpty()
            val barrier = LiveOwnerSignal.RrBarrierRequired(
                generation = generation,
                baselineMode = LiveBaselineMode.Merge,
                entries = entries,
                terminations = terminations,
                refreshPgCandidates = refreshes,
                unconfirmedAgentIds = unconfirmed,
                observedAtMs = maxObservedAtMs,
            )
            if (!barrier.isEmpty) {
                if (!deliverToOwnerBestEffort(owner, sink, barrier)) {
                    val failedIds = buildSet {
                        for (entry in entries) add(entry.agentId)
                        for (term in terminations) add(term.agentId)
                        for (refresh in refreshes) add(refresh.agentId)
                    }
                    requeueUnconfirmed(generation, failedIds)
                }
            }
        }
        return true
    }

    private fun classifyActiveCandidate(
        generation: LiveObservationGeneration,
        fact: LivePgTurnFact,
        freshActive: LiveTurnState.Active,
        priorEntry: IdentifiedLiveTurnState?,
        observedAtMs: Long,
        pureUpdatesByOwner: MutableMap<ProjectionOwner, MutableList<LiveOwnerSignal.PureLiveUpdate>>,
        entriesByOwner: MutableMap<ProjectionOwner, MutableList<LiveActiveEntryCandidate>>,
        conflictsByOwner: MutableMap<ProjectionOwner, LiveObservationPauseReason.VersionConflictRebuildRequired>,
    ) {
        val owner = fact.owner
        val priorActive = priorEntry?.state as? LiveTurnState.Active
        if (priorEntry == null || priorActive == null) {
            entriesByOwner.getOrPut(owner) { mutableListOf() }.add(
                LiveActiveEntryCandidate(
                    identity = fact.identity,
                    state = freshActive,
                    previousActive = null,
                    observedAtMs = observedAtMs,
                ),
            )
            return
        }
        if (priorEntry.identity != fact.identity) {
            conflictsByOwner[owner] = LiveObservationPauseReason.VersionConflictRebuildRequired(
                generation = generation,
                agentId = fact.agentId,
                version = freshActive.version,
            )
            return
        }
        when (val merged = mergeLiveTurnState(priorActive, freshActive)) {
            is LiveTurnMergeResult.RebuildRequired -> {
                conflictsByOwner[owner] = LiveObservationPauseReason.VersionConflictRebuildRequired(
                    generation = generation,
                    agentId = fact.agentId,
                    version = merged.version,
                )
            }
            is LiveTurnMergeResult.Accepted -> {
                val winning = merged.state as? LiveTurnState.Active ?: return
                if (winning == priorActive) return
                if (winning.turnClock == priorActive.turnClock) {
                    // Pure Live Fast Path: already in ActiveSet, same turnClock, non-terminal Active change.
                    pureUpdatesByOwner.getOrPut(owner) { mutableListOf() }.add(
                        LiveOwnerSignal.PureLiveUpdate(
                            generation = generation,
                            previous = priorEntry,
                            current = IdentifiedLiveTurnState(fact.identity, winning),
                            observedAtMs = observedAtMs,
                        ),
                    )
                } else {
                    // Successor turnClock requires RR catch-up to publish new Active atomically without fake Idle.
                    entriesByOwner.getOrPut(owner) { mutableListOf() }.add(
                        LiveActiveEntryCandidate(
                            identity = fact.identity,
                            state = winning,
                            previousActive = priorActive,
                            observedAtMs = observedAtMs,
                        ),
                    )
                }
            }
        }
    }

    private suspend fun verifyCandidatesForOwner(
        owner: ProjectionOwner,
        generation: LiveObservationGeneration,
        candidateIds: Set<AgentId>,
        activeById: MutableMap<AgentId, IdentifiedLiveTurnState>,
        idleClocksById: MutableMap<AgentId, TurnClock>,
        unconfirmedIds: MutableSet<AgentId>,
    ): OwnerEvalStep {
        if (candidateIds.isEmpty()) return OwnerEvalStep.Completed(0L)
        var maxObservedAtMs = 0L
        val sorted = candidateIds.sortedBy { it.value }
        for (batch in sorted.chunked(config.batchSize)) {
            currentCoroutineContext().ensureActive()
            if (!isGenerationActive(generation)) return OwnerEvalStep.GenerationInvalidated
            val batchSet = LinkedHashSet(batch)
            val obsMap = turnStore.inspectLiveTurnObservations(batch)
            val pgMap = pgBindingReader.readTurnBindings(batchSet)
            if (!isGenerationActive(generation)) return OwnerEvalStep.GenerationInvalidated

            for (agentId in batch) {
                val snapshot = obsMap[agentId]
                val pgLookup = pgMap[agentId]
                if (snapshot == null || pgLookup == null) {
                    if (agentId in activeById || agentId in unconfirmedIds) {
                        unconfirmedIds.add(agentId)
                    }
                    continue
                }
                if (snapshot.observedAtMs > maxObservedAtMs) {
                    maxObservedAtMs = snapshot.observedAtMs
                }
                val check = snapshot.companionCheck
                if (check is LiveTurnCompanionCheck.Corrupted) {
                    gate.reportCompanionCorruption(check.reason, agentId)
                    return OwnerEvalStep.CorruptionReported(check.reason)
                }
                when (pgLookup) {
                    LivePgTurnLookup.PhysicallyAbsent -> {
                        activeById.remove(agentId)
                        idleClocksById.remove(agentId)
                        unconfirmedIds.remove(agentId)
                    }
                    LivePgTurnLookup.OwnerDeletingOrUnavailable -> {
                        if (agentId in activeById || agentId in unconfirmedIds) {
                            unconfirmedIds.add(agentId)
                        }
                    }
                    is LivePgTurnLookup.Present -> {
                        val fact = pgLookup.fact
                        if (fact.owner != owner) continue
                        val previousActive = activeById[agentId]?.state as? LiveTurnState.Active
                        when (
                            val resolved = resolveCandidateWithStandaloneConfirm(
                                agentId = agentId,
                                pg = fact.committedTurn,
                                snapshot = snapshot,
                                previousConfirmed = previousActive?.version,
                            )
                        ) {
                            is ResolvedCandidate.Corrupted -> {
                                gate.reportCompanionCorruption(resolved.reason, agentId)
                                return OwnerEvalStep.CorruptionReported(resolved.reason)
                            }
                            is ResolvedCandidate.Active -> {
                                activeById[agentId] = IdentifiedLiveTurnState(fact.identity, resolved.state)
                                idleClocksById.remove(agentId)
                                unconfirmedIds.remove(agentId)
                            }
                            ResolvedCandidate.ProvenTerminalIdle -> {
                                activeById.remove(agentId)
                                idleClocksById[agentId] = fact.committedTurnClock
                                unconfirmedIds.remove(agentId)
                            }
                            ResolvedCandidate.RefreshPg,
                            ResolvedCandidate.Unconfirmed,
                            -> {
                                idleClocksById.remove(agentId)
                                unconfirmedIds.add(agentId)
                            }
                        }
                    }
                }
            }
        }
        return OwnerEvalStep.Completed(maxObservedAtMs)
    }

    private suspend fun resolveCandidateWithStandaloneConfirm(
        agentId: AgentId,
        pg: CommittedPgTurn,
        snapshot: LiveTurnObservationSnapshot,
        previousConfirmed: LiveTurnVersion?,
    ): ResolvedCandidate = when (val resolved = snapshot.resolveWith(pg, previousConfirmed)) {
        is LiveTurnResolution.Corrupted -> ResolvedCandidate.Corrupted(resolved.reason)
        is LiveTurnResolution.ConfirmIssuedRequired -> {
            when (
                val confirmed = turnStore.confirmLiveTurnIssued(
                    agentId = agentId,
                    pg = pg,
                    previousConfirmed = previousConfirmed,
                )
            ) {
                is LiveTurnConfirmResult.Confirmed -> ResolvedCandidate.Active(confirmed.liveState)
                is LiveTurnConfirmResult.AlreadyIssued -> ResolvedCandidate.Active(confirmed.liveState)
                is LiveTurnConfirmResult.Corrupted -> ResolvedCandidate.Corrupted(confirmed.reason)
                LiveTurnConfirmResult.NotFound,
                is LiveTurnConfirmResult.Rejected,
                -> ResolvedCandidate.Unconfirmed
            }
        }
        is LiveTurnResolution.Resolved -> when (val state = resolved.state) {
            is LiveTurnState.Active -> ResolvedCandidate.Active(state)
            is LiveTurnState.Idle -> {
                if (!pg.turnOpen && !pg.cancellingHandoffPending && snapshot.isCleanlyAbsentForRecovery()) {
                    ResolvedCandidate.ProvenTerminalIdle
                } else {
                    ResolvedCandidate.Unconfirmed
                }
            }
        }
        LiveTurnResolution.RefreshPgRequired -> ResolvedCandidate.RefreshPg
        is LiveTurnResolution.ProvisionalPending,
        is LiveTurnResolution.RecoveryRequired,
        LiveTurnResolution.FallbackRequired,
        -> ResolvedCandidate.Unconfirmed
    }

    private fun checkCoverageGenerationIntact(
        generation: LiveObservationGeneration,
        buffer: OwnerCoverageBuffer,
    ): OwnerInitialLiveCoverageResult<Nothing>? {
        val status = gate.observationStatus.value
        if (status !is CloudLiveObservationStatus.Active || status.generation != generation) {
            return OwnerInitialLiveCoverageResult.ObservationUnavailable(status)
        }
        val bufferFailure = synchronized(stateLock) {
            when {
                buffer.generationInvalidated -> InitialLiveCoverageRebuildReason.GenerationChangedOrClosed
                buffer.overflowed -> InitialLiveCoverageRebuildReason.CutBufferOverflowed
                else -> null
            }
        }
        return bufferFailure?.let { OwnerInitialLiveCoverageResult.RebuildRequired(it) }
    }

    private suspend fun deliverPauseIfChanged(reason: LiveObservationPauseReason) {
        val shouldDeliver = synchronized(stateLock) {
            if (lastDeliveredPause == reason) {
                false
            } else {
                lastDeliveredPause = reason
                true
            }
        }
        if (!shouldDeliver) return
        val subscribers = snapshotSubscribers()
        val signal = LiveOwnerSignal.ObservationPaused(reason)
        for ((owner, sink) in subscribers) {
            currentCoroutineContext().ensureActive()
            deliverToOwnerBestEffort(owner, sink, signal)
        }
    }

    private suspend fun deliverToOwnerBestEffort(
        owner: ProjectionOwner,
        sink: LiveOwnerSignalSink,
        signal: LiveOwnerSignal,
    ): Boolean = try {
        sink.onSignal(owner, signal)
        true
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        serverLogger.warn(failure) {
            "LiveChangeReader failed to deliver ${signal::class.simpleName} to owner=$owner."
        }
        false
    }

    private fun isGenerationActive(generation: LiveObservationGeneration): Boolean {
        val status = gate.observationStatus.value
        return status is CloudLiveObservationStatus.Active && status.generation == generation
    }

    private fun snapshotSubscribers(): Map<ProjectionOwner, LiveOwnerSignalSink> = synchronized(stateLock) {
        buildMap(ownerSubscriptions.size) {
            for ((owner, state) in ownerSubscriptions) {
                put(owner, state.sink)
            }
        }
    }

    private fun confirmedActiveEntryFor(
        owner: ProjectionOwner,
        generation: LiveObservationGeneration,
        agentId: AgentId,
    ): IdentifiedLiveTurnState? = synchronized(stateLock) {
        val sub = ownerSubscriptions[owner] ?: return@synchronized null
        if (sub.confirmedGeneration != generation) return@synchronized null
        sub.confirmedActive[agentId]
    }

    private fun findConfirmedActiveEntry(
        generation: LiveObservationGeneration,
        agentId: AgentId,
    ): Pair<ProjectionOwner, IdentifiedLiveTurnState>? = synchronized(stateLock) {
        for ((owner, sub) in ownerSubscriptions) {
            if (sub.confirmedGeneration != generation) continue
            val entry = sub.confirmedActive[agentId]
            if (entry != null) return@synchronized owner to entry
        }
        null
    }

    private fun advanceConfirmedActiveEntryIfMatching(
        owner: ProjectionOwner,
        generation: LiveObservationGeneration,
        expectedPrevious: IdentifiedLiveTurnState,
        next: IdentifiedLiveTurnState,
    ) {
        synchronized(stateLock) {
            val sub = ownerSubscriptions[owner] ?: return
            if (sub.confirmedGeneration != generation) return
            val current = sub.confirmedActive[expectedPrevious.identity.agentId]
            if (current == expectedPrevious) {
                sub.confirmedActive[next.identity.agentId] = next
            }
        }
    }

    private fun requeueUnconfirmed(
        generation: LiveObservationGeneration,
        agentIds: Set<AgentId>,
    ) {
        if (agentIds.isEmpty()) return
        synchronized(stateLock) {
            if (currentGeneration == generation) {
                pendingUnconfirmedIds.addAll(agentIds)
            }
        }
        signalWake()
    }

    private fun collectDisappearedActiveIdsLocked(
        generation: LiveObservationGeneration,
        retainedIds: Set<AgentId>,
    ): Set<AgentId> {
        val disappeared = LinkedHashSet<AgentId>()
        for (sub in ownerSubscriptions.values) {
            if (sub.confirmedGeneration != generation) continue
            for (agentId in sub.confirmedActive.keys) {
                if (agentId !in retainedIds) {
                    disappeared.add(agentId)
                }
            }
        }
        return disappeared
    }

    private fun signalWake() {
        wakeChannel.trySend(Unit)
    }
}

private class OwnerSubscriptionState(
    val sink: LiveOwnerSignalSink,
    var confirmedGeneration: LiveObservationGeneration? = null,
    val confirmedActive: LinkedHashMap<AgentId, IdentifiedLiveTurnState> = LinkedHashMap(),
)

private class OwnerCoverageBuffer(
    val generation: LiveObservationGeneration,
) {
    private val hintedIds = LinkedHashSet<AgentId>()
    var overflowed: Boolean = false
        private set
    var generationInvalidated: Boolean = false
        private set

    fun recordHints(agentIds: Set<AgentId>, maxSize: Int) {
        if (overflowed || generationInvalidated) return
        if (hintedIds.size + agentIds.size > maxSize) {
            overflowed = true
            hintedIds.clear()
            return
        }
        hintedIds.addAll(agentIds)
    }

    fun markOverflowed() {
        overflowed = true
        hintedIds.clear()
    }

    fun markGenerationInvalidated() {
        generationInvalidated = true
        hintedIds.clear()
    }

    fun drainHints(): Set<AgentId>? {
        if (overflowed) return null
        if (hintedIds.isEmpty()) return emptySet()
        val drained = LinkedHashSet(hintedIds)
        hintedIds.clear()
        return drained
    }

    fun hasPendingHintsOrOverflow(): Boolean = overflowed || hintedIds.isNotEmpty()
}

private data class PendingWork(
    val rediscover: Boolean,
    val rediscoveryCandidates: Set<AgentId>?,
    val rediscoveryObservedAtMs: Long?,
    val hintIds: Set<AgentId>,
    val unconfirmedIds: Set<AgentId>,
)

private sealed interface OwnerEvalStep {
    data class Completed(val maxObservedAtMs: Long) : OwnerEvalStep
    data object GenerationInvalidated : OwnerEvalStep
    data class CorruptionReported(val reason: LiveTurnCompanionCorruption) : OwnerEvalStep
}

private sealed interface ResolvedCandidate {
    data class Active(val state: LiveTurnState.Active) : ResolvedCandidate
    data object ProvenTerminalIdle : ResolvedCandidate
    data object RefreshPg : ResolvedCandidate
    data object Unconfirmed : ResolvedCandidate
    data class Corrupted(val reason: LiveTurnCompanionCorruption) : ResolvedCandidate
}

private fun isActiveAlignedToSnapshot(
    identity: AgentIdentity,
    active: LiveTurnState.Active,
    aligned: PersonalAlignedAgentSnapshot,
): Boolean {
    if (aligned.identity != identity || aligned.committedTurnClock != active.turnClock) return false
    val cancelling = active.phase is LiveTurnPhase.Cancelling
    if (aligned.cancellingHandoffPending && !cancelling) return false
    if (!cancelling && !aligned.turnOpen) return false
    return true
}
