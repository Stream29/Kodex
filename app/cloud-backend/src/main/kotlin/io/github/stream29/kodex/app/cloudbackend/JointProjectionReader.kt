package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentsession.postgres.PersonalAlignedAgentSnapshot
import io.github.stream29.kodex.agentsession.postgres.PersonalDurableAggregateReader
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
import io.github.stream29.kodex.agentturn.contract.applyLiveTurnBaseline
import io.github.stream29.kodex.agentturn.contract.mergeLiveTurnState
import io.github.stream29.kodex.agentturn.contract.resolveWith
import io.github.stream29.kodex.agentturn.redis.LiveDiscoveryMaxBatchSize
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjectionLane
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjectionMergeResult
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentRead
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkBounds
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermarkRange
import io.github.stream29.kodex.app.sessioncatalog.contract.CommittedPersonalChangeEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedAgentChange
import io.github.stream29.kodex.app.sessioncatalog.contract.FoldedPersonalChangeBatch
import io.github.stream29.kodex.app.sessioncatalog.contract.IdentifiedLiveTurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionChange
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionJournalLimits
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionScope
import io.github.stream29.kodex.app.sessioncatalog.contract.composeAgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.mergeDurable
import io.github.stream29.kodex.app.sessioncatalog.contract.mergeLive
import io.github.stream29.kodex.app.sessioncatalog.contract.owner
import io.github.stream29.kodex.identity.UserContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal const val DefaultJointMaxAlignmentRounds: Int = 3

/** Validated bounded limits for [JointProjectionReader] (§2.6, §3.3). */
internal data class JointProjectionReaderConfig(
    val liveBatchSize: Int = LiveDiscoveryMaxBatchSize,
    val maxAlignmentRounds: Int = DefaultJointMaxAlignmentRounds,
    val maxEntriesPerLane: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_LANE,
    val maxTotalEntries: Int = ProjectionJournalLimits.MAX_RETAINED_BATCHES_PER_OWNER,
) {
    init {
        require(liveBatchSize in 1..LiveDiscoveryMaxBatchSize) {
            "liveBatchSize must be in 1..$LiveDiscoveryMaxBatchSize, got $liveBatchSize."
        }
        require(maxAlignmentRounds > 0) {
            "maxAlignmentRounds must be positive, got $maxAlignmentRounds."
        }
        require(maxEntriesPerLane > 0) {
            "maxEntriesPerLane must be positive, got $maxEntriesPerLane."
        }
        require(maxTotalEntries >= maxEntriesPerLane) {
            "maxTotalEntries ($maxTotalEntries) must be >= maxEntriesPerLane ($maxEntriesPerLane)."
        }
    }
}

/**
 * Complete `(D, L)` entry in an owner's canonical `ActiveSet` (§3.3, §4.2, §5.1).
 *
 * Always pairs an `H`-aligned [DurableAgentState] (`D`) with its confirmed [LiveTurnState.Active]
 * (`L`) and latest PG [committedTurnClock] proof at [alignedWatermark]. [liveAlignedToCommittedTurn]
 * is `true` iff [live] is verified aligned to PG's committed turn/handoff state at [alignedWatermark]
 * and not pending confirmation — a strict precondition for the Pure Live fast path.
 */
internal data class JointActiveAgent(
    val projection: AgentProjection,
    val committedTurnClock: TurnClock,
    val alignedWatermark: AgentWatermark,
    val liveAlignedToCommittedTurn: Boolean,
) {
    init {
        val active = requireNotNull(projection.live as? LiveTurnState.Active) {
            "JointActiveAgent for ${projection.identity.agentId} requires LiveTurnState.Active, got ${projection.live}."
        }
        if (liveAlignedToCommittedTurn) {
            require(active.turnClock == committedTurnClock) {
                "Aligned JointActiveAgent for ${projection.identity.agentId} requires live.turnClock " +
                    "(${active.turnClock}) == committedTurnClock ($committedTurnClock)."
            }
        } else {
            require(committedTurnClock.value >= active.turnClock.value) {
                "JointActiveAgent for ${projection.identity.agentId} cannot have committedTurnClock " +
                    "($committedTurnClock) behind active.turnClock (${active.turnClock})."
            }
        }
    }

    val identity: AgentIdentity
        get() = projection.identity

    val agentId: AgentId
        get() = projection.identity.agentId

    val durable: DurableAgentState
        get() = projection.durable

    val live: LiveTurnState.Active
        get() = projection.live as LiveTurnState.Active

    val identifiedLive: IdentifiedLiveTurnState
        get() = IdentifiedLiveTurnState(identity = identity, state = live)

    val agentRead: AgentRead
        get() = AgentRead(durable = durable, committedTurnClock = committedTurnClock)
}

/** Immutable confirmed snapshot of one owner's joint personal + live projection state. */
internal data class JointOwnerSnapshot(
    val owner: ProjectionOwner,
    val watermark: AgentWatermark?,
    val generation: LiveObservationGeneration?,
    val activeSet: Map<AgentId, JointActiveAgent>,
    val unconfirmedTurnAgentIds: Set<AgentId>,
    val livePausedReason: LiveObservationPauseReason?,
    val pendingResyncReason: ProjectionResyncReason?,
) {
    val requiresBaseline: Boolean
        get() = watermark == null || generation == null || pendingResyncReason != null
}

/**
 * Per-owner single-flight cursor holding strictly confirmed `H`, generation, complete `(D, L)`
 * `ActiveSet`, and unconfirmed turn candidates (§2.6, §3.3, §4.2).
 *
 * Never advances `watermark` or `activeSet` before downstream U12 confirms incorporation or explicit
 * Resync.
 */
internal class JointOwnerCursor(
    val owner: ProjectionOwner,
) {
    private val operationMutex = Mutex()
    private val snapshotLock = Any()
    private var current: JointOwnerSnapshot = JointOwnerSnapshot(
        owner = owner,
        watermark = null,
        generation = null,
        activeSet = emptyMap(),
        unconfirmedTurnAgentIds = emptySet(),
        livePausedReason = null,
        pendingResyncReason = null,
    )

    fun snapshot(): JointOwnerSnapshot = synchronized(snapshotLock) { current }

    internal suspend fun <T> withLock(block: suspend () -> T): T = operationMutex.withLock { block() }

    internal fun commitConfirmed(
        watermark: AgentWatermark,
        generation: LiveObservationGeneration,
        activeSet: Map<AgentId, JointActiveAgent>,
        unconfirmedTurnAgentIds: Set<AgentId>,
        livePausedReason: LiveObservationPauseReason?,
    ) {
        synchronized(snapshotLock) {
            current = JointOwnerSnapshot(
                owner = owner,
                watermark = watermark,
                generation = generation,
                activeSet = activeSet,
                unconfirmedTurnAgentIds = unconfirmedTurnAgentIds,
                livePausedReason = livePausedReason,
                pendingResyncReason = null,
            )
        }
    }

    internal fun markResyncConfirmed(reason: ProjectionResyncReason) {
        synchronized(snapshotLock) {
            current = current.copy(
                pendingResyncReason = reason,
            )
        }
    }

    internal fun markLivePaused(reason: LiveObservationPauseReason) {
        synchronized(snapshotLock) {
            current = current.copy(
                livePausedReason = reason,
            )
        }
    }

    internal fun clearLivePausedIfGenerationMatches(generation: LiveObservationGeneration) {
        synchronized(snapshotLock) {
            if (current.generation == generation && current.pendingResyncReason == null) {
                current = current.copy(livePausedReason = null)
            }
        }
    }
}

/**
 * Complete `H_1`-aligned initial personal baseline produced from [OwnerInitialLiveCoverageResult.Ready]
 * for atomic incorporation into U12 before advancing cursor and confirming live `ActiveSet` (§3.3).
 */
internal data class JointInitialBaseline<out A>(
    val owner: ProjectionOwner,
    val generation: LiveObservationGeneration,
    val observedAtMs: Long,
    val initialWatermark: AgentWatermark,
    val range: AgentWatermarkRange,
    val bounds: AgentWatermarkBounds,
    val folded: FoldedPersonalChangeBatch,
    val durableAggregates: A,
    val alignedAgents: Map<AgentId, AgentRead>,
    val activeSet: Map<AgentId, JointActiveAgent>,
    val verifiedIdleClocks: Map<AgentId, TurnClock>,
    val unconfirmedTurnAgentIds: Set<AgentId>,
) {
    val watermark: AgentWatermark
        get() = range.newWatermark
}

/**
 * Atomic owner workspace delta handed to the narrow U12 incorporation port (§2.6, §3.3, §3.5, §4.2).
 *
 * Carries no replay ring, stream offset, or RPC framing.
 */
internal sealed interface JointWorkspaceDelta<out A> {
    val owner: ProjectionOwner
    val generation: LiveObservationGeneration
    val baselineMode: LiveBaselineMode
    val range: AgentWatermarkRange
    val liveChanges: Map<AgentId, IdentifiedLiveTurnState>
    val activeSet: Map<AgentId, JointActiveAgent>
    val unconfirmedTurnAgentIds: Set<AgentId>
    val observedAtMs: Long?

    /**
     * RR-aligned atomic delta jointly publishing `H_old -> H_new` (including `H_old == H_new`
     * enter/exit/replace barriers), exact `H_new`-aligned `D + committedTurnClock`, same-RR U13
     * [durableAggregates], and complete `(D, L)` [activeSet] transitions (§2.6, §3.3, §3.5).
     */
    data class Aligned<out A>(
        override val owner: ProjectionOwner,
        override val generation: LiveObservationGeneration,
        override val baselineMode: LiveBaselineMode,
        override val range: AgentWatermarkRange,
        val bounds: AgentWatermarkBounds,
        val folded: FoldedPersonalChangeBatch,
        val durableAggregates: A,
        val alignedAgents: Map<AgentId, AgentRead>,
        override val liveChanges: Map<AgentId, IdentifiedLiveTurnState>,
        override val activeSet: Map<AgentId, JointActiveAgent>,
        override val unconfirmedTurnAgentIds: Set<AgentId>,
        override val observedAtMs: Long?,
    ) : JointWorkspaceDelta<A>

