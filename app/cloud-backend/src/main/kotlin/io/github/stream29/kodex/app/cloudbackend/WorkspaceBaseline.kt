package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import io.github.stream29.kodex.agentturn.redis.LiveDiscoveryMaxRetainedCandidates
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentIdentity
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentProjection
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentWatermark
import io.github.stream29.kodex.app.sessioncatalog.contract.DurableAgentState
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionOwner
import io.github.stream29.kodex.app.sessioncatalog.contract.ProjectionResyncReason
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget

/** Per-downstream send queue encoded byte limit defined by §4.2 (512 KiB). */
internal const val DefaultWorkspaceBaselineDownstreamQueueMaxBytes: Int = 512 * 1024

/** Default maximum encoded bytes per baseline frame/chunk bounded by the downstream queue ceiling (§4.2). */
internal const val DefaultWorkspaceBaselineMaxChunkEncodedBytes: Int =
    DefaultWorkspaceBaselineDownstreamQueueMaxBytes

/**
 * Validated encoding and chunking budget for normalized workspace baseline construction (§4.2, §4.3).
 *
 * Every baseline frame is bounded by actual encoded bytes (via [WorkspaceBaselineFrameEncoder])
 * against both S-budget single-frame limit (`16 MiB`) and the per-downstream queue byte ceiling
 * (`512 KiB`); fixed per-entity byte estimation is never used.
 */
internal data class WorkspaceBaselineChunkBudget(
    val maxFrameEncodedBytes: Int = BusinessBudget.S.responseBytes,
    val maxDownstreamQueueBytes: Int = DefaultWorkspaceBaselineDownstreamQueueMaxBytes,
    val maxChunkEncodedBytes: Int = DefaultWorkspaceBaselineMaxChunkEncodedBytes,
    val maxActiveEntries: Int = LiveDiscoveryMaxRetainedCandidates,
    val maxChunks: Int? = null,
    val maxItemsPerChunk: Int? = null,
) {
    init {
        require(maxFrameEncodedBytes in 1..BusinessBudget.S.responseBytes) {
            "maxFrameEncodedBytes must be in 1..${BusinessBudget.S.responseBytes}, got $maxFrameEncodedBytes."
        }
        require(maxDownstreamQueueBytes in 1..maxFrameEncodedBytes) {
            "maxDownstreamQueueBytes must be in 1..$maxFrameEncodedBytes, got $maxDownstreamQueueBytes."
        }
        require(maxChunkEncodedBytes in 1..maxDownstreamQueueBytes) {
            "maxChunkEncodedBytes must be in 1..$maxDownstreamQueueBytes, got $maxChunkEncodedBytes."
        }
        require(maxActiveEntries in 1..LiveDiscoveryMaxRetainedCandidates) {
            "maxActiveEntries must be in 1..$LiveDiscoveryMaxRetainedCandidates, got $maxActiveEntries."
        }
        if (maxChunks != null) {
            require(maxChunks > 0) { "maxChunks must be positive, got $maxChunks." }
        }
        if (maxItemsPerChunk != null) {
            require(maxItemsPerChunk > 0) { "maxItemsPerChunk must be positive, got $maxItemsPerChunk." }
        }
    }

    /** Effective encoded byte cap for non-chunk baseline frames (`Resync`, `SnapshotBegin`, `SnapshotEnd`, `Ready`). */
    val maxControlFrameEncodedBytes: Int
        get() = minOf(maxFrameEncodedBytes, maxDownstreamQueueBytes)
}

/** Non-sensitive live observation pause category carried in baseline recovery markers (§3.3, §4.3). */
internal enum class WorkspaceBaselineLivePauseKind {
    GateClosed,
    AwaitingCompleteDiscovery,
    CircuitBreakerOpen,
}

/**
 * Minimal recovery markers attached to `SnapshotBegin` (§3.3 step 6, §3.5, §4.3).
 *
 * Carries strictly:
 * - [unconfirmedTurnAgentIds]: agents whose current turn discovery/termination is unproven so
 *   clients never fabricate `Idle(committedTurnClock, FINAL_SEQ)` for them;
 * - [liveObservationPaused] / [livePauseKind]: whether complete live discovery is currently paused
 *   (e.g. circuit-breaker or reconnect discovery).
 *
 * Never carries internal recovery obligations (`cancelling_handoff_pending`), work boundaries,
 * lease deadlines, failure bodies, or cold history lists.
 */
internal data class WorkspaceBaselineRecoveryFlags(
    val unconfirmedTurnAgentIds: Set<AgentId> = emptySet(),
    val liveObservationPaused: Boolean = false,
    val livePauseKind: WorkspaceBaselineLivePauseKind? = null,
) {
    init {
        if (liveObservationPaused) {
            require(livePauseKind != null) {
                "WorkspaceBaselineRecoveryFlags requires livePauseKind when liveObservationPaused is true."
            }
        } else {
            require(livePauseKind == null) {
                "WorkspaceBaselineRecoveryFlags forbids livePauseKind when liveObservationPaused is false."
            }
        }
    }

    val hasRecoveryMarkers: Boolean
        get() = unconfirmedTurnAgentIds.isNotEmpty() || liveObservationPaused
}

/**
 * One owner-scoped active agent entry carried inside [WorkspaceBaselineFrame.SnapshotChunk] (§4.3).
 *
 * Pairs complete `H`-aligned durable state `D` and confirmed active live state `L` ([projection])
 * with PG's independent [committedTurnClock] proof. Cold/idle agents are strictly excluded.
 */
internal data class WorkspaceBaselineActiveEntry(
    val projection: AgentProjection,
    val committedTurnClock: TurnClock,
) {
    init {
        val active = requireNotNull(projection.live as? LiveTurnState.Active) {
            "WorkspaceBaselineActiveEntry for ${projection.identity.agentId} requires LiveTurnState.Active, got ${projection.live}."
        }
        require(committedTurnClock.value >= active.turnClock.value) {
            "WorkspaceBaselineActiveEntry committedTurnClock ($committedTurnClock) cannot precede active turnClock (${active.turnClock})."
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
}

/** Kind discriminator for baseline frames used in typed budget rejections. */
internal enum class WorkspaceBaselineFrameKind {
    Resync,
    SnapshotBegin,
    SnapshotChunk,
    SnapshotEnd,
    Ready,
}

/**
 * Internal normalized baseline and handshake frames for §4.3 (wire/RPC serialization belongs to U14).
 *
 * Baseline snapshot frames never enter the owner's ordinary replay ring (§4.2).
 */
internal sealed interface WorkspaceBaselineFrame {
    val owner: ProjectionOwner
    val kind: WorkspaceBaselineFrameKind

    /** Optional preceding resync marker when rebuilding an invalidated or evicted subscription (§4.3). */
    data class Resync(
        override val owner: ProjectionOwner,
        val reason: ProjectionResyncReason,
    ) : WorkspaceBaselineFrame {
        override val kind: WorkspaceBaselineFrameKind
            get() = WorkspaceBaselineFrameKind.Resync
    }

    /** Opening frame declaring snapshot identity, base cursor, cut `H`, live baseline mode, and recovery markers. */
    data class SnapshotBegin(
        override val owner: ProjectionOwner,
        val snapshotId: String,
        val baseCursor: OwnerReplayCursor,
        val watermark: AgentWatermark,
        val liveBaselineMode: LiveBaselineMode,
        val recoveryFlags: WorkspaceBaselineRecoveryFlags,
    ) : WorkspaceBaselineFrame {
        init {
            require(snapshotId.isNotBlank()) { "SnapshotBegin.snapshotId must not be blank." }
            require(isValidReplayCursor(baseCursor)) { "SnapshotBegin.baseCursor is invalid: $baseCursor." }
        }

        override val kind: WorkspaceBaselineFrameKind
            get() = WorkspaceBaselineFrameKind.SnapshotBegin
    }

    /**
     * Contiguous 0-based active-set baseline chunk containing strictly owned [activeEntries] sorted
     * in strictly ascending `agentId` order (never empty, never carrying cold agents).
     */
    data class SnapshotChunk(
        override val owner: ProjectionOwner,
        val snapshotId: String,
        val index: Int,
        val activeEntries: List<WorkspaceBaselineActiveEntry>,
    ) : WorkspaceBaselineFrame {
        init {
            require(snapshotId.isNotBlank()) { "SnapshotChunk.snapshotId must not be blank." }
            require(index >= 0) { "SnapshotChunk.index must be non-negative, got $index." }
            require(activeEntries.isNotEmpty()) { "SnapshotChunk.activeEntries must not be empty." }
            var previousAgentId: Int? = null
            for (entry in activeEntries) {
                require(entry.identity.tenantId == owner.tenantId && entry.identity.ownerUserId == owner.ownerUserId) {
                    "SnapshotChunk entry ${entry.agentId} does not belong to owner=$owner."
                }
                val currentId = entry.agentId.value
                require(previousAgentId == null || currentId > previousAgentId) {
                    "SnapshotChunk activeEntries must be strictly ascending and unique by agentId."
                }
                previousAgentId = currentId
            }
        }

        override val kind: WorkspaceBaselineFrameKind
            get() = WorkspaceBaselineFrameKind.SnapshotChunk
    }

    /** Closing frame sealing [snapshotId] at exact `(baseCursor, watermark)` with complete chunk/entry totals. */
    data class SnapshotEnd(
        override val owner: ProjectionOwner,
        val snapshotId: String,
        val baseCursor: OwnerReplayCursor,
        val watermark: AgentWatermark,
        val chunkCount: Int,
        val activeEntryCount: Int,
    ) : WorkspaceBaselineFrame {
        init {
            require(snapshotId.isNotBlank()) { "SnapshotEnd.snapshotId must not be blank." }
            require(isValidReplayCursor(baseCursor)) { "SnapshotEnd.baseCursor is invalid: $baseCursor." }
            require(chunkCount >= 0) { "SnapshotEnd.chunkCount must be non-negative, got $chunkCount." }
            require(activeEntryCount >= 0) { "SnapshotEnd.activeEntryCount must be non-negative, got $activeEntryCount." }
            require((chunkCount == 0) == (activeEntryCount == 0)) {
                "SnapshotEnd chunkCount ($chunkCount) and activeEntryCount ($activeEntryCount) must both be zero or both positive."
            }
        }

        override val kind: WorkspaceBaselineFrameKind
            get() = WorkspaceBaselineFrameKind.SnapshotEnd
    }

    /**
     * Handshake readiness frame:
     * - `resumed == false`: strictly follows [SnapshotEnd] confirming [cursor] == `baseCursor`;
     * - `resumed == true`: confirms strictly the client's `requestCursor` (never advancing to tail).
     */
    data class Ready(
        override val owner: ProjectionOwner,
        val cursor: OwnerReplayCursor,
        val resumed: Boolean,
    ) : WorkspaceBaselineFrame {
        init {
            require(isValidReplayCursor(cursor)) { "Ready.cursor is invalid: $cursor." }
        }

        override val kind: WorkspaceBaselineFrameKind
            get() = WorkspaceBaselineFrameKind.Ready
    }
}

/**
 * One baseline frame paired with its real encoded payload and actual positive encoded byte length
 * produced by [WorkspaceBaselineFrameEncoder] (no fixed estimation).
 */
internal data class WorkspaceEncodedBaselineFrame<out E>(
    val frame: WorkspaceBaselineFrame,
    val encoded: E,
    val encodedBytes: Int,
) {
    init {
        require(encodedBytes > 0) {
            "WorkspaceEncodedBaselineFrame.encodedBytes must be positive, got $encodedBytes."
        }
    }
}

/**
 * Mandatory real encoding port supplied by U14/transport to measure and produce actual encoded
 * baseline frames for budget-enforced chunking (§4.2, §4.3).
 */
internal fun interface WorkspaceBaselineFrameEncoder<out E> {
    fun encode(frame: WorkspaceBaselineFrame): WorkspaceEncodedBaselineFrame<E>
}

/**
 * Normalized, budget-checked baseline frame sequence ready for direct per-downstream delivery
 * without entering the shared owner replay ring (§4.2, §4.3).
 *
 * The first subsequent `Delta` delivered after [readyFrame] must satisfy
 * `previousCursor == baseCursor` and `cursor == OwnerReplayCursor(baseCursor.streamId, baseCursor.offset + 1L)`.
 */
internal data class WorkspaceBaselinePlan<out E>(
    val owner: ProjectionOwner,
    val snapshotId: String,
    val baseCursor: OwnerReplayCursor,
    val watermark: AgentWatermark,
    val liveBaselineMode: LiveBaselineMode,
    val recoveryFlags: WorkspaceBaselineRecoveryFlags,
    val precedingResync: WorkspaceEncodedBaselineFrame<E>?,
    val beginFrame: WorkspaceEncodedBaselineFrame<E>,
    val chunkFrames: List<WorkspaceEncodedBaselineFrame<E>>,
    val endFrame: WorkspaceEncodedBaselineFrame<E>,
    val readyFrame: WorkspaceEncodedBaselineFrame<E>,
    val totalEncodedBytes: Long,
    val activeEntryCount: Int,
) {
    /** Baseline chunks are delivered directly to the target subscriber and never stored in the replay ring (§4.2). */
    val excludedFromReplayRing: Boolean
        get() = true

    val frameCount: Int
        get() = (if (precedingResync != null) 1 else 0) + 3 + chunkFrames.size

    /** Exact legal outbound handshake sequence: `[Resync] -> SnapshotBegin -> SnapshotChunk* -> SnapshotEnd -> Ready(false)`. */
    fun orderedFrames(): List<WorkspaceEncodedBaselineFrame<E>> = buildList(frameCount) {
        precedingResync?.let { add(it) }
        add(beginFrame)
        addAll(chunkFrames)
        add(endFrame)
        add(readyFrame)
    }
}

/** Fail-closed rejection reason when validating or chunking a workspace baseline (§4.2, §4.3). */
internal sealed interface WorkspaceBaselineRejection {
    data object InvalidSnapshotId : WorkspaceBaselineRejection

    data class InvalidBaseCursor(val cursor: OwnerReplayCursor) : WorkspaceBaselineRejection

    data object MissingConfirmedBaseline : WorkspaceBaselineRejection

    data class OwnerResyncPending(val reason: ProjectionResyncReason) : WorkspaceBaselineRejection

    data class LiveVersionConflictBlocked(val agentId: AgentId) : WorkspaceBaselineRejection

    data class ActiveSetExceedsLimit(
        val count: Int,
        val limit: Int,
    ) : WorkspaceBaselineRejection

    data class OwnerMismatch(
        val agentId: AgentId,
        val expectedOwner: ProjectionOwner,
        val actualOwner: ProjectionOwner,
    ) : WorkspaceBaselineRejection

    data class AgentIdKeyMismatch(
        val expectedKey: AgentId,
        val actualAgentId: AgentId,
    ) : WorkspaceBaselineRejection

    data class WatermarkMisaligned(
        val agentId: AgentId,
        val expectedWatermark: AgentWatermark,
        val actualWatermark: AgentWatermark,
    ) : WorkspaceBaselineRejection

    data class UnconfirmedAlignmentMissing(
        val agentId: AgentId,
    ) : WorkspaceBaselineRejection

    data class FrameExceedsBudget(
        val frameKind: WorkspaceBaselineFrameKind,
        val encodedBytes: Int,
        val limitBytes: Int,
    ) : WorkspaceBaselineRejection

    data class SingleItemExceedsChunkBudget(
        val agentId: AgentId,
        val encodedBytes: Int,
        val limitBytes: Int,
    ) : WorkspaceBaselineRejection

    data class ChunkCountExceedsLimit(
        val chunkCount: Int,
        val limit: Int,
    ) : WorkspaceBaselineRejection

    data class EncoderContractViolation(
        val detail: String,
    ) : WorkspaceBaselineRejection
}

/** Result of building a normalized, real-byte-budgeted workspace baseline plan. */
internal sealed interface WorkspaceBaselineBuildResult<out E> {
    data class Built<out E>(
        val plan: WorkspaceBaselinePlan<E>,
    ) : WorkspaceBaselineBuildResult<E>

    data class Rejected(
        val reason: WorkspaceBaselineRejection,
    ) : WorkspaceBaselineBuildResult<Nothing>
}

/** Rejection reason for an illegal resume/subscribe request (§4.3). */
internal enum class WorkspaceResumeRejectReason {
    MalformedCursor,
    FutureCursor,
    NoValidBaseline,
}

/** Handshake routing decision for a G168 subscribe request with optional `requestedCursor` (§4.3). */
internal sealed interface WorkspaceHandshakeDecision {
    /** Fresh subscribe: build and send `SnapshotBegin -> SnapshotChunk* -> SnapshotEnd -> Ready(baseCursor, resumed = false)`. */
    data object BuildInitialBaseline : WorkspaceHandshakeDecision

    /** Stream rotated or ring trimmed past cursor: send `Resync(reason)` followed by a full baseline snapshot. */
    data class RebuildWithResync(
        val reason: ProjectionResyncReason,
    ) : WorkspaceHandshakeDecision

    /**
     * Continuous resume allowed: send strictly `Ready(requestCursor, resumed = true)` confirming
     * only [requestCursor] (never advancing early to [tailCursor]), then replay contiguous deltas
     * starting at `previousCursor == requestCursor` (§4.3).
     */
    data class ResumeFromRequestedCursor(
        val requestCursor: OwnerReplayCursor,
        val tailCursor: OwnerReplayCursor,
    ) : WorkspaceHandshakeDecision {
        init {
            require(isValidReplayCursor(requestCursor)) {
                "ResumeFromRequestedCursor requires valid requestCursor, got $requestCursor."
            }
            require(
                tailCursor.streamId == requestCursor.streamId &&
                    tailCursor.offset >= requestCursor.offset,
            ) {
                "tailCursor ($tailCursor) must share streamId and be >= requestCursor ($requestCursor)."
            }
        }

        val pendingReplayCount: Long
            get() = tailCursor.offset - requestCursor.offset
    }

    /** Malformed cursor, future cursor ahead of tail, or subscribe without a valid confirmed baseline. */
    data class Reject(
        val reason: WorkspaceResumeRejectReason,
    ) : WorkspaceHandshakeDecision
}

/** Phase of [WorkspaceHandshakeSequence] tracking strict §4.3 handshake and continuity ordering. */
internal enum class WorkspaceHandshakePhase {
    AwaitingResync,
    AwaitingSnapshotBegin,
    ReceivingSnapshotChunks,
    AwaitingReadyAfterSnapshot,
    AwaitingResumeReady,
    Streaming,
}

/** Fail-closed handshake or stream continuity violation (§4.3). */
internal sealed interface WorkspaceHandshakeViolation {
    data class OwnerMismatch(
        val expectedOwner: ProjectionOwner,
        val actualOwner: ProjectionOwner,
    ) : WorkspaceHandshakeViolation

    data class UnexpectedFrameOrder(
        val phase: WorkspaceHandshakePhase,
        val received: String,
    ) : WorkspaceHandshakeViolation

    data class SnapshotIdMismatch(
        val expectedSnapshotId: String,
        val actualSnapshotId: String,
    ) : WorkspaceHandshakeViolation

    data class ChunkIndexConflictOrGap(
        val expectedIndex: Int,
        val actualIndex: Int,
    ) : WorkspaceHandshakeViolation

    data class DuplicateActiveEntryInSnapshot(
        val agentId: AgentId,
    ) : WorkspaceHandshakeViolation

    data class ActiveSetExceedsLimit(
        val count: Int,
        val limit: Int,
    ) : WorkspaceHandshakeViolation

    data class SnapshotMetadataMismatch(
        val detail: String,
    ) : WorkspaceHandshakeViolation

    data class ChunkCountMismatch(
        val expectedChunkCount: Int,
        val actualChunkCount: Int,
    ) : WorkspaceHandshakeViolation

    data class ActiveEntryCountMismatch(
        val expectedActiveEntryCount: Int,
        val actualActiveEntryCount: Int,
    ) : WorkspaceHandshakeViolation

    data class UnexpectedReadyMode(
        val expectedResumed: Boolean,
        val actualResumed: Boolean,
    ) : WorkspaceHandshakeViolation

    data class ReadyCursorMismatch(
        val expectedCursor: OwnerReplayCursor,
        val actualCursor: OwnerReplayCursor,
    ) : WorkspaceHandshakeViolation

    data class DiscontinuousDeltaCursor(
        val expectedPreviousCursor: OwnerReplayCursor,
        val actualPreviousCursor: OwnerReplayCursor,
        val actualCursor: OwnerReplayCursor,
    ) : WorkspaceHandshakeViolation

    /** Stream ended before any valid first business frame was committed (§4.3: zero-frame EOF is unavailable). */
    data object ZeroFrameEof : WorkspaceHandshakeViolation

    /** Stream ended mid-handshake before completing `SnapshotEnd` and `Ready` (§4.3). */
    data class IncompleteHandshake(
        val phase: WorkspaceHandshakePhase,
    ) : WorkspaceHandshakeViolation
}

/** Atomic result of checking one frame, delta, or EOF transition on [WorkspaceHandshakeSequence]. */
internal sealed interface WorkspaceHandshakeStepResult {
    data object Accepted : WorkspaceHandshakeStepResult

    data class Rejected(
        val violation: WorkspaceHandshakeViolation,
    ) : WorkspaceHandshakeStepResult
}

/** Validates raw cursor fields before constructing an [OwnerReplayCursor], returning `null` if malformed. */
internal fun validOwnerReplayCursorOrNull(
    streamId: String,
    offset: Long,
): OwnerReplayCursor? {
    if (streamId.isBlank() || offset < 0L) return null
    return OwnerReplayCursor(streamId, offset)
}

/**
 * Evaluates a G168 subscribe request's optional [requestedCursor] against the owner observer's
 * current baseline validity, active [currentStreamId], and continuous replay window
 * `[minResumableOffset, tailOffset]` (§4.3).
 *
 * - Rejects malformed cursors, future cursors (`offset > tailOffset`), and subscriptions when no
 *   valid baseline exists (`Ready(true)` is never accepted without a valid baseline).
 * - Forces explicit rebuild with [ProjectionResyncReason.ReplayUnavailable] on stream/replica
 *   rotation (`streamId != currentStreamId`) or ring eviction (`offset < minResumableOffset`).
 * - Permits `Ready(requestCursor, resumed = true)` strictly at [requestedCursor], never advancing
 *   confirmation early to `tailOffset`.
 */
internal fun evaluateWorkspaceHandshake(
    requestedCursor: OwnerReplayCursor?,
    hasValidBaseline: Boolean,
    currentStreamId: String?,
    minResumableOffset: Long,
    tailOffset: Long,
): WorkspaceHandshakeDecision {
    if (requestedCursor != null && !isValidReplayCursor(requestedCursor)) {
        return WorkspaceHandshakeDecision.Reject(WorkspaceResumeRejectReason.MalformedCursor)
    }
    if (!hasValidBaseline || currentStreamId == null || currentStreamId.isBlank()) {
        return WorkspaceHandshakeDecision.Reject(WorkspaceResumeRejectReason.NoValidBaseline)
    }
    require(minResumableOffset >= 0L) {
        "minResumableOffset must be non-negative, got $minResumableOffset."
    }
    require(tailOffset >= minResumableOffset) {
        "tailOffset ($tailOffset) must be >= minResumableOffset ($minResumableOffset)."
    }
    if (requestedCursor == null) {
        return WorkspaceHandshakeDecision.BuildInitialBaseline
    }
    if (requestedCursor.streamId != currentStreamId) {
        return WorkspaceHandshakeDecision.RebuildWithResync(ProjectionResyncReason.ReplayUnavailable)
    }
    if (requestedCursor.offset > tailOffset) {
        return WorkspaceHandshakeDecision.Reject(WorkspaceResumeRejectReason.FutureCursor)
    }
    if (requestedCursor.offset < minResumableOffset) {
        return WorkspaceHandshakeDecision.RebuildWithResync(ProjectionResyncReason.ReplayUnavailable)
    }
    return WorkspaceHandshakeDecision.ResumeFromRequestedCursor(
        requestCursor = requestedCursor,
        tailCursor = OwnerReplayCursor(currentStreamId, tailOffset),
    )
}

/**
 * Normalized baseline planner and real-byte-budgeted chunker (§3.3, §3.5, §4.2, §4.3).
 *
 * Extracts strictly the owner's complete `H`-aligned `ActiveSet` `(D, L)` + `committedTurnClock`,
 * cut `H`, `LiveBaselineMode`, and necessary recovery markers from [JointInitialBaseline] or
 * [JointOwnerSnapshot]; never emits cold history, never estimates bytes with fixed constants, and
 * never inserts baseline chunks into any replay ring.
 */
internal object WorkspaceBaselinePlanner {
    /**
     * Builds a normalized baseline plan directly from a U11 [JointInitialBaseline] cut without
     * including cold agents (`alignedAgents` / `verifiedIdleClocks`) or U13 durable aggregates.
     */
    fun <E> buildFromInitialBaseline(
        baseline: JointInitialBaseline<*>,
        snapshotId: String,
        baseCursor: OwnerReplayCursor,
        encoder: WorkspaceBaselineFrameEncoder<E>,
        liveBaselineMode: LiveBaselineMode = baseline.generation.baselineMode,
        precedingResyncReason: ProjectionResyncReason? = null,
        budget: WorkspaceBaselineChunkBudget = WorkspaceBaselineChunkBudget(),
    ): WorkspaceBaselineBuildResult<E> = buildValidatedBaseline(
        owner = baseline.owner,
        snapshotId = snapshotId,
        baseCursor = baseCursor,
        watermark = baseline.watermark,
        liveBaselineMode = liveBaselineMode,
        activeSet = baseline.activeSet,
        unconfirmedTurnAgentIds = baseline.unconfirmedTurnAgentIds,
        livePausedReason = null,
        precedingResyncReason = precedingResyncReason,
        encoder = encoder,
        budget = budget,
    )

    /**
     * Builds a normalized baseline plan directly from a confirmed U11 [JointOwnerSnapshot] for a
     * newly attaching or resyncing downstream subscriber at [baseCursor].
     *
     * Fails closed if the owner has no confirmed baseline, has an unrecovered `pendingResyncReason`,
     * is blocked by `VersionConflictRebuildRequired`, or holds any misaligned/cross-owner entry.
     */
    fun <E> buildFromOwnerSnapshot(
        snapshot: JointOwnerSnapshot,
        snapshotId: String,
        baseCursor: OwnerReplayCursor,
        encoder: WorkspaceBaselineFrameEncoder<E>,
        liveBaselineMode: LiveBaselineMode? = null,
        precedingResyncReason: ProjectionResyncReason? = null,
        budget: WorkspaceBaselineChunkBudget = WorkspaceBaselineChunkBudget(),
    ): WorkspaceBaselineBuildResult<E> {
        val pendingResync = snapshot.pendingResyncReason
        if (pendingResync != null) {
            return WorkspaceBaselineBuildResult.Rejected(WorkspaceBaselineRejection.OwnerResyncPending(pendingResync))
        }
        val watermark = snapshot.watermark
            ?: return WorkspaceBaselineBuildResult.Rejected(WorkspaceBaselineRejection.MissingConfirmedBaseline)
        val generation = snapshot.generation
            ?: return WorkspaceBaselineBuildResult.Rejected(WorkspaceBaselineRejection.MissingConfirmedBaseline)
        return buildValidatedBaseline(
            owner = snapshot.owner,
            snapshotId = snapshotId,
            baseCursor = baseCursor,
            watermark = watermark,
            liveBaselineMode = liveBaselineMode ?: generation.baselineMode,
            activeSet = snapshot.activeSet,
            unconfirmedTurnAgentIds = snapshot.unconfirmedTurnAgentIds,
            livePausedReason = snapshot.livePausedReason,
            precedingResyncReason = precedingResyncReason,
            encoder = encoder,
            budget = budget,
        )
    }

    /**
     * Encodes the exact resume `Ready(requestCursor, resumed = true)` frame using [encoder] and
     * verifies it fits within [WorkspaceBaselineChunkBudget.maxControlFrameEncodedBytes].
     *
     * Confirms strictly [decision.requestCursor] and never advances early to `decision.tailCursor`.
     */
    fun <E> encodeResumeReady(
        owner: ProjectionOwner,
        decision: WorkspaceHandshakeDecision.ResumeFromRequestedCursor,
        encoder: WorkspaceBaselineFrameEncoder<E>,
        budget: WorkspaceBaselineChunkBudget = WorkspaceBaselineChunkBudget(),
    ): WorkspaceResumeReadyResult<E> {
        val frame = WorkspaceBaselineFrame.Ready(
            owner = owner,
            cursor = decision.requestCursor,
            resumed = true,
        )
        return when (val encoded = encodeBoundedFrame(frame, budget.maxControlFrameEncodedBytes, encoder)) {
            is FrameEncodeOutcome.Encoded -> WorkspaceResumeReadyResult.Ready(encoded.frame)
            is FrameEncodeOutcome.Rejected -> WorkspaceResumeReadyResult.Rejected(encoded.reason)
        }
    }

    private fun <E> buildValidatedBaseline(
        owner: ProjectionOwner,
        snapshotId: String,
        baseCursor: OwnerReplayCursor,
        watermark: AgentWatermark,
        liveBaselineMode: LiveBaselineMode,
        activeSet: Map<AgentId, JointActiveAgent>,
        unconfirmedTurnAgentIds: Set<AgentId>,
        livePausedReason: LiveObservationPauseReason?,
        precedingResyncReason: ProjectionResyncReason?,
        encoder: WorkspaceBaselineFrameEncoder<E>,
        budget: WorkspaceBaselineChunkBudget,
    ): WorkspaceBaselineBuildResult<E> {
        if (snapshotId.isBlank()) {
            return WorkspaceBaselineBuildResult.Rejected(WorkspaceBaselineRejection.InvalidSnapshotId)
        }
        if (!isValidReplayCursor(baseCursor)) {
            return WorkspaceBaselineBuildResult.Rejected(WorkspaceBaselineRejection.InvalidBaseCursor(baseCursor))
        }
        if (activeSet.size > budget.maxActiveEntries) {
            return WorkspaceBaselineBuildResult.Rejected(
                WorkspaceBaselineRejection.ActiveSetExceedsLimit(
                    count = activeSet.size,
                    limit = budget.maxActiveEntries,
                ),
            )
        }

        val pauseKind = when (livePausedReason) {
            null -> null
            LiveObservationPauseReason.GateClosed -> WorkspaceBaselineLivePauseKind.GateClosed
            is LiveObservationPauseReason.AwaitingCompleteDiscovery ->
                WorkspaceBaselineLivePauseKind.AwaitingCompleteDiscovery
            is LiveObservationPauseReason.CircuitBreakerOpen ->
                WorkspaceBaselineLivePauseKind.CircuitBreakerOpen
            is LiveObservationPauseReason.VersionConflictRebuildRequired ->
                return WorkspaceBaselineBuildResult.Rejected(
                    WorkspaceBaselineRejection.LiveVersionConflictBlocked(livePausedReason.agentId),
                )
        }

        val canonicalUnconfirmed = unconfirmedTurnAgentIds
            .sortedBy { it.value }
            .toCollection(LinkedHashSet(unconfirmedTurnAgentIds.size))

        val validatedEntries = ArrayList<WorkspaceBaselineActiveEntry>(activeSet.size)
        for ((keyAgentId, activeAgent) in activeSet) {
            val actualAgentId = activeAgent.agentId
            if (keyAgentId != actualAgentId) {
                return WorkspaceBaselineBuildResult.Rejected(
                    WorkspaceBaselineRejection.AgentIdKeyMismatch(
                        expectedKey = keyAgentId,
                        actualAgentId = actualAgentId,
                    ),
                )
            }
            val actualOwner = ProjectionOwner(
                tenantId = activeAgent.identity.tenantId,
                ownerUserId = activeAgent.identity.ownerUserId,
            )
            if (actualOwner != owner) {
                return WorkspaceBaselineBuildResult.Rejected(
                    WorkspaceBaselineRejection.OwnerMismatch(
                        agentId = actualAgentId,
                        expectedOwner = owner,
                        actualOwner = actualOwner,
                    ),
                )
            }
            if (activeAgent.alignedWatermark != watermark) {
                return WorkspaceBaselineBuildResult.Rejected(
                    WorkspaceBaselineRejection.WatermarkMisaligned(
                        agentId = actualAgentId,
                        expectedWatermark = watermark,
                        actualWatermark = activeAgent.alignedWatermark,
                    ),
                )
            }
            if (!activeAgent.liveAlignedToCommittedTurn && actualAgentId !in canonicalUnconfirmed) {
                return WorkspaceBaselineBuildResult.Rejected(
                    WorkspaceBaselineRejection.UnconfirmedAlignmentMissing(actualAgentId),
                )
            }
            validatedEntries.add(
                WorkspaceBaselineActiveEntry(
                    projection = activeAgent.projection,
                    committedTurnClock = activeAgent.committedTurnClock,
                ),
            )
        }
        validatedEntries.sortBy { it.agentId.value }

        val recoveryFlags = WorkspaceBaselineRecoveryFlags(
            unconfirmedTurnAgentIds = canonicalUnconfirmed.toSet(),
            liveObservationPaused = pauseKind != null,
            livePauseKind = pauseKind,
        )

        val controlMaxBytes = budget.maxControlFrameEncodedBytes
        val encodedResync = if (precedingResyncReason != null) {
            val resyncFrame = WorkspaceBaselineFrame.Resync(owner = owner, reason = precedingResyncReason)
            when (val res = encodeBoundedFrame(resyncFrame, controlMaxBytes, encoder)) {
                is FrameEncodeOutcome.Encoded -> res.frame
                is FrameEncodeOutcome.Rejected -> return WorkspaceBaselineBuildResult.Rejected(res.reason)
            }
        } else {
            null
        }

        val beginFrame = WorkspaceBaselineFrame.SnapshotBegin(
            owner = owner,
            snapshotId = snapshotId,
            baseCursor = baseCursor,
            watermark = watermark,
            liveBaselineMode = liveBaselineMode,
            recoveryFlags = recoveryFlags,
        )
        val encodedBegin = when (val res = encodeBoundedFrame(beginFrame, controlMaxBytes, encoder)) {
            is FrameEncodeOutcome.Encoded -> res.frame
            is FrameEncodeOutcome.Rejected -> return WorkspaceBaselineBuildResult.Rejected(res.reason)
        }

        val encodedChunks = when (
            val packed = packActiveChunksByActualBytes(
                owner = owner,
                snapshotId = snapshotId,
                sortedEntries = validatedEntries,
                encoder = encoder,
                budget = budget,
            )
        ) {
            is ChunkPackOutcome.Packed -> packed.chunks
            is ChunkPackOutcome.Rejected -> return WorkspaceBaselineBuildResult.Rejected(packed.reason)
        }

        val endFrame = WorkspaceBaselineFrame.SnapshotEnd(
            owner = owner,
            snapshotId = snapshotId,
            baseCursor = baseCursor,
            watermark = watermark,
            chunkCount = encodedChunks.size,
            activeEntryCount = validatedEntries.size,
        )
        val encodedEnd = when (val res = encodeBoundedFrame(endFrame, controlMaxBytes, encoder)) {
            is FrameEncodeOutcome.Encoded -> res.frame
            is FrameEncodeOutcome.Rejected -> return WorkspaceBaselineBuildResult.Rejected(res.reason)
        }

        val readyFrame = WorkspaceBaselineFrame.Ready(
            owner = owner,
            cursor = baseCursor,
            resumed = false,
        )
        val encodedReady = when (val res = encodeBoundedFrame(readyFrame, controlMaxBytes, encoder)) {
            is FrameEncodeOutcome.Encoded -> res.frame
            is FrameEncodeOutcome.Rejected -> return WorkspaceBaselineBuildResult.Rejected(res.reason)
        }

        var totalBytes = (encodedResync?.encodedBytes?.toLong() ?: 0L) +
            encodedBegin.encodedBytes.toLong() +
            encodedEnd.encodedBytes.toLong() +
            encodedReady.encodedBytes.toLong()
        for (chunk in encodedChunks) {
            totalBytes += chunk.encodedBytes.toLong()
        }

        return WorkspaceBaselineBuildResult.Built(
            WorkspaceBaselinePlan(
                owner = owner,
                snapshotId = snapshotId,
                baseCursor = baseCursor,
                watermark = watermark,
                liveBaselineMode = liveBaselineMode,
                recoveryFlags = recoveryFlags,
                precedingResync = encodedResync,
                beginFrame = encodedBegin,
                chunkFrames = encodedChunks,
                endFrame = encodedEnd,
                readyFrame = encodedReady,
                totalEncodedBytes = totalBytes,
                activeEntryCount = validatedEntries.size,
            ),
        )
    }

    private fun <E> packActiveChunksByActualBytes(
        owner: ProjectionOwner,
        snapshotId: String,
        sortedEntries: List<WorkspaceBaselineActiveEntry>,
        encoder: WorkspaceBaselineFrameEncoder<E>,
        budget: WorkspaceBaselineChunkBudget,
    ): ChunkPackOutcome<E> {
        if (sortedEntries.isEmpty()) {
            return ChunkPackOutcome.Packed(emptyList())
        }
        val chunks = ArrayList<WorkspaceEncodedBaselineFrame<E>>()
        var start = 0
        val maxChunkBytes = budget.maxChunkEncodedBytes
        val maxChunks = budget.maxChunks
        val maxItemsPerChunk = budget.maxItemsPerChunk

        while (start < sortedEntries.size) {
            if (maxChunks != null && chunks.size >= maxChunks) {
                return ChunkPackOutcome.Rejected(
                    WorkspaceBaselineRejection.ChunkCountExceedsLimit(
                        chunkCount = chunks.size + 1,
                        limit = maxChunks,
                    ),
                )
            }
            val chunkIndex = chunks.size
            val windowLimit = if (maxItemsPerChunk != null) {
                minOf(sortedEntries.size, start + maxItemsPerChunk)
            } else {
                sortedEntries.size
            }

            // Fast path: attempt the full remaining window in one real encode call.
            val fullEncoded = when (
                val res = encodeChunkSlice(owner, snapshotId, chunkIndex, sortedEntries, start, windowLimit, encoder)
            ) {
                is RawEncodeOutcome.Encoded -> res.frame
                is RawEncodeOutcome.ContractViolation -> return ChunkPackOutcome.Rejected(res.reason)
            }
            if (fullEncoded.encodedBytes <= maxChunkBytes) {
                chunks.add(fullEncoded)
                start = windowLimit
                continue
            }
            if (windowLimit == start + 1) {
                return ChunkPackOutcome.Rejected(
                    WorkspaceBaselineRejection.SingleItemExceedsChunkBudget(
                        agentId = sortedEntries[start].agentId,
                        encodedBytes = fullEncoded.encodedBytes,
                        limitBytes = maxChunkBytes,
                    ),
                )
            }

            // Verify the single item at [start] fits, then gallop + binary search exact maximal prefix.
            val singleEncoded = when (
                val res = encodeChunkSlice(owner, snapshotId, chunkIndex, sortedEntries, start, start + 1, encoder)
            ) {
                is RawEncodeOutcome.Encoded -> res.frame
                is RawEncodeOutcome.ContractViolation -> return ChunkPackOutcome.Rejected(res.reason)
            }
            if (singleEncoded.encodedBytes > maxChunkBytes) {
                return ChunkPackOutcome.Rejected(
                    WorkspaceBaselineRejection.SingleItemExceedsChunkBudget(
                        agentId = sortedEntries[start].agentId,
                        encodedBytes = singleEncoded.encodedBytes,
                        limitBytes = maxChunkBytes,
                    ),
                )
            }

            var bestEnd = start + 1
            var bestEncoded = singleEncoded
            var failEnd = windowLimit
            var step = 2
            while (step < failEnd - start) {
                val probeEnd = start + step
                val probeEncoded = when (
                    val res = encodeChunkSlice(owner, snapshotId, chunkIndex, sortedEntries, start, probeEnd, encoder)
                ) {
                    is RawEncodeOutcome.Encoded -> res.frame
                    is RawEncodeOutcome.ContractViolation -> return ChunkPackOutcome.Rejected(res.reason)
                }
                if (probeEncoded.encodedBytes <= maxChunkBytes) {
                    bestEnd = probeEnd
                    bestEncoded = probeEncoded
                    if (step > Int.MAX_VALUE / 2) break
                    step *= 2
                } else {
                    failEnd = probeEnd
                    break
                }
            }

            while (bestEnd + 1 < failEnd) {
                val mid = bestEnd + (failEnd - bestEnd) / 2
                val midEncoded = when (
                    val res = encodeChunkSlice(owner, snapshotId, chunkIndex, sortedEntries, start, mid, encoder)
                ) {
                    is RawEncodeOutcome.Encoded -> res.frame
                    is RawEncodeOutcome.ContractViolation -> return ChunkPackOutcome.Rejected(res.reason)
                }
                if (midEncoded.encodedBytes <= maxChunkBytes) {
                    bestEnd = mid
                    bestEncoded = midEncoded
                } else {
                    failEnd = mid
                }
            }

            chunks.add(bestEncoded)
            start = bestEnd
        }
        return ChunkPackOutcome.Packed(chunks.toList())
    }

    private fun <E> encodeChunkSlice(
        owner: ProjectionOwner,
        snapshotId: String,
        chunkIndex: Int,
        sortedEntries: List<WorkspaceBaselineActiveEntry>,
        fromIndex: Int,
        toIndex: Int,
        encoder: WorkspaceBaselineFrameEncoder<E>,
    ): RawEncodeOutcome<E> {
        val chunk = WorkspaceBaselineFrame.SnapshotChunk(
            owner = owner,
            snapshotId = snapshotId,
            index = chunkIndex,
            activeEntries = sortedEntries.subList(fromIndex, toIndex).toList(),
        )
        val encoded = encoder.encode(chunk)
        if (encoded.frame != chunk) {
            return RawEncodeOutcome.ContractViolation(
                WorkspaceBaselineRejection.EncoderContractViolation(
                    "WorkspaceBaselineFrameEncoder returned mismatched frame for SnapshotChunk(index=$chunkIndex).",
                ),
            )
        }
        return RawEncodeOutcome.Encoded(encoded)
    }

    private fun <E> encodeBoundedFrame(
        frame: WorkspaceBaselineFrame,
        limitBytes: Int,
        encoder: WorkspaceBaselineFrameEncoder<E>,
    ): FrameEncodeOutcome<E> {
        val encoded = encoder.encode(frame)
        if (encoded.frame != frame) {
            return FrameEncodeOutcome.Rejected(
                WorkspaceBaselineRejection.EncoderContractViolation(
                    "WorkspaceBaselineFrameEncoder returned mismatched frame for ${frame.kind}.",
                ),
            )
        }
        if (encoded.encodedBytes > limitBytes) {
            return FrameEncodeOutcome.Rejected(
                WorkspaceBaselineRejection.FrameExceedsBudget(
                    frameKind = frame.kind,
                    encodedBytes = encoded.encodedBytes,
                    limitBytes = limitBytes,
                ),
            )
        }
        return FrameEncodeOutcome.Encoded(encoded)
    }
}

/** Result of encoding the resume `Ready(requestCursor, resumed = true)` frame under budget. */
internal sealed interface WorkspaceResumeReadyResult<out E> {
    data class Ready<out E>(
        val frame: WorkspaceEncodedBaselineFrame<E>,
    ) : WorkspaceResumeReadyResult<E>

    data class Rejected(
        val reason: WorkspaceBaselineRejection,
    ) : WorkspaceResumeReadyResult<Nothing>
}

/**
 * Single-stream stateful §4.3 handshake and contiguous-delta ordering verifier.
 *
 * Enforces:
 * - Fresh/rebuild order: `[Resync] -> SnapshotBegin -> SnapshotChunk(0..N-1) -> SnapshotEnd -> Ready(baseCursor, resumed = false) -> contiguous Delta*`;
 * - Resume order: `Ready(requestCursor, resumed = true) -> contiguous Delta*` confirming strictly `requestCursor`;
 * - Mid-stream `Resync` revokes prior cursor continuity until a complete replacement snapshot reaches `Ready(false)`;
 * - No HTTP 200 / keepalive before the first valid business frame, and zero-frame / incomplete-handshake EOF rejection.
 */
internal class WorkspaceHandshakeSequence private constructor(
    val owner: ProjectionOwner,
    initialPhase: WorkspaceHandshakePhase,
    private val expectedResumeCursor: OwnerReplayCursor?,
    private val maxActiveEntries: Int,
) {
    var phase: WorkspaceHandshakePhase = initialPhase
        private set

    /** True once the first valid business frame has been accepted (HTTP 200 & keepalive gate, §4.3). */
    var hasCommittedFirstBusinessFrame: Boolean = false
        private set

    /** Keepalive is forbidden before the first valid business frame is committed (§4.3). */
    val canEmitKeepalive: Boolean
        get() = hasCommittedFirstBusinessFrame

    val isReady: Boolean
        get() = phase == WorkspaceHandshakePhase.Streaming

    /** Confirmed continuity cursor; non-null strictly in [WorkspaceHandshakePhase.Streaming]. */
    var confirmedCursor: OwnerReplayCursor? = null
        private set

    var lastBaselineWatermark: AgentWatermark? = null
        private set

    var lastLiveBaselineMode: LiveBaselineMode? = null
        private set

    private var inFlightSnapshot: InFlightSnapshotState? = null

    /** Validates and advances handshake state on one [WorkspaceBaselineFrame] without mutating on rejection. */
    fun acceptBaselineFrame(frame: WorkspaceBaselineFrame): WorkspaceHandshakeStepResult {
        if (frame.owner != owner) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.OwnerMismatch(
                    expectedOwner = owner,
                    actualOwner = frame.owner,
                ),
            )
        }
        return when (frame) {
            is WorkspaceBaselineFrame.Resync -> acceptResync(frame)
            is WorkspaceBaselineFrame.SnapshotBegin -> acceptSnapshotBegin(frame)
            is WorkspaceBaselineFrame.SnapshotChunk -> acceptSnapshotChunk(frame)
            is WorkspaceBaselineFrame.SnapshotEnd -> acceptSnapshotEnd(frame)
            is WorkspaceBaselineFrame.Ready -> acceptReady(frame)
        }
    }

    /**
     * Validates and advances cursor continuity on a post-Ready `Delta` frame (§4.3).
     *
     * Requires [phase] == [WorkspaceHandshakePhase.Streaming], matching [owner],
     * `previousCursor == confirmedCursor`, and `cursor == (confirmedCursor.streamId, confirmedCursor.offset + 1)`.
     */
    fun acceptDelta(
        owner: ProjectionOwner,
        previousCursor: OwnerReplayCursor,
        cursor: OwnerReplayCursor,
    ): WorkspaceHandshakeStepResult {
        if (owner != this.owner) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.OwnerMismatch(
                    expectedOwner = this.owner,
                    actualOwner = owner,
                ),
            )
        }
        if (phase != WorkspaceHandshakePhase.Streaming) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.UnexpectedFrameOrder(
                    phase = phase,
                    received = "Delta",
                ),
            )
        }
        val expectedPrevious = checkNotNull(confirmedCursor)
        val continuous = previousCursor.samePositionAs(expectedPrevious) &&
            isImmediateSuccessorCursor(previous = expectedPrevious, next = cursor)
        if (!continuous) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.DiscontinuousDeltaCursor(
                    expectedPreviousCursor = expectedPrevious,
                    actualPreviousCursor = previousCursor,
                    actualCursor = cursor,
                ),
            )
        }
        confirmedCursor = cursor
        return WorkspaceHandshakeStepResult.Accepted
    }

    /** Validates stream termination (EOF): zero-frame EOF and incomplete handshakes are illegal (§4.3). */
    fun validateEndOfStream(): WorkspaceHandshakeStepResult = when {
        !hasCommittedFirstBusinessFrame ->
            WorkspaceHandshakeStepResult.Rejected(WorkspaceHandshakeViolation.ZeroFrameEof)
        phase != WorkspaceHandshakePhase.Streaming ->
            WorkspaceHandshakeStepResult.Rejected(WorkspaceHandshakeViolation.IncompleteHandshake(phase))
        else -> WorkspaceHandshakeStepResult.Accepted
    }

    private fun acceptResync(frame: WorkspaceBaselineFrame.Resync): WorkspaceHandshakeStepResult {
        if (phase != WorkspaceHandshakePhase.AwaitingResync && phase != WorkspaceHandshakePhase.Streaming) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.UnexpectedFrameOrder(
                    phase = phase,
                    received = frame.kind.name,
                ),
            )
        }
        hasCommittedFirstBusinessFrame = true
        confirmedCursor = null
        inFlightSnapshot = null
        phase = WorkspaceHandshakePhase.AwaitingSnapshotBegin
        return WorkspaceHandshakeStepResult.Accepted
    }

    private fun acceptSnapshotBegin(frame: WorkspaceBaselineFrame.SnapshotBegin): WorkspaceHandshakeStepResult {
        if (phase != WorkspaceHandshakePhase.AwaitingSnapshotBegin) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.UnexpectedFrameOrder(
                    phase = phase,
                    received = frame.kind.name,
                ),
            )
        }
        hasCommittedFirstBusinessFrame = true
        inFlightSnapshot = InFlightSnapshotState(
            snapshotId = frame.snapshotId,
            baseCursor = frame.baseCursor,
            watermark = frame.watermark,
            liveBaselineMode = frame.liveBaselineMode,
        )
        phase = WorkspaceHandshakePhase.ReceivingSnapshotChunks
        return WorkspaceHandshakeStepResult.Accepted
    }

    private fun acceptSnapshotChunk(frame: WorkspaceBaselineFrame.SnapshotChunk): WorkspaceHandshakeStepResult {
        if (phase != WorkspaceHandshakePhase.ReceivingSnapshotChunks) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.UnexpectedFrameOrder(
                    phase = phase,
                    received = frame.kind.name,
                ),
            )
        }
        val active = checkNotNull(inFlightSnapshot)
        if (frame.snapshotId != active.snapshotId) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.SnapshotIdMismatch(
                    expectedSnapshotId = active.snapshotId,
                    actualSnapshotId = frame.snapshotId,
                ),
            )
        }
        if (frame.index != active.nextChunkIndex) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.ChunkIndexConflictOrGap(
                    expectedIndex = active.nextChunkIndex,
                    actualIndex = frame.index,
                ),
            )
        }
        val projectedCount = active.seenActiveIds.size + frame.activeEntries.size
        if (projectedCount > maxActiveEntries) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.ActiveSetExceedsLimit(
                    count = projectedCount,
                    limit = maxActiveEntries,
                ),
            )
        }
        for (entry in frame.activeEntries) {
            if (entry.agentId in active.seenActiveIds) {
                return WorkspaceHandshakeStepResult.Rejected(
                    WorkspaceHandshakeViolation.DuplicateActiveEntryInSnapshot(entry.agentId),
                )
            }
        }
        for (entry in frame.activeEntries) {
            active.seenActiveIds.add(entry.agentId)
        }
        active.nextChunkIndex += 1
        return WorkspaceHandshakeStepResult.Accepted
    }

    private fun acceptSnapshotEnd(frame: WorkspaceBaselineFrame.SnapshotEnd): WorkspaceHandshakeStepResult {
        if (phase != WorkspaceHandshakePhase.ReceivingSnapshotChunks) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.UnexpectedFrameOrder(
                    phase = phase,
                    received = frame.kind.name,
                ),
            )
        }
        val active = checkNotNull(inFlightSnapshot)
        if (frame.snapshotId != active.snapshotId) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.SnapshotIdMismatch(
                    expectedSnapshotId = active.snapshotId,
                    actualSnapshotId = frame.snapshotId,
                ),
            )
        }
        if (!frame.baseCursor.samePositionAs(active.baseCursor)) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.SnapshotMetadataMismatch(
                    "SnapshotEnd baseCursor (${frame.baseCursor}) != SnapshotBegin baseCursor (${active.baseCursor}).",
                ),
            )
        }
        if (frame.watermark != active.watermark) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.SnapshotMetadataMismatch(
                    "SnapshotEnd watermark (${frame.watermark}) != SnapshotBegin watermark (${active.watermark}).",
                ),
            )
        }
        if (frame.chunkCount != active.nextChunkIndex) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.ChunkCountMismatch(
                    expectedChunkCount = active.nextChunkIndex,
                    actualChunkCount = frame.chunkCount,
                ),
            )
        }
        if (frame.activeEntryCount != active.seenActiveIds.size) {
            return WorkspaceHandshakeStepResult.Rejected(
                WorkspaceHandshakeViolation.ActiveEntryCountMismatch(
                    expectedActiveEntryCount = active.seenActiveIds.size,
                    actualActiveEntryCount = frame.activeEntryCount,
                ),
            )
        }
        phase = WorkspaceHandshakePhase.AwaitingReadyAfterSnapshot
        return WorkspaceHandshakeStepResult.Accepted
    }

    private fun acceptReady(frame: WorkspaceBaselineFrame.Ready): WorkspaceHandshakeStepResult = when (phase) {
        WorkspaceHandshakePhase.AwaitingReadyAfterSnapshot -> {
            val active = checkNotNull(inFlightSnapshot)
            if (frame.resumed) {
                WorkspaceHandshakeStepResult.Rejected(
                    WorkspaceHandshakeViolation.UnexpectedReadyMode(
                        expectedResumed = false,
                        actualResumed = true,
                    ),
                )
            } else if (!frame.cursor.samePositionAs(active.baseCursor)) {
                WorkspaceHandshakeStepResult.Rejected(
                    WorkspaceHandshakeViolation.ReadyCursorMismatch(
                        expectedCursor = active.baseCursor,
                        actualCursor = frame.cursor,
                    ),
                )
            } else {
                confirmedCursor = frame.cursor
                lastBaselineWatermark = active.watermark
                lastLiveBaselineMode = active.liveBaselineMode
                inFlightSnapshot = null
                phase = WorkspaceHandshakePhase.Streaming
                WorkspaceHandshakeStepResult.Accepted
            }
        }
        WorkspaceHandshakePhase.AwaitingResumeReady -> {
            val expected = checkNotNull(expectedResumeCursor)
            if (!frame.resumed) {
                WorkspaceHandshakeStepResult.Rejected(
                    WorkspaceHandshakeViolation.UnexpectedReadyMode(
                        expectedResumed = true,
                        actualResumed = false,
                    ),
                )
            } else if (!frame.cursor.samePositionAs(expected)) {
                WorkspaceHandshakeStepResult.Rejected(
                    WorkspaceHandshakeViolation.ReadyCursorMismatch(
                        expectedCursor = expected,
                        actualCursor = frame.cursor,
                    ),
                )
            } else {
                hasCommittedFirstBusinessFrame = true
                confirmedCursor = frame.cursor
                phase = WorkspaceHandshakePhase.Streaming
                WorkspaceHandshakeStepResult.Accepted
            }
        }
        WorkspaceHandshakePhase.AwaitingResync,
        WorkspaceHandshakePhase.AwaitingSnapshotBegin,
        WorkspaceHandshakePhase.ReceivingSnapshotChunks,
        WorkspaceHandshakePhase.Streaming,
        -> WorkspaceHandshakeStepResult.Rejected(
            WorkspaceHandshakeViolation.UnexpectedFrameOrder(
                phase = phase,
                received = frame.kind.name,
            ),
        )
    }

    companion object {
        /** Creates a handshake verifier for an initial baseline or resync rebuild (`resumed = false`). */
        fun forBaseline(
            owner: ProjectionOwner,
            expectPrecedingResync: Boolean = false,
            maxActiveEntries: Int = LiveDiscoveryMaxRetainedCandidates,
        ): WorkspaceHandshakeSequence {
            require(maxActiveEntries in 1..LiveDiscoveryMaxRetainedCandidates) {
                "maxActiveEntries must be in 1..$LiveDiscoveryMaxRetainedCandidates, got $maxActiveEntries."
            }
            return WorkspaceHandshakeSequence(
                owner = owner,
                initialPhase = if (expectPrecedingResync) {
                    WorkspaceHandshakePhase.AwaitingResync
                } else {
                    WorkspaceHandshakePhase.AwaitingSnapshotBegin
                },
                expectedResumeCursor = null,
                maxActiveEntries = maxActiveEntries,
            )
        }

        /**
         * Creates a handshake verifier for a continuous resume (`Ready(expectedRequestCursor, resumed = true)`
         * followed by contiguous deltas starting at `expectedRequestCursor`).
         */
        fun forResume(
            owner: ProjectionOwner,
            expectedRequestCursor: OwnerReplayCursor,
            maxActiveEntries: Int = LiveDiscoveryMaxRetainedCandidates,
        ): WorkspaceHandshakeSequence {
            require(isValidReplayCursor(expectedRequestCursor)) {
                "expectedRequestCursor is invalid: $expectedRequestCursor."
            }
            require(maxActiveEntries in 1..LiveDiscoveryMaxRetainedCandidates) {
                "maxActiveEntries must be in 1..$LiveDiscoveryMaxRetainedCandidates, got $maxActiveEntries."
            }
            return WorkspaceHandshakeSequence(
                owner = owner,
                initialPhase = WorkspaceHandshakePhase.AwaitingResumeReady,
                expectedResumeCursor = expectedRequestCursor,
                maxActiveEntries = maxActiveEntries,
            )
        }
    }
}