    /**
     * Strict Pure Live fast-path delta (§3.3, §4.2): only for an already-covered, `H`-aligned,
     * turn-aligned `ActiveSet` member undergoing a same-`turnClock` non-terminal `Active -> Active`
     * update under the same valid [generation] (`oldH == newH`, zero durable changes).
     */
    data class PureLive(
        override val owner: ProjectionOwner,
        override val generation: LiveObservationGeneration,
        val watermark: AgentWatermark,
        val previous: IdentifiedLiveTurnState,
        val current: IdentifiedLiveTurnState,
        val activeEntry: JointActiveAgent,
        override val activeSet: Map<AgentId, JointActiveAgent>,
        override val unconfirmedTurnAgentIds: Set<AgentId>,
        override val observedAtMs: Long,
    ) : JointWorkspaceDelta<Nothing> {
        init {
            require(previous.identity == current.identity && current.identity.owner == owner) {
                "PureLive delta requires matching AgentIdentity owned by $owner."
            }
            val prevActive = requireNotNull(previous.state as? LiveTurnState.Active) {
                "PureLive delta requires Active previous live state."
            }
            val nextActive = requireNotNull(current.state as? LiveTurnState.Active) {
                "PureLive delta requires Active next live state."
            }
            require(nextActive.turnClock == prevActive.turnClock) {
                "PureLive delta forbids turnClock advance (${prevActive.turnClock} -> ${nextActive.turnClock})."
            }
            require(nextActive.version > prevActive.version) {
                "PureLive delta requires strictly advancing LiveTurnVersion."
            }
            require(activeEntry.identity == current.identity && activeEntry.live == nextActive) {
                "PureLive activeEntry must match updated identity and live state."
            }
            require(activeEntry.alignedWatermark == watermark && activeEntry.liveAlignedToCommittedTurn) {
                "PureLive activeEntry must be aligned to current watermark $watermark and committedTurnClock."
            }
            require(current.identity.agentId !in unconfirmedTurnAgentIds) {
                "PureLive delta forbids unconfirmed agent ${current.identity.agentId}."
            }
            require(activeSet[current.identity.agentId] == activeEntry) {
                "PureLive activeSet must contain the updated activeEntry for ${current.identity.agentId}."
            }
        }

        override val baselineMode: LiveBaselineMode
            get() = LiveBaselineMode.Merge

        override val range: AgentWatermarkRange
            get() = AgentWatermarkRange(oldWatermark = watermark, newWatermark = watermark)

        override val liveChanges: Map<AgentId, IdentifiedLiveTurnState>
            get() = mapOf(current.identity.agentId to current)
    }
}

/** Explicit personal resync signal emitted without truncation or unconfirmed cursor advance (§2.6, §4.2). */
internal data class JointResyncSignal(
    val scope: ProjectionScope.Personal,
    val reason: ProjectionResyncReason,
    val currentWatermark: AgentWatermark? = null,
    val currentBounds: AgentWatermarkBounds? = null,
    val trimmedGapLanes: Set<AgentProjectionLane> = emptySet(),
    val aheadOfTailLanes: Set<AgentProjectionLane> = emptySet(),
    val conflictingAgentId: AgentId? = null,
)

/** Real fallible outcome of U12 canonical incorporation for an initial baseline or delta (§2.6, §4.2). */
internal sealed interface JointIncorporationResult {
    /** U12 atomically incorporated the baseline or delta into canonical broadcast. */
    data object Incorporated : JointIncorporationResult

    /**
     * U12 rejected the delta without truncation and explicitly published Resync (e.g.
     * [ProjectionResyncReason.DeltaBudgetExceeded]); do not advance `H` or confirm live, and require
     * a fresh baseline rebuild before subsequent deltas or pure-live updates.
     */
    data class ResyncEmitted(
        val reason: ProjectionResyncReason,
    ) : JointIncorporationResult

    /** Incorporation failed without canonical publication or Resync; retain prior position intact. */
    data class Failed(
        val cause: Throwable? = null,
        val detail: String? = null,
    ) : JointIncorporationResult
}

/** Real fallible outcome of U12 canonical Resync incorporation. */
internal sealed interface JointResyncIncorporationResult {
    /** U12 explicitly recorded/published the Resync without advancing `H`. */
    data object ResyncConfirmed : JointResyncIncorporationResult

    /** Resync publication failed; caller must retain prior state and retry. */
    data class Failed(
        val cause: Throwable? = null,
        val detail: String? = null,
    ) : JointResyncIncorporationResult
}

/**
 * Narrow fallible U12 incorporation boundary (§2.6 step 6, §3.3, §4.2).
 *
 * [JointProjectionReader] advances [JointOwnerCursor] and calls [LiveChangeReader.confirmOwnerActiveSet]
 * strictly after [incorporateInitialBaseline] / [incorporateDelta] returns
 * [JointIncorporationResult.Incorporated], or marks Resync strictly after explicit Resync confirmation.
 */
internal interface JointProjectionIncorporationSink<in A> {
    suspend fun incorporateInitialBaseline(baseline: JointInitialBaseline<A>): JointIncorporationResult

    suspend fun incorporateDelta(delta: JointWorkspaceDelta<A>): JointIncorporationResult

    suspend fun incorporateResync(signal: JointResyncSignal): JointResyncIncorporationResult
}

/** Outcome of establishing or incorporating an owner's initial joint baseline. */
internal sealed interface JointInitialBaselineOutcome<out A> {
    data class Established<out A>(
        val baseline: JointInitialBaseline<A>,
        val liveConfirmed: Boolean,
    ) : JointInitialBaselineOutcome<A>

    data class ObservationUnavailable(
        val status: CloudLiveObservationStatus,
    ) : JointInitialBaselineOutcome<Nothing>

    data class PrincipalUnavailable(
        val owner: ProjectionOwner,
    ) : JointInitialBaselineOutcome<Nothing>

    data class Resynced(
        val signal: JointResyncSignal,
    ) : JointInitialBaselineOutcome<Nothing>

    data class RebuildRequired(
        val reason: InitialLiveCoverageRebuildReason,
    ) : JointInitialBaselineOutcome<Nothing>

    data class IncorporationFailed(
        val cause: Throwable? = null,
        val detail: String? = null,
    ) : JointInitialBaselineOutcome<Nothing>
}

/** Outcome of one RR-aligned personal consumption, `RrBarrierRequired`, or `GenerationReplaced` step. */
internal sealed interface JointDeltaStepOutcome<out A> {
    data class Published<out A>(
        val delta: JointWorkspaceDelta.Aligned<A>,
        val liveConfirmed: Boolean,
    ) : JointDeltaStepOutcome<A>

    data class NoChanges(
        val watermark: AgentWatermark,
    ) : JointDeltaStepOutcome<Nothing>

    data class BaselineRequired(
        val pendingResyncReason: ProjectionResyncReason?,
    ) : JointDeltaStepOutcome<Nothing>

    data class ObservationUnavailable(
        val status: CloudLiveObservationStatus,
    ) : JointDeltaStepOutcome<Nothing>

    data class PrincipalUnavailable(
        val owner: ProjectionOwner,
    ) : JointDeltaStepOutcome<Nothing>

    data class Resynced(
        val signal: JointResyncSignal,
    ) : JointDeltaStepOutcome<Nothing>

    data class IncorporationFailed(
        val cause: Throwable? = null,
        val detail: String? = null,
    ) : JointDeltaStepOutcome<Nothing>
}

/** Outcome of evaluating a [LiveOwnerSignal.PureLiveUpdate] against confirmed owner state. */
internal sealed interface JointPureLiveOutcome {
    data class Published(
        val delta: JointWorkspaceDelta.PureLive,
        val liveConfirmed: Boolean,
    ) : JointPureLiveOutcome

    data class NoChanges(
        val watermark: AgentWatermark,
    ) : JointPureLiveOutcome

    data class BaselineRequired(
        val pendingResyncReason: ProjectionResyncReason?,
    ) : JointPureLiveOutcome

    data class ObservationUnavailable(
        val status: CloudLiveObservationStatus,
    ) : JointPureLiveOutcome

    /** Candidate is not an aligned, covered same-turn `ActiveSet` member; escalate through RR barrier. */
    data class RrBarrierRequired(
        val update: LiveOwnerSignal.PureLiveUpdate,
    ) : JointPureLiveOutcome

    data class Resynced(
        val signal: JointResyncSignal,
    ) : JointPureLiveOutcome

    data class IncorporationFailed(
        val cause: Throwable? = null,
        val detail: String? = null,
    ) : JointPureLiveOutcome
}

/** Outcome of handling a [LiveOwnerSignal.ObservationPaused] signal. */
internal sealed interface JointObservationPauseOutcome {
    data class Paused(
        val reason: LiveObservationPauseReason,
    ) : JointObservationPauseOutcome

    data class Resynced(
        val signal: JointResyncSignal,
    ) : JointObservationPauseOutcome

    data class IncorporationFailed(
        val cause: Throwable? = null,
        val detail: String? = null,
    ) : JointObservationPauseOutcome
}

/** Unified outcome of dispatching any [LiveOwnerSignal] through [JointProjectionReader.handleLiveSignal]. */
internal sealed interface JointSignalOutcome<out A> {
    data class Delta<out A>(
        val outcome: JointDeltaStepOutcome<A>,
    ) : JointSignalOutcome<A>

    data class PureLive(
        val outcome: JointPureLiveOutcome,
    ) : JointSignalOutcome<Nothing>

    data class ObservationPaused(
        val outcome: JointObservationPauseOutcome,
    ) : JointSignalOutcome<Nothing>
}

/**
 * Same-cut joint personal + live projection publisher bridging [PersonalProjectionReader],
 * [LiveChangeReader], [CloudTurnRecoveryGate], and U12 (§2.6, §3.3, §3.5, §4.2 U11).
 *
 * Invariants:
 * - Reuses [PersonalProjectionReader.consumePersonalProjection] (mandatory non-null U13
 *   [PersonalDurableAggregateReader]) so durable changes `(H_old, H_new]`, aligned `D + committedTurnClock`
 *   for affected/entering/exiting/unconfirmed agents (even when `H_old == H_new`), and durable
 *   aggregates come from one primary `REPEATABLE READ READ ONLY` snapshot.
 * - Re-verifies immutable identity, live observation generation, and turn/handoff alignment; never
 *   splices an older termination with a concurrent successor turn into a fake intermediate `Idle`,
 *   gives deletions strict priority, retains unproven candidates in `unconfirmedTurnAgentIds`, and
 *   restricts Pure Live strictly to covered, `H`-aligned, turn-aligned `ActiveSet` members.
 * - Maintains the owner's complete `(D, L)` `ActiveSet` and advances confirmed `H` / calls
 *   [LiveChangeReader.confirmOwnerActiveSet] only after the narrow U12 incorporation port confirms
 *   publication (or marks Resync after explicit Resync confirmation).
 */
internal class JointProjectionReader(
    private val database: PostgresDatabase,
    private val gate: CloudTurnRecoveryGate,
    private val liveReader: LiveChangeReader,
    private val turnStore: RedisTurnStoreHandle,
    private val config: JointProjectionReaderConfig = JointProjectionReaderConfig(),
    private val dispatcher: CoroutineDispatcher = database.ioDispatcher,
) {
    /**
     * Executes [LiveChangeReader.captureOwnerInitialCoverage] and incorporates the resulting
     * `H_1`-aligned initial baseline into U12 before confirming [cursor] and live `ActiveSet`.
     */
    suspend fun <A> establishInitialBaseline(
        caller: UserContext,
        cursor: JointOwnerCursor,
        aggregateReader: PersonalDurableAggregateReader<A>,
        sink: JointProjectionIncorporationSink<A>,
    ): JointInitialBaselineOutcome<A> {
        currentCoroutineContext().ensureActive()
        requireCallerMatchesOwner(caller, cursor.owner)
        return cursor.withLock {
            when (val coverage = liveReader.captureOwnerInitialCoverage(caller = caller, aggregateReader = aggregateReader)) {
                is OwnerInitialLiveCoverageResult.ObservationUnavailable ->
                    JointInitialBaselineOutcome.ObservationUnavailable(coverage.status)
                is OwnerInitialLiveCoverageResult.PrincipalUnavailable ->
                    JointInitialBaselineOutcome.PrincipalUnavailable(coverage.owner)
                is OwnerInitialLiveCoverageResult.RebuildRequired ->
                    JointInitialBaselineOutcome.RebuildRequired(coverage.reason)
                is OwnerInitialLiveCoverageResult.ResyncRequired -> {
                    val signal = JointResyncSignal(
                        scope = coverage.scope,
                        reason = coverage.reason,
                        currentWatermark = cursor.snapshot().watermark,
                        currentBounds = coverage.currentBounds,
                        trimmedGapLanes = coverage.trimmedGapLanes,
                        aheadOfTailLanes = coverage.aheadOfTailLanes,
                    )
                    incorporateInitialResyncLocked(cursor, signal, sink)
                }
                is OwnerInitialLiveCoverageResult.Ready ->
                    incorporateInitialCoverageLocked(cursor, coverage, sink)
            }
        }
    }

    /**
     * Incorporates an already-captured [OwnerInitialLiveCoverageResult.Ready] baseline into U12 and
     * confirms [cursor] + [LiveChangeReader.confirmOwnerActiveSet] strictly after incorporation succeeds.
     */
    suspend fun <A> incorporateInitialCoverage(
        cursor: JointOwnerCursor,
        coverage: OwnerInitialLiveCoverageResult.Ready<A>,
        sink: JointProjectionIncorporationSink<A>,
    ): JointInitialBaselineOutcome<A> {
        currentCoroutineContext().ensureActive()
        require(coverage.owner == cursor.owner) {
            "Initial coverage owner (${coverage.owner}) must match cursor owner (${cursor.owner})."
        }
        return cursor.withLock {
            incorporateInitialCoverageLocked(cursor, coverage, sink)
        }
    }

    /**
     * Executes one ordinary post-initial-cut personal RR consumption `(H_old, H_new]` reusing
     * [PersonalProjectionReader.consumePersonalProjection] (mandatory [aggregateReader]), aligning
     * `ActiveSet`, unconfirmed turns, and any `TurnBindingChanged` or [extraAlignedAgentIds] in the
     * same primary RR snapshot before atomic U12 incorporation (§2.6, §3.3).
     */
    suspend fun <A> consumePersonalDelta(
        caller: UserContext,
        cursor: JointOwnerCursor,
        aggregateReader: PersonalDurableAggregateReader<A>,
        sink: JointProjectionIncorporationSink<A>,
        extraAlignedAgentIds: Set<AgentId> = emptySet(),
    ): JointDeltaStepOutcome<A> {
        currentCoroutineContext().ensureActive()
        requireCallerMatchesOwner(caller, cursor.owner)
        return cursor.withLock {
            reconcileAndPublishLocked(
                caller = caller,
                cursor = cursor,
                request = ReconcileRequest.PersonalConsume(extraAlignedAgentIds = extraAlignedAgentIds),
                aggregateReader = aggregateReader,
                sink = sink,
            )
        }
    }

    /**
     * Handles a [LiveOwnerSignal.RrBarrierRequired] active entry, successor-turn replacement,
     * proven termination exit, or PG-refresh candidate batch through one primary RR cut and atomic
     * joint U12 publication — even when `H_old == H_new` (§2.6, §3.3, §4.2).
     */
    suspend fun <A> applyRrBarrier(
        caller: UserContext,
        cursor: JointOwnerCursor,
        barrier: LiveOwnerSignal.RrBarrierRequired,
        aggregateReader: PersonalDurableAggregateReader<A>,
        sink: JointProjectionIncorporationSink<A>,
    ): JointDeltaStepOutcome<A> {
        currentCoroutineContext().ensureActive()
        requireCallerMatchesOwner(caller, cursor.owner)
        validateBarrierOwnership(cursor.owner, barrier)
        return cursor.withLock {
            reconcileAndPublishLocked(
                caller = caller,
                cursor = cursor,
                request = ReconcileRequest.RrBarrier(barrier = barrier),
                aggregateReader = aggregateReader,
                sink = sink,
            )
        }
    }

    /**
     * Handles a §3.5 [LiveOwnerSignal.GenerationReplaced] (`LiveBaselineMode.Replace`) boundary by
     * running one primary RR cut `(H_old, H_new]`, discarding prior-generation `L` merge eligibility,
     * merging `D` by `durableVersion`, and confirming the replacement `ActiveSet` only after U12
     * incorporation succeeds.
     */
    suspend fun <A> applyGenerationReplaced(
        caller: UserContext,
        cursor: JointOwnerCursor,
        signal: LiveOwnerSignal.GenerationReplaced,
        aggregateReader: PersonalDurableAggregateReader<A>,
        sink: JointProjectionIncorporationSink<A>,
    ): JointDeltaStepOutcome<A> {
        currentCoroutineContext().ensureActive()
        requireCallerMatchesOwner(caller, cursor.owner)
        validateGenerationReplacedOwnership(cursor.owner, signal)
        return cursor.withLock {
            reconcileAndPublishLocked(
                caller = caller,
                cursor = cursor,
                request = ReconcileRequest.GenerationReplace(signal = signal),
                aggregateReader = aggregateReader,
                sink = sink,
            )
        }
    }

    /**
     * Evaluates the strict Pure Live fast path (§3.3, §4.2): permits publication ONLY when [cursor]
     * has confirmed baseline coverage under the same valid active generation, live observation is
     * unpaused, the agent is already in `ActiveSet` with `D` aligned to current `H` and `L` aligned
     * to `committedTurnClock`, is absent from `unconfirmedTurnAgentIds`, and undergoes a same-turn
     * non-terminal `Active -> Active` advance. All other cases fail closed to [JointPureLiveOutcome.RrBarrierRequired]
     * (or [JointPureLiveOutcome.Resynced] on identity/version conflict).
     */
    suspend fun <A> applyPureLiveUpdate(
        cursor: JointOwnerCursor,
        update: LiveOwnerSignal.PureLiveUpdate,
        sink: JointProjectionIncorporationSink<A>,
    ): JointPureLiveOutcome {
        currentCoroutineContext().ensureActive()
        require(update.current.identity.owner == cursor.owner) {
            "PureLiveUpdate owner (${update.current.identity.owner}) must match cursor owner (${cursor.owner})."
        }
        return cursor.withLock {
            val snapshot = cursor.snapshot()
            if (snapshot.requiresBaseline) {
                return@withLock JointPureLiveOutcome.BaselineRequired(snapshot.pendingResyncReason)
            }
            val confirmedWatermark = checkNotNull(snapshot.watermark)
            val confirmedGeneration = checkNotNull(snapshot.generation)
            val status = gate.observationStatus.value
            if (status !is CloudLiveObservationStatus.Active ||
                status.generation != update.generation ||
                !gate.isObservationGenerationValid(update.generation)
            ) {
                return@withLock JointPureLiveOutcome.ObservationUnavailable(status)
            }
            if (confirmedGeneration != update.generation) {
                return@withLock JointPureLiveOutcome.ObservationUnavailable(status)
            }
            if (snapshot.livePausedReason != null) {
                return@withLock JointPureLiveOutcome.RrBarrierRequired(update)
            }

            val agentId = update.current.identity.agentId
            val existing = snapshot.activeSet[agentId]
                ?: return@withLock JointPureLiveOutcome.RrBarrierRequired(update)
            if (existing.identity != update.current.identity) {
                val resync = JointResyncSignal(
                    scope = ProjectionScope.Personal(cursor.owner),
                    reason = ProjectionResyncReason.JournalCorruption,
                    currentWatermark = confirmedWatermark,
                    conflictingAgentId = agentId,
                )
                return@withLock incorporatePureLiveResyncLocked(cursor, resync, sink)
            }
            if (!existing.liveAlignedToCommittedTurn ||
                existing.alignedWatermark != confirmedWatermark ||
                agentId in snapshot.unconfirmedTurnAgentIds
            ) {
                return@withLock JointPureLiveOutcome.RrBarrierRequired(update)
            }
            val incomingActive = update.current.state as? LiveTurnState.Active
                ?: return@withLock JointPureLiveOutcome.RrBarrierRequired(update)
            if (incomingActive.turnClock != existing.live.turnClock ||
                incomingActive.turnClock != existing.committedTurnClock
            ) {
                return@withLock JointPureLiveOutcome.RrBarrierRequired(update)
            }

            val winningActive = when (val merged = mergeLiveTurnState(existing.live, incomingActive)) {
                is LiveTurnMergeResult.RebuildRequired -> {
                    val resync = JointResyncSignal(
                        scope = ProjectionScope.Personal(cursor.owner),
                        reason = ProjectionResyncReason.JournalCorruption,
                        currentWatermark = confirmedWatermark,
                        conflictingAgentId = agentId,
                    )
                    return@withLock incorporatePureLiveResyncLocked(cursor, resync, sink)
                }
                is LiveTurnMergeResult.Accepted -> {
                    val state = merged.state
                    if (state == existing.live) {
                        return@withLock JointPureLiveOutcome.NoChanges(confirmedWatermark)
                    }
                    val active = state as? LiveTurnState.Active
                    if (active == null || active.turnClock != existing.committedTurnClock) {
                        val resync = JointResyncSignal(
                            scope = ProjectionScope.Personal(cursor.owner),
                            reason = ProjectionResyncReason.JournalCorruption,
                            currentWatermark = confirmedWatermark,
                            conflictingAgentId = agentId,
                        )
                        return@withLock incorporatePureLiveResyncLocked(cursor, resync, sink)
                    }
                    active
                }
            }

            val nextIdentified = IdentifiedLiveTurnState(identity = existing.identity, state = winningActive)
            val nextProjection = when (val mergedProjection = existing.projection.mergeLive(nextIdentified)) {
                is AgentProjectionMergeResult.Accepted -> mergedProjection.projection
                is AgentProjectionMergeResult.Rejected -> {
                    val resync = JointResyncSignal(
                        scope = ProjectionScope.Personal(cursor.owner),
                        reason = ProjectionResyncReason.JournalCorruption,
                        currentWatermark = confirmedWatermark,
                        conflictingAgentId = agentId,
                    )
                    return@withLock incorporatePureLiveResyncLocked(cursor, resync, sink)
                }
            }
            val nextEntry = JointActiveAgent(
                projection = nextProjection,
                committedTurnClock = existing.committedTurnClock,
                alignedWatermark = confirmedWatermark,
                liveAlignedToCommittedTurn = true,
            )
            val nextActiveSet = LinkedHashMap(snapshot.activeSet).apply {
                put(agentId, nextEntry)
            }.toMap()
            val delta = JointWorkspaceDelta.PureLive(
                owner = cursor.owner,
                generation = update.generation,
                watermark = confirmedWatermark,
                previous = existing.identifiedLive,
                current = nextIdentified,
                activeEntry = nextEntry,
                activeSet = nextActiveSet,
                unconfirmedTurnAgentIds = snapshot.unconfirmedTurnAgentIds,
                observedAtMs = update.observedAtMs,
            )

            if (!isGenerationStillActive(update.generation)) {
                return@withLock JointPureLiveOutcome.ObservationUnavailable(gate.observationStatus.value)
            }
            when (val incorporated = invokeIncorporateDelta(sink, delta)) {
                JointIncorporationResult.Incorporated -> {
                    cursor.commitConfirmed(
                        watermark = confirmedWatermark,
                        generation = update.generation,
                        activeSet = nextActiveSet,
                        unconfirmedTurnAgentIds = snapshot.unconfirmedTurnAgentIds,
                        livePausedReason = null,
                    )
                    val liveConfirmed = liveReader.confirmOwnerActiveSet(
                        owner = cursor.owner,
                        generation = update.generation,
                        activeEntries = nextActiveSet.toConfirmedLiveMap(),
                    )
                    JointPureLiveOutcome.Published(delta = delta, liveConfirmed = liveConfirmed)
                }
                is JointIncorporationResult.ResyncEmitted -> {
                    cursor.markResyncConfirmed(incorporated.reason)
                    JointPureLiveOutcome.Resynced(
                        JointResyncSignal(
                            scope = ProjectionScope.Personal(cursor.owner),
                            reason = incorporated.reason,
                            currentWatermark = confirmedWatermark,
                        ),
                    )
                }
                is JointIncorporationResult.Failed ->
                    JointPureLiveOutcome.IncorporationFailed(incorporated.cause, incorporated.detail)
            }
        }
    }

    /**
     * Records a [LiveOwnerSignal.ObservationPaused] signal on [cursor]. Version conflicts escalate
     * fail-closed to explicit U12 Resync; gate/discovery/circuit-breaker pauses revoke pure-live
     * eligibility without fabricating `Idle` or discarding `D`.
     */
    suspend fun <A> applyObservationPaused(
        cursor: JointOwnerCursor,
        reason: LiveObservationPauseReason,
        sink: JointProjectionIncorporationSink<A>,
    ): JointObservationPauseOutcome {
        currentCoroutineContext().ensureActive()
        return cursor.withLock {
            when (reason) {
                is LiveObservationPauseReason.VersionConflictRebuildRequired -> {
                    val signal = JointResyncSignal(
                        scope = ProjectionScope.Personal(cursor.owner),
                        reason = ProjectionResyncReason.JournalCorruption,
                        currentWatermark = cursor.snapshot().watermark,
                        conflictingAgentId = reason.agentId,
                    )
                    when (val resynced = invokeIncorporateResync(sink, signal)) {
                        JointResyncIncorporationResult.ResyncConfirmed -> {
                            cursor.markResyncConfirmed(signal.reason)
                            JointObservationPauseOutcome.Resynced(signal)
                        }
                        is JointResyncIncorporationResult.Failed ->
                            JointObservationPauseOutcome.IncorporationFailed(resynced.cause, resynced.detail)
                    }
                }
                LiveObservationPauseReason.GateClosed,
                is LiveObservationPauseReason.AwaitingCompleteDiscovery,
                is LiveObservationPauseReason.CircuitBreakerOpen,
                -> {
                    cursor.markLivePaused(reason)
                    JointObservationPauseOutcome.Paused(reason)
                }
            }
        }
    }

    /**
     * Dispatches any [LiveOwnerSignal] through the appropriate joint publication path, escalating
     * ineligible [LiveOwnerSignal.PureLiveUpdate] candidates through [applyRrBarrier].
     */
    suspend fun <A> handleLiveSignal(
        caller: UserContext,
        cursor: JointOwnerCursor,
        signal: LiveOwnerSignal,
        aggregateReader: PersonalDurableAggregateReader<A>,
        sink: JointProjectionIncorporationSink<A>,
    ): JointSignalOutcome<A> = when (signal) {
        is LiveOwnerSignal.PureLiveUpdate -> {
            when (val pure = applyPureLiveUpdate(cursor = cursor, update = signal, sink = sink)) {
                is JointPureLiveOutcome.RrBarrierRequired -> {
                    val nextActive = signal.current.state as LiveTurnState.Active
                    val escalated = LiveOwnerSignal.RrBarrierRequired(
                        generation = signal.generation,
                        baselineMode = LiveBaselineMode.Merge,
                        entries = listOf(
                            LiveActiveEntryCandidate(
                                identity = signal.current.identity,
                                state = nextActive,
                                previousActive = signal.previous.state as? LiveTurnState.Active,
                                observedAtMs = signal.observedAtMs,
                            ),
                        ),
                        terminations = emptyList(),
                        refreshPgCandidates = emptyList(),
                        unconfirmedAgentIds = emptySet(),
                        observedAtMs = signal.observedAtMs,
                    )
                    JointSignalOutcome.Delta(
                        applyRrBarrier(
                            caller = caller,
                            cursor = cursor,
                            barrier = escalated,
                            aggregateReader = aggregateReader,
                            sink = sink,
                        ),
                    )
                }
                else -> JointSignalOutcome.PureLive(pure)
            }
        }
        is LiveOwnerSignal.RrBarrierRequired ->
            JointSignalOutcome.Delta(
                applyRrBarrier(
                    caller = caller,
                    cursor = cursor,
                    barrier = signal,
                    aggregateReader = aggregateReader,
                    sink = sink,
                ),
            )
        is LiveOwnerSignal.GenerationReplaced ->
            JointSignalOutcome.Delta(
                applyGenerationReplaced(
                    caller = caller,
                    cursor = cursor,
                    signal = signal,
                    aggregateReader = aggregateReader,
                    sink = sink,
                ),
            )
        is LiveOwnerSignal.ObservationPaused ->
            JointSignalOutcome.ObservationPaused(
                applyObservationPaused(cursor = cursor, reason = signal.reason, sink = sink),
            )
    }

    private suspend fun <A> incorporateInitialCoverageLocked(
        cursor: JointOwnerCursor,
        coverage: OwnerInitialLiveCoverageResult.Ready<A>,
        sink: JointProjectionIncorporationSink<A>,
    ): JointInitialBaselineOutcome<A> {
        val status = gate.observationStatus.value
        if (status !is CloudLiveObservationStatus.Active ||
            status.generation != coverage.generation ||
            !gate.isObservationGenerationValid(coverage.generation)
        ) {
            return JointInitialBaselineOutcome.ObservationUnavailable(status)
        }

        val newWatermark = coverage.newWatermark
        val activeSet = LinkedHashMap<AgentId, JointActiveAgent>(coverage.activeEntries.size)
        for ((agentId, entry) in coverage.activeEntries) {
            val aligned = coverage.alignedAgents[agentId]
            val active = entry.state as? LiveTurnState.Active
            if (aligned == null ||
                active == null ||
                !isActiveAlignedToSnapshot(entry.identity, active, aligned)
            ) {
                val resync = JointResyncSignal(
                    scope = ProjectionScope.Personal(cursor.owner),
                    reason = ProjectionResyncReason.JournalCorruption,
                    currentWatermark = cursor.snapshot().watermark,
                    currentBounds = coverage.consumedProjection.bounds,
                    conflictingAgentId = agentId,
                )
                return incorporateInitialResyncLocked(cursor, resync, sink)
            }
            val composed = when (val result = composeAgentProjection(aligned.durable, entry)) {
                is AgentProjectionMergeResult.Accepted -> result.projection
                is AgentProjectionMergeResult.Rejected -> {
                    val resync = JointResyncSignal(
                        scope = ProjectionScope.Personal(cursor.owner),
                        reason = ProjectionResyncReason.JournalCorruption,
                        currentWatermark = cursor.snapshot().watermark,
                        currentBounds = coverage.consumedProjection.bounds,
                        conflictingAgentId = agentId,
                    )
                    return incorporateInitialResyncLocked(cursor, resync, sink)
                }
            }
            activeSet[agentId] = JointActiveAgent(
                projection = composed,
                committedTurnClock = aligned.committedTurnClock,
                alignedWatermark = newWatermark,
                liveAlignedToCommittedTurn = agentId !in coverage.unconfirmedTurnAgentIds,
            )
        }

        val alignedReads = LinkedHashMap<AgentId, AgentRead>(coverage.alignedAgents.size)
        for ((agentId, aligned) in coverage.alignedAgents) {
            alignedReads[agentId] = aligned.read
        }

        val baseline = JointInitialBaseline(
            owner = coverage.owner,
            generation = coverage.generation,
            observedAtMs = coverage.observedAtMs,
            initialWatermark = coverage.initialWatermark,
            range = coverage.consumedProjection.range,
            bounds = coverage.consumedProjection.bounds,
            folded = coverage.consumedProjection.folded,
            durableAggregates = coverage.durableAggregates,
            alignedAgents = alignedReads.toMap(),
            activeSet = activeSet.toMap(),
            verifiedIdleClocks = coverage.verifiedIdleClocks.toMap(),
            unconfirmedTurnAgentIds = coverage.unconfirmedTurnAgentIds.toSet(),
        )

        if (!isGenerationStillActive(coverage.generation)) {
            return JointInitialBaselineOutcome.ObservationUnavailable(gate.observationStatus.value)
        }
        return when (val incorporated = invokeIncorporateInitialBaseline(sink, baseline)) {
            JointIncorporationResult.Incorporated -> {
                cursor.commitConfirmed(
                    watermark = newWatermark,
                    generation = coverage.generation,
                    activeSet = baseline.activeSet,
                    unconfirmedTurnAgentIds = baseline.unconfirmedTurnAgentIds,
                    livePausedReason = null,
                )
                val liveConfirmed = liveReader.confirmOwnerActiveSet(
                    owner = cursor.owner,
                    generation = coverage.generation,
                    activeEntries = baseline.activeSet.toConfirmedLiveMap(),
                )
                JointInitialBaselineOutcome.Established(baseline = baseline, liveConfirmed = liveConfirmed)
            }
            is JointIncorporationResult.ResyncEmitted -> {
                cursor.markResyncConfirmed(incorporated.reason)
                JointInitialBaselineOutcome.Resynced(
                    JointResyncSignal(
                        scope = ProjectionScope.Personal(cursor.owner),
                        reason = incorporated.reason,
                        currentWatermark = cursor.snapshot().watermark,
                        currentBounds = baseline.bounds,
                    ),
                )
            }
            is JointIncorporationResult.Failed ->
                JointInitialBaselineOutcome.IncorporationFailed(incorporated.cause, incorporated.detail)
        }
    }

    private suspend fun <A> reconcileAndPublishLocked(
        caller: UserContext,
        cursor: JointOwnerCursor,
        request: ReconcileRequest,
        aggregateReader: PersonalDurableAggregateReader<A>,
        sink: JointProjectionIncorporationSink<A>,
    ): JointDeltaStepOutcome<A> {
        val snapshot = cursor.snapshot()
        if (snapshot.requiresBaseline) {
            return JointDeltaStepOutcome.BaselineRequired(snapshot.pendingResyncReason)
        }
        val confirmedWatermark = checkNotNull(snapshot.watermark)
        val confirmedGeneration = checkNotNull(snapshot.generation)
        val owner = cursor.owner

        val targetGeneration: LiveObservationGeneration
        val baselineMode: LiveBaselineMode
        val requireLiveActive: Boolean
        val clearsLivePause: Boolean
        val initialObservedAtMs: Long?
        when (request) {
            is ReconcileRequest.PersonalConsume -> {
                if (!gate.isObservationGenerationValid(confirmedGeneration)) {
                    return JointDeltaStepOutcome.ObservationUnavailable(gate.observationStatus.value)
                }
                targetGeneration = confirmedGeneration
                baselineMode = LiveBaselineMode.Merge
                requireLiveActive = false
                clearsLivePause = false
                initialObservedAtMs = null
            }
            is ReconcileRequest.RrBarrier -> {
                val barrier = request.barrier
                val status = gate.observationStatus.value
                if (status !is CloudLiveObservationStatus.Active ||
                    status.generation != barrier.generation ||
                    !gate.isObservationGenerationValid(barrier.generation)
                ) {
                    return JointDeltaStepOutcome.ObservationUnavailable(status)
                }
                if (barrier.baselineMode == LiveBaselineMode.Merge && confirmedGeneration != barrier.generation) {
                    return JointDeltaStepOutcome.ObservationUnavailable(status)
                }
                if (barrier.baselineMode == LiveBaselineMode.Replace &&
                    barrier.generation.sequence <= confirmedGeneration.sequence
                ) {
                    return JointDeltaStepOutcome.ObservationUnavailable(status)
                }
                targetGeneration = barrier.generation
                baselineMode = barrier.baselineMode
                requireLiveActive = true
                clearsLivePause = true
                initialObservedAtMs = barrier.observedAtMs
            }
            is ReconcileRequest.GenerationReplace -> {
                val signal = request.signal
                val status = gate.observationStatus.value
                if (status !is CloudLiveObservationStatus.Active ||
                    status.generation != signal.generation ||
                    !gate.isObservationGenerationValid(signal.generation)
                ) {
                    return JointDeltaStepOutcome.ObservationUnavailable(status)
                }
                if (signal.generation.sequence <= confirmedGeneration.sequence) {
                    return JointDeltaStepOutcome.ObservationUnavailable(status)
                }
                targetGeneration = signal.generation
                baselineMode = LiveBaselineMode.Replace
                requireLiveActive = true
                clearsLivePause = true
                initialObservedAtMs = signal.observedAtMs
            }
        }

        val inputs = when (val normalized = normalizeBarrierInputs(owner, request, confirmedWatermark)) {
            is NormalizedBarrierInputs.Conflict ->
                return incorporateDeltaResyncLocked(cursor, normalized.signal, sink)
            is NormalizedBarrierInputs.Ready -> normalized
        }

        val requestedAlignedIds = LinkedHashSet<AgentId>().apply {
            addAll(snapshot.activeSet.keys)
            addAll(snapshot.unconfirmedTurnAgentIds)
            addAll(inputs.entriesById.keys)
            addAll(inputs.terminationsById.keys)
            addAll(inputs.verifiedIdleClocks.keys)
            addAll(inputs.refreshCandidatesById.keys)
            addAll(inputs.incomingUnconfirmedIds)
            addAll(inputs.extraAlignedIds)
        }

        for (round in 1..config.maxAlignmentRounds) {
            currentCoroutineContext().ensureActive()
            if (!checkGenerationEligibility(targetGeneration, requireLiveActive)) {
                return JointDeltaStepOutcome.ObservationUnavailable(gate.observationStatus.value)
            }

            val consumed = when (
                val consumeResult = PersonalProjectionReader.consumePersonalProjection(
                    database = database,
                    caller = caller,
                    fromWatermark = confirmedWatermark,
                    aggregateReader = aggregateReader,
                    alignedAgentIds = requestedAlignedIds.toSet(),
                    maxEntriesPerLane = config.maxEntriesPerLane,
                    maxTotalEntries = config.maxTotalEntries,
                    dispatcher = dispatcher,
                )
            ) {
                is PersonalProjectionConsumeResult.PrincipalUnavailable ->
                    return JointDeltaStepOutcome.PrincipalUnavailable(consumeResult.owner)
                is PersonalProjectionConsumeResult.ResyncRequired -> {
                    val signal = JointResyncSignal(
                        scope = consumeResult.scope,
                        reason = consumeResult.reason,
                        currentWatermark = confirmedWatermark,
                        currentBounds = consumeResult.currentBounds,
                        trimmedGapLanes = consumeResult.trimmedGapLanes,
                        aheadOfTailLanes = consumeResult.aheadOfTailLanes,
                    )
                    return incorporateDeltaResyncLocked(cursor, signal, sink)
                }
                is PersonalProjectionConsumeResult.Consumed -> consumeResult
            }

            if (!checkGenerationEligibility(targetGeneration, requireLiveActive)) {
                return JointDeltaStepOutcome.ObservationUnavailable(gate.observationStatus.value)
            }
            val canVerifyRedis = isGenerationStillActive(targetGeneration)

            val deletedAgentIds = collectExplicitlyDeletedAgentIds(consumed.folded)
            val deletedRootIds = consumed.folded.treeRemovals.keys

            // Deletion priority & structural verification for every prior ActiveSet member.
            for ((agentId, priorEntry) in snapshot.activeSet) {
                val explicitlyDeleted = agentId in deletedAgentIds || priorEntry.identity.rootAgentId in deletedRootIds
                val aligned = consumed.alignedAgents[agentId]
                if (explicitlyDeleted) {
                    if (aligned != null) {
                        return incorporateDeltaResyncLocked(
                            cursor,
                            corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                            sink,
                        )
                    }
                    continue
                }
                if (aligned == null) {
                    return incorporateDeltaResyncLocked(
                        cursor,
                        corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                        sink,
                    )
                }
                if (aligned.identity != priorEntry.identity) {
                    return incorporateDeltaResyncLocked(
                        cursor,
                        corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                        sink,
                    )
                }
                if (aligned.durable.durableVersion < priorEntry.durable.durableVersion ||
                    aligned.committedTurnClock.value < priorEntry.committedTurnClock.value
                ) {
                    return incorporateDeltaResyncLocked(
                        cursor,
                        corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                        sink,
                    )
                }
                if (baselineMode == LiveBaselineMode.Merge &&
                    aligned.committedTurnClock.value < priorEntry.live.turnClock.value
                ) {
                    return incorporateDeltaResyncLocked(
                        cursor,
                        corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                        sink,
                    )
                }
                if (priorEntry.projection.mergeDurable(aligned.durable) is AgentProjectionMergeResult.Rejected) {
                    return incorporateDeltaResyncLocked(
                        cursor,
                        corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                        sink,
                    )
                }
            }

            // Verify identity of all alive aligned snapshots against incoming barrier candidates.
            for ((agentId, aligned) in consumed.alignedAgents) {
                if (aligned.identity.owner != owner || aligned.identity.agentId != agentId) {
                    return incorporateDeltaResyncLocked(
                        cursor,
                        corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                        sink,
                    )
                }
                val entryCandidate = inputs.entriesById[agentId]
                if (entryCandidate != null && entryCandidate.identity != aligned.identity) {
                    return incorporateDeltaResyncLocked(
                        cursor,
                        corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                        sink,
                    )
                }
                val termCandidate = inputs.terminationsById[agentId]
                if (termCandidate != null && termCandidate.identity != aligned.identity) {
                    return incorporateDeltaResyncLocked(
                        cursor,
                        corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                        sink,
                    )
                }
                val refreshIdentity = inputs.refreshCandidatesById[agentId]?.identity
                if (refreshIdentity != null && refreshIdentity != aligned.identity) {
                    return incorporateDeltaResyncLocked(
                        cursor,
                        corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                        sink,
                    )
                }
            }

            // Detect any new PG TurnBindingChanged in (H_old, H_new] not yet aligned in this RR snapshot.
            val turnIssuedIds = collectAliveTurnIssuedAgentIds(consumed.entries, deletedAgentIds, deletedRootIds)
            val unalignedTurnIssuedIds = turnIssuedIds.filterTo(LinkedHashSet()) { id ->
                id !in consumed.alignedAgents && id !in consumed.missingAlignedAgentIds
            }
            if (unalignedTurnIssuedIds.isNotEmpty() && canVerifyRedis && round < config.maxAlignmentRounds) {
                requestedAlignedIds.addAll(unalignedTurnIssuedIds)
                continue
            }

            // Determine which alive aligned agents need live Redis re-verification against aligned.committedTurn.
            val redisVerifyIds = LinkedHashSet<AgentId>()
            if (canVerifyRedis) {
                for ((agentId, aligned) in consumed.alignedAgents) {
                    val priorEntry = snapshot.activeSet[agentId]
                    val entryCandidate = inputs.entriesById[agentId]
                    val termCandidate = inputs.terminationsById[agentId]
                    val verifiedIdleClock = inputs.verifiedIdleClocks[agentId]
                    val hasRefresh = agentId in inputs.refreshCandidatesById
                    val isIncomingUnconfirmed = agentId in inputs.incomingUnconfirmedIds
                    val wasUnconfirmed = agentId in snapshot.unconfirmedTurnAgentIds
                    val isTurnIssued = agentId in turnIssuedIds

                    val needsRedis = when {
                        hasRefresh || isIncomingUnconfirmed || wasUnconfirmed || isTurnIssued -> true
                        entryCandidate != null && (termCandidate != null || verifiedIdleClock != null) -> true
                        entryCandidate != null ->
                            !isActiveAlignedToSnapshot(aligned.identity, entryCandidate.state, aligned)
                        termCandidate != null ->
                            aligned.turnOpen ||
                                aligned.cancellingHandoffPending ||
                                aligned.committedTurnClock != termCandidate.verifiedTurnClock ||
                                (priorEntry != null && aligned.committedTurnClock.value < priorEntry.live.turnClock.value)
                        verifiedIdleClock != null ->
                            aligned.turnOpen ||
                                aligned.cancellingHandoffPending ||
                                aligned.committedTurnClock != verifiedIdleClock
                        baselineMode == LiveBaselineMode.Replace ->
                            priorEntry != null
                        priorEntry != null ->
                            !priorEntry.liveAlignedToCommittedTurn ||
                                !isActiveAlignedToSnapshot(aligned.identity, priorEntry.live, aligned)
                        else -> false
                    }
                    if (needsRedis) {
                        redisVerifyIds.add(agentId)
                    }
                }
            }

            var latestObservedAtMs = initialObservedAtMs
            val redisOutcomes = LinkedHashMap<AgentId, RedisVerifyOutcome>(redisVerifyIds.size)
            if (redisVerifyIds.isNotEmpty()) {
                when (
                    val verified = verifyAgentsInRedis(
                        generation = targetGeneration,
                        baselineMode = baselineMode,
                        alignedAgents = consumed.alignedAgents,
                        priorActiveSet = snapshot.activeSet,
                        agentIds = redisVerifyIds,
                    )
                ) {
                    is RedisBatchVerifyStep.GenerationInvalidated ->
                        return JointDeltaStepOutcome.ObservationUnavailable(gate.observationStatus.value)
                    is RedisBatchVerifyStep.CorruptionReported ->
                        return JointDeltaStepOutcome.ObservationUnavailable(gate.observationStatus.value)
                    is RedisBatchVerifyStep.Completed -> {
                        redisOutcomes.putAll(verified.outcomes)
                        val verifiedAt = verified.maxObservedAtMs
                        if (verifiedAt != null && (latestObservedAtMs == null || verifiedAt > latestObservedAtMs)) {
                            latestObservedAtMs = verifiedAt
                        }
                    }
                }
            }

            val refreshRetryIds = LinkedHashSet<AgentId>()
            for ((agentId, outcome) in redisOutcomes) {
                if (outcome is RedisVerifyOutcome.RefreshPg) {
                    refreshRetryIds.add(agentId)
                }
            }
            if (refreshRetryIds.isNotEmpty() && round < config.maxAlignmentRounds) {
                requestedAlignedIds.addAll(refreshRetryIds)
                continue
            }

            // Reconcile final ActiveSet (D + L), liveChanges, alignedReads, and unconfirmedTurnAgentIds at H_new.
            val newWatermark = consumed.newWatermark
            val nextActiveSet = LinkedHashMap<AgentId, JointActiveAgent>()
            val liveChanges = LinkedHashMap<AgentId, IdentifiedLiveTurnState>()
            val alignedReads = LinkedHashMap<AgentId, AgentRead>(consumed.alignedAgents.size)
            val nextUnconfirmed = LinkedHashSet<AgentId>()

            for (agentId in unalignedTurnIssuedIds) {
                nextUnconfirmed.add(agentId)
            }

            for ((agentId, aligned) in consumed.alignedAgents) {
                alignedReads[agentId] = aligned.read
                val priorEntry = snapshot.activeSet[agentId]
                val entryCandidate = inputs.entriesById[agentId]
                val termCandidate = inputs.terminationsById[agentId]
                val verifiedIdleClock = inputs.verifiedIdleClocks[agentId]
                val hasRefresh = agentId in inputs.refreshCandidatesById
                val isIncomingUnconfirmed = agentId in inputs.incomingUnconfirmedIds
                val wasUnconfirmed = agentId in snapshot.unconfirmedTurnAgentIds
                val isTurnIssued = agentId in turnIssuedIds
                val redisOutcome = redisOutcomes[agentId]

                val disposition = when {
                    redisOutcome != null -> when (redisOutcome) {
                        is RedisVerifyOutcome.Active ->
                            if (isActiveAlignedToSnapshot(aligned.identity, redisOutcome.state, aligned)) {
                                ReconciledLiveDisposition.AlignedActive(redisOutcome.state)
                            } else {
                                ReconciledLiveDisposition.Unconfirmed
                            }
                        RedisVerifyOutcome.ProvenTerminalIdle ->
                            if (!aligned.turnOpen && !aligned.cancellingHandoffPending) {
                                ReconciledLiveDisposition.ProvenTerminalIdle
                            } else {
                                ReconciledLiveDisposition.Unconfirmed
                            }
                        RedisVerifyOutcome.RefreshPg,
                        RedisVerifyOutcome.Unconfirmed,
                        -> ReconciledLiveDisposition.Unconfirmed
                    }
                    !canVerifyRedis && (
                        hasRefresh ||
                            isIncomingUnconfirmed ||
                            wasUnconfirmed ||
                            isTurnIssued ||
                            entryCandidate != null ||
                            termCandidate != null ||
                            verifiedIdleClock != null
                        ) -> ReconciledLiveDisposition.Unconfirmed
                    entryCandidate != null ->
                        if (isActiveAlignedToSnapshot(aligned.identity, entryCandidate.state, aligned)) {
                            ReconciledLiveDisposition.AlignedActive(entryCandidate.state)
                        } else {
                            ReconciledLiveDisposition.Unconfirmed
                        }
                    termCandidate != null ->
                        if (!aligned.turnOpen &&
                            !aligned.cancellingHandoffPending &&
                            aligned.committedTurnClock == termCandidate.verifiedTurnClock &&
                            (priorEntry == null || aligned.committedTurnClock.value >= priorEntry.live.turnClock.value)
                        ) {
                            ReconciledLiveDisposition.ProvenTerminalIdle
                        } else {
                            ReconciledLiveDisposition.Unconfirmed
                        }
                    verifiedIdleClock != null ->
                        if (!aligned.turnOpen &&
                            !aligned.cancellingHandoffPending &&
                            aligned.committedTurnClock == verifiedIdleClock
                        ) {
                            ReconciledLiveDisposition.ProvenTerminalIdle
                        } else {
                            ReconciledLiveDisposition.Unconfirmed
                        }
                    baselineMode == LiveBaselineMode.Replace ->
                        if (priorEntry != null) {
                            ReconciledLiveDisposition.Unconfirmed
                        } else {
                            ReconciledLiveDisposition.ColdUnchanged
                        }
                    priorEntry != null ->
                        if (priorEntry.liveAlignedToCommittedTurn &&
                            isActiveAlignedToSnapshot(aligned.identity, priorEntry.live, aligned)
                        ) {
                            ReconciledLiveDisposition.KeepPriorAlignedActive
                        } else {
                            ReconciledLiveDisposition.Unconfirmed
                        }
                    else -> ReconciledLiveDisposition.ColdUnchanged
                }

                when (disposition) {
                    is ReconciledLiveDisposition.AlignedActive -> {
                        val winning = when (
                            val applied = applyLiveTurnBaseline(priorEntry?.live, disposition.state, baselineMode)
                        ) {
                            is LiveTurnMergeResult.RebuildRequired ->
                                return incorporateDeltaResyncLocked(
                                    cursor,
                                    corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                                    sink,
                                )
                            is LiveTurnMergeResult.Accepted -> {
                                val active = applied.state as? LiveTurnState.Active
                                if (active == null || !isActiveAlignedToSnapshot(aligned.identity, active, aligned)) {
                                    return incorporateDeltaResyncLocked(
                                        cursor,
                                        corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                                        sink,
                                    )
                                }
                                active
                            }
                        }
                        val identified = IdentifiedLiveTurnState(identity = aligned.identity, state = winning)
                        val composed = when (val result = composeAgentProjection(aligned.durable, identified)) {
                            is AgentProjectionMergeResult.Accepted -> result.projection
                            is AgentProjectionMergeResult.Rejected ->
                                return incorporateDeltaResyncLocked(
                                    cursor,
                                    corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                                    sink,
                                )
                        }
                        nextActiveSet[agentId] = JointActiveAgent(
                            projection = composed,
                            committedTurnClock = aligned.committedTurnClock,
                            alignedWatermark = newWatermark,
                            liveAlignedToCommittedTurn = true,
                        )
                        if (baselineMode == LiveBaselineMode.Replace ||
                            priorEntry == null ||
                            priorEntry.live != winning
                        ) {
                            liveChanges[agentId] = identified
                        }
                    }
                    ReconciledLiveDisposition.KeepPriorAlignedActive -> {
                        val existing = checkNotNull(priorEntry)
                        val updated = when (val merged = existing.projection.mergeDurable(aligned.durable)) {
                            is AgentProjectionMergeResult.Accepted -> merged.projection
                            is AgentProjectionMergeResult.Rejected ->
                                return incorporateDeltaResyncLocked(
                                    cursor,
                                    corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                                    sink,
                                )
                        }
                        nextActiveSet[agentId] = JointActiveAgent(
                            projection = updated,
                            committedTurnClock = aligned.committedTurnClock,
                            alignedWatermark = newWatermark,
                            liveAlignedToCommittedTurn = true,
                        )
                    }
                    ReconciledLiveDisposition.ProvenTerminalIdle -> {
                        val idle = LiveTurnState.Idle(turnClock = aligned.committedTurnClock)
                        if (priorEntry != null) {
                            when (val applied = applyLiveTurnBaseline(priorEntry.live, idle, baselineMode)) {
                                is LiveTurnMergeResult.RebuildRequired ->
                                    return incorporateDeltaResyncLocked(
                                        cursor,
                                        corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                                        sink,
                                    )
                                is LiveTurnMergeResult.Accepted -> {
                                    if (applied.state != idle) {
                                        return incorporateDeltaResyncLocked(
                                            cursor,
                                            corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                                            sink,
                                        )
                                    }
                                }
                            }
                            liveChanges[agentId] = IdentifiedLiveTurnState(identity = aligned.identity, state = idle)
                        } else if (entryCandidate != null ||
                            termCandidate != null ||
                            verifiedIdleClock != null ||
                            hasRefresh ||
                            wasUnconfirmed ||
                            isIncomingUnconfirmed ||
                            isTurnIssued
                        ) {
                            liveChanges[agentId] = IdentifiedLiveTurnState(identity = aligned.identity, state = idle)
                        }
                    }
                    ReconciledLiveDisposition.Unconfirmed -> {
                        nextUnconfirmed.add(agentId)
                        if (baselineMode == LiveBaselineMode.Merge && priorEntry != null) {
                            val updated = when (val merged = priorEntry.projection.mergeDurable(aligned.durable)) {
                                is AgentProjectionMergeResult.Accepted -> merged.projection
                                is AgentProjectionMergeResult.Rejected ->
                                    return incorporateDeltaResyncLocked(
                                        cursor,
                                        corruptionResync(owner, confirmedWatermark, consumed.bounds, agentId),
                                        sink,
                                    )
                            }
                            nextActiveSet[agentId] = JointActiveAgent(
                                projection = updated,
                                committedTurnClock = aligned.committedTurnClock,
                                alignedWatermark = newWatermark,
                                liveAlignedToCommittedTurn = false,
                            )
                        }
                    }
                    ReconciledLiveDisposition.ColdUnchanged -> Unit
                }
            }

            val finalActiveSet = nextActiveSet.toMap()
            val finalUnconfirmed = nextUnconfirmed.toSet()
            val hasMaterialDelta = baselineMode == LiveBaselineMode.Replace ||
                consumed.hasDurableChanges ||
                !consumed.folded.isEmpty ||
                liveChanges.isNotEmpty() ||
                finalActiveSet != snapshot.activeSet ||
                finalUnconfirmed != snapshot.unconfirmedTurnAgentIds

            if (!hasMaterialDelta) {
                if (clearsLivePause && isGenerationStillActive(targetGeneration)) {
                    if (snapshot.livePausedReason != null) {
                        cursor.clearLivePausedIfGenerationMatches(targetGeneration)
                    }
                    // Reconcile LiveChangeReader to the already U12-confirmed ActiveSet on no-op barriers.
                    liveReader.confirmOwnerActiveSet(
                        owner = owner,
                        generation = targetGeneration,
                        activeEntries = finalActiveSet.toConfirmedLiveMap(),
                    )
                }
                return JointDeltaStepOutcome.NoChanges(newWatermark)
            }

            if (!checkGenerationEligibility(targetGeneration, requireLiveActive)) {
                return JointDeltaStepOutcome.ObservationUnavailable(gate.observationStatus.value)
            }
            val delta = JointWorkspaceDelta.Aligned(
                owner = owner,
                generation = targetGeneration,
                baselineMode = baselineMode,
                range = consumed.range,
                bounds = consumed.bounds,
                folded = consumed.folded,
                durableAggregates = consumed.durableAggregates,
                alignedAgents = alignedReads.toMap(),
                liveChanges = liveChanges.toMap(),
                activeSet = finalActiveSet,
                unconfirmedTurnAgentIds = finalUnconfirmed,
                observedAtMs = latestObservedAtMs,
            )

            val nextPausedReason = if (clearsLivePause) null else snapshot.livePausedReason
            return when (val incorporated = invokeIncorporateDelta(sink, delta)) {
                JointIncorporationResult.Incorporated -> {
                    cursor.commitConfirmed(
                        watermark = newWatermark,
                        generation = targetGeneration,
                        activeSet = finalActiveSet,
                        unconfirmedTurnAgentIds = finalUnconfirmed,
                        livePausedReason = nextPausedReason,
                    )
                    val liveConfirmed = if (nextPausedReason == null && isGenerationStillActive(targetGeneration)) {
                        liveReader.confirmOwnerActiveSet(
                            owner = owner,
                            generation = targetGeneration,
                            activeEntries = finalActiveSet.toConfirmedLiveMap(),
                        )
                    } else {
                        false
                    }
                    JointDeltaStepOutcome.Published(delta = delta, liveConfirmed = liveConfirmed)
                }
                is JointIncorporationResult.ResyncEmitted -> {
                    cursor.markResyncConfirmed(incorporated.reason)
                    JointDeltaStepOutcome.Resynced(
                        JointResyncSignal(
                            scope = ProjectionScope.Personal(owner),
                            reason = incorporated.reason,
                            currentWatermark = confirmedWatermark,
                            currentBounds = consumed.bounds,
                        ),
                    )
                }
                is JointIncorporationResult.Failed ->
                    JointDeltaStepOutcome.IncorporationFailed(incorporated.cause, incorporated.detail)
            }
        }

        error("Unreachable alignment round termination for owner=$owner.")
    }

    private suspend fun verifyAgentsInRedis(
        generation: LiveObservationGeneration,
        baselineMode: LiveBaselineMode,
        alignedAgents: Map<AgentId, PersonalAlignedAgentSnapshot>,
        priorActiveSet: Map<AgentId, JointActiveAgent>,
        agentIds: Set<AgentId>,
    ): RedisBatchVerifyStep {
        val outcomes = LinkedHashMap<AgentId, RedisVerifyOutcome>(agentIds.size)
        var maxObservedAtMs: Long? = null
        val sortedIds = agentIds.sortedBy { it.value }
        for (batch in sortedIds.chunked(config.liveBatchSize)) {
            currentCoroutineContext().ensureActive()
            if (!isGenerationStillActive(generation)) {
                return RedisBatchVerifyStep.GenerationInvalidated
            }
            val obsMap = turnStore.inspectLiveTurnObservations(batch)
            if (!isGenerationStillActive(generation)) {
                return RedisBatchVerifyStep.GenerationInvalidated
            }
            for (agentId in batch) {
                val aligned = alignedAgents[agentId] ?: continue
                val snapshot = obsMap[agentId]
                if (snapshot == null) {
                    outcomes[agentId] = RedisVerifyOutcome.Unconfirmed
                    continue
                }
                if (maxObservedAtMs == null || snapshot.observedAtMs > maxObservedAtMs) {
                    maxObservedAtMs = snapshot.observedAtMs
                }
                val check = snapshot.companionCheck
                if (check is LiveTurnCompanionCheck.Corrupted) {
                    gate.reportCompanionCorruption(check.reason, agentId)
                    return RedisBatchVerifyStep.CorruptionReported
                }
                val previousConfirmed = if (baselineMode == LiveBaselineMode.Replace) {
                    null
                } else {
                    priorActiveSet[agentId]?.live?.version
                }
                val outcome = resolveWithStandaloneConfirm(
                    generation = generation,
                    agentId = agentId,
                    pg = aligned.committedTurn,
                    snapshot = snapshot,
                    previousConfirmed = previousConfirmed,
                )
                when (outcome) {
                    SingleRedisVerifyStep.GenerationInvalidated ->
                        return RedisBatchVerifyStep.GenerationInvalidated
                    is SingleRedisVerifyStep.Corrupted -> {
                        gate.reportCompanionCorruption(outcome.reason, agentId)
                        return RedisBatchVerifyStep.CorruptionReported
                    }
                    is SingleRedisVerifyStep.Resolved -> outcomes[agentId] = outcome.outcome
                }
            }
        }
        return RedisBatchVerifyStep.Completed(outcomes = outcomes, maxObservedAtMs = maxObservedAtMs)
    }

    private suspend fun resolveWithStandaloneConfirm(
        generation: LiveObservationGeneration,
        agentId: AgentId,
        pg: CommittedPgTurn,
        snapshot: LiveTurnObservationSnapshot,
        previousConfirmed: LiveTurnVersion?,
    ): SingleRedisVerifyStep = when (val resolved = snapshot.resolveWith(pg, previousConfirmed)) {
        is LiveTurnResolution.Corrupted -> SingleRedisVerifyStep.Corrupted(resolved.reason)
        is LiveTurnResolution.ConfirmIssuedRequired -> {
            if (!isGenerationStillActive(generation)) {
                SingleRedisVerifyStep.GenerationInvalidated
            } else {
                val confirmed = turnStore.confirmLiveTurnIssued(
                    agentId = agentId,
                    pg = pg,
                    previousConfirmed = previousConfirmed,
                )
                if (!isGenerationStillActive(generation)) {
                    SingleRedisVerifyStep.GenerationInvalidated
                } else {
                    when (confirmed) {
                        is LiveTurnConfirmResult.Confirmed ->
                            SingleRedisVerifyStep.Resolved(RedisVerifyOutcome.Active(confirmed.liveState))
                        is LiveTurnConfirmResult.AlreadyIssued ->
                            SingleRedisVerifyStep.Resolved(RedisVerifyOutcome.Active(confirmed.liveState))
                        is LiveTurnConfirmResult.Corrupted ->
                            SingleRedisVerifyStep.Corrupted(confirmed.reason)
                        LiveTurnConfirmResult.NotFound,
                        is LiveTurnConfirmResult.Rejected,
                        -> SingleRedisVerifyStep.Resolved(RedisVerifyOutcome.Unconfirmed)
                    }
                }
            }
        }
        is LiveTurnResolution.Resolved -> when (val state = resolved.state) {
            is LiveTurnState.Active ->
                SingleRedisVerifyStep.Resolved(RedisVerifyOutcome.Active(state))
            is LiveTurnState.Idle -> {
                val outcome = if (!pg.turnOpen && !pg.cancellingHandoffPending && snapshot.isCleanlyAbsentForRecovery()) {
                    RedisVerifyOutcome.ProvenTerminalIdle
                } else {
                    RedisVerifyOutcome.Unconfirmed
                }
                SingleRedisVerifyStep.Resolved(outcome)
            }
        }
        LiveTurnResolution.RefreshPgRequired ->
            SingleRedisVerifyStep.Resolved(RedisVerifyOutcome.RefreshPg)
        is LiveTurnResolution.ProvisionalPending,
        is LiveTurnResolution.RecoveryRequired,
        LiveTurnResolution.FallbackRequired,
        -> SingleRedisVerifyStep.Resolved(RedisVerifyOutcome.Unconfirmed)
    }

    private fun isGenerationStillActive(generation: LiveObservationGeneration): Boolean {
        val status = gate.observationStatus.value
        return status is CloudLiveObservationStatus.Active &&
            status.generation == generation &&
            gate.isObservationGenerationValid(generation)
    }

    private fun checkGenerationEligibility(
        generation: LiveObservationGeneration,
        requireLiveActive: Boolean,
    ): Boolean = if (requireLiveActive) {
        isGenerationStillActive(generation)
    } else {
        gate.isObservationGenerationValid(generation)
    }

    private suspend fun <A> incorporateInitialResyncLocked(
        cursor: JointOwnerCursor,
        signal: JointResyncSignal,
        sink: JointProjectionIncorporationSink<A>,
    ): JointInitialBaselineOutcome<A> = when (val result = invokeIncorporateResync(sink, signal)) {
        JointResyncIncorporationResult.ResyncConfirmed -> {
            cursor.markResyncConfirmed(signal.reason)
            JointInitialBaselineOutcome.Resynced(signal)
        }
        is JointResyncIncorporationResult.Failed ->
            JointInitialBaselineOutcome.IncorporationFailed(result.cause, result.detail)
    }

    private suspend fun <A> incorporateDeltaResyncLocked(
        cursor: JointOwnerCursor,
        signal: JointResyncSignal,
        sink: JointProjectionIncorporationSink<A>,
    ): JointDeltaStepOutcome<A> = when (val result = invokeIncorporateResync(sink, signal)) {
        JointResyncIncorporationResult.ResyncConfirmed -> {
            cursor.markResyncConfirmed(signal.reason)
            JointDeltaStepOutcome.Resynced(signal)
        }
        is JointResyncIncorporationResult.Failed ->
            JointDeltaStepOutcome.IncorporationFailed(result.cause, result.detail)
    }

    private suspend fun <A> incorporatePureLiveResyncLocked(
        cursor: JointOwnerCursor,
        signal: JointResyncSignal,
        sink: JointProjectionIncorporationSink<A>,
    ): JointPureLiveOutcome = when (val result = invokeIncorporateResync(sink, signal)) {
        JointResyncIncorporationResult.ResyncConfirmed -> {
            cursor.markResyncConfirmed(signal.reason)
            JointPureLiveOutcome.Resynced(signal)
        }
        is JointResyncIncorporationResult.Failed ->
            JointPureLiveOutcome.IncorporationFailed(result.cause, result.detail)
    }
}