private class InFlightSnapshotState(
    val snapshotId: String,
    val baseCursor: OwnerReplayCursor,
    val watermark: AgentWatermark,
    val liveBaselineMode: LiveBaselineMode,
) {
    var nextChunkIndex: Int = 0
    val seenActiveIds = HashSet<AgentId>()
}

private sealed interface RawEncodeOutcome<out E> {
    data class Encoded<out E>(val frame: WorkspaceEncodedBaselineFrame<E>) : RawEncodeOutcome<E>
    data class ContractViolation(val reason: WorkspaceBaselineRejection.EncoderContractViolation) : RawEncodeOutcome<Nothing>
}

private sealed interface FrameEncodeOutcome<out E> {
    data class Encoded<out E>(val frame: WorkspaceEncodedBaselineFrame<E>) : FrameEncodeOutcome<E>
    data class Rejected(val reason: WorkspaceBaselineRejection) : FrameEncodeOutcome<Nothing>
}

private sealed interface ChunkPackOutcome<out E> {
    data class Packed<out E>(val chunks: List<WorkspaceEncodedBaselineFrame<E>>) : ChunkPackOutcome<E>
    data class Rejected(val reason: WorkspaceBaselineRejection) : ChunkPackOutcome<Nothing>
}

private fun isValidReplayCursor(cursor: OwnerReplayCursor): Boolean =
    cursor.streamId.isNotBlank() && cursor.offset >= 0L

private fun OwnerReplayCursor.samePositionAs(other: OwnerReplayCursor): Boolean =
    streamId == other.streamId && offset == other.offset

private fun isImmediateSuccessorCursor(
    previous: OwnerReplayCursor,
    next: OwnerReplayCursor,
): Boolean = previous.streamId == next.streamId &&
    previous.offset < Long.MAX_VALUE &&
    next.offset == previous.offset + 1L