private sealed interface ReconcileRequest {
    data class PersonalConsume(
        val extraAlignedAgentIds: Set<AgentId>,
    ) : ReconcileRequest

    data class RrBarrier(
        val barrier: LiveOwnerSignal.RrBarrierRequired,
    ) : ReconcileRequest

    data class GenerationReplace(
        val signal: LiveOwnerSignal.GenerationReplaced,
    ) : ReconcileRequest
}

private sealed interface NormalizedBarrierInputs {
    data class Ready(
        val entriesById: Map<AgentId, LiveActiveEntryCandidate>,
        val terminationsById: Map<AgentId, LiveTerminationCandidate>,
        val verifiedIdleClocks: Map<AgentId, TurnClock>,
        val refreshCandidatesById: Map<AgentId, LiveRefreshPgCandidate>,
        val incomingUnconfirmedIds: Set<AgentId>,
        val extraAlignedIds: Set<AgentId>,
    ) : NormalizedBarrierInputs

    data class Conflict(
        val signal: JointResyncSignal,
    ) : NormalizedBarrierInputs
}

private sealed interface RedisVerifyOutcome {
    data class Active(val state: LiveTurnState.Active) : RedisVerifyOutcome
    data object ProvenTerminalIdle : RedisVerifyOutcome
    data object RefreshPg : RedisVerifyOutcome
    data object Unconfirmed : RedisVerifyOutcome
}

private sealed interface SingleRedisVerifyStep {
    data class Resolved(val outcome: RedisVerifyOutcome) : SingleRedisVerifyStep
    data class Corrupted(val reason: LiveTurnCompanionCorruption) : SingleRedisVerifyStep
    data object GenerationInvalidated : SingleRedisVerifyStep
}

private sealed interface RedisBatchVerifyStep {
    data class Completed(
        val outcomes: Map<AgentId, RedisVerifyOutcome>,
        val maxObservedAtMs: Long?,
    ) : RedisBatchVerifyStep

    data object GenerationInvalidated : RedisBatchVerifyStep
    data object CorruptionReported : RedisBatchVerifyStep
}

private sealed interface ReconciledLiveDisposition {
    data class AlignedActive(val state: LiveTurnState.Active) : ReconciledLiveDisposition
    data object KeepPriorAlignedActive : ReconciledLiveDisposition
    data object ProvenTerminalIdle : ReconciledLiveDisposition
    data object Unconfirmed : ReconciledLiveDisposition
    data object ColdUnchanged : ReconciledLiveDisposition
}

private fun requireCallerMatchesOwner(caller: UserContext, owner: ProjectionOwner) {
    val callerOwner = ProjectionOwner(tenantId = caller.tenantId, ownerUserId = caller.userId)
    require(callerOwner == owner) {
        "Caller owner ($callerOwner) must match JointOwnerCursor owner ($owner)."
    }
}

private fun validateBarrierOwnership(
    owner: ProjectionOwner,
    barrier: LiveOwnerSignal.RrBarrierRequired,
) {
    for (entry in barrier.entries) {
        require(entry.owner == owner) {
            "RrBarrierRequired entry ${entry.agentId} owner (${entry.owner}) must match $owner."
        }
    }
    for (term in barrier.terminations) {
        require(term.owner == owner) {
            "RrBarrierRequired termination ${term.agentId} owner (${term.owner}) must match $owner."
        }
        require(term.verifiedTurnClock.value >= term.previousActive.turnClock.value) {
            "RrBarrierRequired termination ${term.agentId} verifiedTurnClock (${term.verifiedTurnClock}) " +
                "cannot precede previousActive.turnClock (${term.previousActive.turnClock})."
        }
    }
    for (refresh in barrier.refreshPgCandidates) {
        val identity = refresh.identity
        if (identity != null) {
            require(identity.owner == owner && identity.agentId == refresh.agentId) {
                "RrBarrierRequired refresh candidate ${refresh.agentId} identity ($identity) must belong to $owner."
            }
        }
    }
}

private fun validateGenerationReplacedOwnership(
    owner: ProjectionOwner,
    signal: LiveOwnerSignal.GenerationReplaced,
) {
    for (entry in signal.activeCandidates) {
        require(entry.owner == owner) {
            "GenerationReplaced entry ${entry.agentId} owner (${entry.owner}) must match $owner."
        }
    }
    for (refresh in signal.refreshPgCandidates) {
        val identity = refresh.identity
        if (identity != null) {
            require(identity.owner == owner && identity.agentId == refresh.agentId) {
                "GenerationReplaced refresh candidate ${refresh.agentId} identity ($identity) must belong to $owner."
            }
        }
    }
}

private fun normalizeBarrierInputs(
    owner: ProjectionOwner,
    request: ReconcileRequest,
    confirmedWatermark: AgentWatermark,
): NormalizedBarrierInputs {
    val entriesById = LinkedHashMap<AgentId, LiveActiveEntryCandidate>()
    val terminationsById = LinkedHashMap<AgentId, LiveTerminationCandidate>()
    val verifiedIdleClocks = LinkedHashMap<AgentId, TurnClock>()
    val refreshCandidatesById = LinkedHashMap<AgentId, LiveRefreshPgCandidate>()
    val incomingUnconfirmedIds = LinkedHashSet<AgentId>()
    val extraAlignedIds = LinkedHashSet<AgentId>()

    fun addEntry(candidate: LiveActiveEntryCandidate): JointResyncSignal? {
        val existing = entriesById[candidate.agentId]
        if (existing == null) {
            entriesById[candidate.agentId] = candidate
            return null
        }
        if (existing.identity != candidate.identity) {
            return corruptionResync(owner, confirmedWatermark, null, candidate.agentId)
        }
        return when (val merged = mergeLiveTurnState(existing.state, candidate.state)) {
            is LiveTurnMergeResult.RebuildRequired ->
                corruptionResync(owner, confirmedWatermark, null, candidate.agentId)
            is LiveTurnMergeResult.Accepted -> {
                val winning = merged.state as? LiveTurnState.Active
                    ?: return corruptionResync(owner, confirmedWatermark, null, candidate.agentId)
                entriesById[candidate.agentId] = existing.copy(
                    state = winning,
                    observedAtMs = maxOf(existing.observedAtMs, candidate.observedAtMs),
                )
                null
            }
        }
    }

    fun addRefresh(candidate: LiveRefreshPgCandidate): JointResyncSignal? {
        val existing = refreshCandidatesById[candidate.agentId]
        if (existing == null) {
            refreshCandidatesById[candidate.agentId] = candidate
            return null
        }
        if (existing.identity != null && candidate.identity != null && existing.identity != candidate.identity) {
            return corruptionResync(owner, confirmedWatermark, null, candidate.agentId)
        }
        refreshCandidatesById[candidate.agentId] = LiveRefreshPgCandidate(
            agentId = candidate.agentId,
            identity = existing.identity ?: candidate.identity,
            reason = if (candidate.reason == LiveRefreshPgReason.PhysicallyAbsentInPg) {
                candidate.reason
            } else {
                existing.reason
            },
            observedAtMs = maxOf(existing.observedAtMs, candidate.observedAtMs),
        )
        return null
    }

    when (request) {
        is ReconcileRequest.PersonalConsume -> {
            extraAlignedIds.addAll(request.extraAlignedAgentIds)
        }
        is ReconcileRequest.RrBarrier -> {
            for (entry in request.barrier.entries) {
                addEntry(entry)?.let { return NormalizedBarrierInputs.Conflict(it) }
            }
            for (term in request.barrier.terminations) {
                val existing = terminationsById[term.agentId]
                if (existing == null) {
                    terminationsById[term.agentId] = term
                } else {
                    if (existing.identity != term.identity) {
                        return NormalizedBarrierInputs.Conflict(
                            corruptionResync(owner, confirmedWatermark, null, term.agentId),
                        )
                    }
                    val chosenClock = if (term.verifiedTurnClock.value >= existing.verifiedTurnClock.value) {
                        term.verifiedTurnClock
                    } else {
                        existing.verifiedTurnClock
                    }
                    terminationsById[term.agentId] = existing.copy(
                        verifiedTurnClock = chosenClock,
                        observedAtMs = maxOf(existing.observedAtMs, term.observedAtMs),
                    )
                }
            }
            for (refresh in request.barrier.refreshPgCandidates) {
                addRefresh(refresh)?.let { return NormalizedBarrierInputs.Conflict(it) }
            }
            incomingUnconfirmedIds.addAll(request.barrier.unconfirmedAgentIds)
        }
        is ReconcileRequest.GenerationReplace -> {
            for (entry in request.signal.activeCandidates) {
                addEntry(entry)?.let { return NormalizedBarrierInputs.Conflict(it) }
            }
            verifiedIdleClocks.putAll(request.signal.verifiedIdleClocks)
            for (refresh in request.signal.refreshPgCandidates) {
                addRefresh(refresh)?.let { return NormalizedBarrierInputs.Conflict(it) }
            }
        }
    }

    for ((agentId, entry) in entriesById) {
        val term = terminationsById[agentId]
        if (term != null && term.identity != entry.identity) {
            return NormalizedBarrierInputs.Conflict(
                corruptionResync(owner, confirmedWatermark, null, agentId),
            )
        }
        val refreshIdentity = refreshCandidatesById[agentId]?.identity
        if (refreshIdentity != null && refreshIdentity != entry.identity) {
            return NormalizedBarrierInputs.Conflict(
                corruptionResync(owner, confirmedWatermark, null, agentId),
            )
        }
    }
    for ((agentId, term) in terminationsById) {
        val refreshIdentity = refreshCandidatesById[agentId]?.identity
        if (refreshIdentity != null && refreshIdentity != term.identity) {
            return NormalizedBarrierInputs.Conflict(
                corruptionResync(owner, confirmedWatermark, null, agentId),
            )
        }
    }

    return NormalizedBarrierInputs.Ready(
        entriesById = entriesById,
        terminationsById = terminationsById,
        verifiedIdleClocks = verifiedIdleClocks,
        refreshCandidatesById = refreshCandidatesById,
        incomingUnconfirmedIds = incomingUnconfirmedIds,
        extraAlignedIds = extraAlignedIds,
    )
}

private fun collectExplicitlyDeletedAgentIds(folded: FoldedPersonalChangeBatch): Set<AgentId> {
    val deleted = LinkedHashSet<AgentId>()
    for ((agentId, change) in folded.agentChanges) {
        if (change is FoldedAgentChange.Removed) {
            deleted.add(agentId)
        }
    }
    return deleted
}

private fun collectAliveTurnIssuedAgentIds(
    entries: List<CommittedPersonalChangeEntry>,
    deletedAgentIds: Set<AgentId>,
    deletedRootIds: Set<AgentId>,
): Set<AgentId> {
    val issued = LinkedHashSet<AgentId>()
    for (entry in entries) {
        for (change in entry.changeSet.changes) {
            if (change is ProjectionChange.TurnBindingChanged) {
                val identity = change.identity
                if (identity.agentId !in deletedAgentIds && identity.rootAgentId !in deletedRootIds) {
                    issued.add(identity.agentId)
                }
            }
        }
    }
    return issued
}

private fun corruptionResync(
    owner: ProjectionOwner,
    currentWatermark: AgentWatermark,
    currentBounds: AgentWatermarkBounds?,
    conflictingAgentId: AgentId,
): JointResyncSignal = JointResyncSignal(
    scope = ProjectionScope.Personal(owner),
    reason = ProjectionResyncReason.JournalCorruption,
    currentWatermark = currentWatermark,
    currentBounds = currentBounds,
    conflictingAgentId = conflictingAgentId,
)

private fun Map<AgentId, JointActiveAgent>.toConfirmedLiveMap(): Map<AgentId, IdentifiedLiveTurnState> =
    buildMap(size) {
        for ((agentId, entry) in this@toConfirmedLiveMap) {
            put(agentId, entry.identifiedLive)
        }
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

private suspend fun <A> invokeIncorporateInitialBaseline(
    sink: JointProjectionIncorporationSink<A>,
    baseline: JointInitialBaseline<A>,
): JointIncorporationResult = try {
    sink.incorporateInitialBaseline(baseline)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    JointIncorporationResult.Failed(cause = failure, detail = failure.message)
}

private suspend fun <A> invokeIncorporateDelta(
    sink: JointProjectionIncorporationSink<A>,
    delta: JointWorkspaceDelta<A>,
): JointIncorporationResult = try {
    sink.incorporateDelta(delta)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    JointIncorporationResult.Failed(cause = failure, detail = failure.message)
}

private suspend fun <A> invokeIncorporateResync(
    sink: JointProjectionIncorporationSink<A>,
    signal: JointResyncSignal,
): JointResyncIncorporationResult = try {
    sink.incorporateResync(signal)
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: Exception) {
    JointResyncIncorporationResult.Failed(cause = failure, detail = failure.message)
}
