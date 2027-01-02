package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Target-scoped A72 (`GET /api/agents/{agentId}/state/changes`) wire frame union (§1, §4.3, §4.5).
 *
 * Strictly carries only authorized target-level projection facts:
 * - [Snapshot]: authoritative `(D, L)` target baseline (the sole legal first frame)
 * - [Updated]: authoritative target `D` and/or `L` plane update co-located to [target]
 * - [Deleted]: authoritative target deletion
 * - [ChildrenChanged]: direct-child catalog scope invalidation emitted ONLY when independent
 *   `AgentAction.ListAgents` is authorized for `parentAgentId`
 *
 * Deliberately excludes target owner personal watermarks `H`, full `ActiveSet`, unrelated subtrees,
 * G168 shared cursors (`streamId`/`offset`), credentials, roles, human identities, and internal
 * recovery flags (`turnOpen`, `cancelling_handoff_pending`, `workBoundary`).
 */
@Serializable
public sealed interface AgentStateFrame {
    /** Target [AgentId] this frame applies to (`parentAgentId` for [ChildrenChanged]). */
    public val targetAgentId: AgentId

    /**
     * Authoritative target baseline snapshot establishing A72 readiness (§4.3, §4.5).
     *
     * Enforces exact co-location between [target] and [projection] (`projection.identity == target`),
     * while [AgentProjection]'s invariants validate `durableVersion >= 1` and `LiveTurnState` legality.
     * [liveBaselineMode] distinguishes same-generation `Merge` from §3.5 cross-generation `Replace`.
     */
    @Serializable
    @SerialName("snapshot")
    public data class Snapshot(
        public val target: AgentIdentity,
        public val projection: AgentProjection,
        public val liveBaselineMode: LiveBaselineMode = LiveBaselineMode.Merge,
    ) : AgentStateFrame {
        init {
            require(projection.identity == target) {
                "AgentStateFrame.Snapshot target ($target) must match projection.identity (${projection.identity})."
            }
        }

        public override val targetAgentId: AgentId
            get() = target.agentId

        public val durable: DurableAgentState
            get() = projection.durable

        public val live: LiveTurnState
            get() = projection.live
    }

    /**
     * Target-scoped durable (`D`), live (`L`), or joint `(D, L)` incremental update (§1.5, §4.5).
     *
     * Rejects empty updates (`durable == null && live == null`), cross-identity `durable`, out-of-range
     * `durableVersion`, and invalid `LiveTurnState` versions even on direct wire deserialization.
     */
    @Serializable
    @SerialName("updated")
    public data class Updated(
        public val target: AgentIdentity,
        public val durable: DurableAgentState? = null,
        public val live: LiveTurnState? = null,
    ) : AgentStateFrame {
        init {
            require(durable != null || live != null) {
                "AgentStateFrame.Updated requires at least one of durable or live for target=$target."
            }
            if (durable != null) {
                require(durable.identity == target) {
                    "AgentStateFrame.Updated target ($target) must match durable.identity (${durable.identity})."
                }
                require(durable.durableVersion >= InitialDurableVersion) {
                    "AgentStateFrame.Updated durableVersion must be >= $InitialDurableVersion, " +
                        "got ${durable.durableVersion}."
                }
            }
            if (live != null) {
                require(isValidLiveTurnState(live)) {
                    "Invalid live turn state version in AgentStateFrame.Updated: $live."
                }
            }
        }

        public override val targetAgentId: AgentId
            get() = target.agentId

        public val hasDurable: Boolean
            get() = durable != null

        public val hasLive: Boolean
            get() = live != null

        public val identifiedLive: IdentifiedLiveTurnState?
            get() = live?.let { IdentifiedLiveTurnState(identity = target, state = it) }
    }

    /** Authoritative target deletion frame for the observed [target] (§4.5). */
    @Serializable
    @SerialName("deleted")
    public data class Deleted(
        public val target: AgentIdentity,
    ) : AgentStateFrame {
        public override val targetAgentId: AgentId
            get() = target.agentId
    }

    /**
     * Direct-child scope invalidation for the observed parent [parentAgentId] (§4.5).
     *
     * Emitted ONLY when the caller holds independent `AgentAction.ListAgents` authority in addition
     * to `AgentAction.Observe`. Carries strictly [parentAgentId]—never child rows, counts, owner `H`,
     * or `ActiveSet`.
     */
    @Serializable
    @SerialName("children_changed")
    public data class ChildrenChanged(
        public val parentAgentId: AgentId,
    ) : AgentStateFrame {
        public override val targetAgentId: AgentId
            get() = parentAgentId
    }
}

/** Deterministic rejection reason when constructing an [AgentStateFrame] from source components. */
public sealed interface AgentStateFrameBuildRejection {
    /** Both durable and live components were omitted in an [AgentStateFrame.Updated] build request. */
    public data object EmptyUpdate : AgentStateFrameBuildRejection

    /** Target identity, durable version, or live version violated §1 / [AgentProjection] invariants. */
    public data class ProjectionRejected(
        public val rejection: AgentProjectionRejection,
    ) : AgentStateFrameBuildRejection
}

/** Atomic outcome of constructing an identity-verified [AgentStateFrame] without partial output. */
public sealed interface AgentStateFrameBuildResult<out F : AgentStateFrame> {
    public data class Accepted<out F : AgentStateFrame>(
        public val frame: F,
    ) : AgentStateFrameBuildResult<F>

    public data class Rejected(
        public val reason: AgentStateFrameBuildRejection,
    ) : AgentStateFrameBuildResult<Nothing>
}

/**
 * Target namespace bound to one A72 observation stream (§1.2, §4.3, §4.5).
 *
 * [targetAgentId] binds the route target; optional [expectedIdentity] freezes the exact
 * `(tenantId, ownerUserId, agentId, rootAgentId, parentAgentId)` on reconnect so cross-owner or
 * mismatched-identity snapshots are rejected as non-target first frames.
 */
public data class AgentStateTargetBinding(
    public val targetAgentId: AgentId,
    public val expectedIdentity: AgentIdentity? = null,
) {
    init {
        if (expectedIdentity != null) {
            require(expectedIdentity.agentId == targetAgentId) {
                "AgentStateTargetBinding.expectedIdentity.agentId (${expectedIdentity.agentId}) " +
                    "must match targetAgentId ($targetAgentId)."
            }
        }
    }
}

/**
 * Pure inbound observation event fed by transport adapters into A72 first-frame and stream reducers
 * (§4.3). Distinguishes business [Frame]s from non-business [Keepalive], [EmptyReady], and
 * [EndOfStream] without polluting the `@Serializable` [AgentStateFrame] wire contract.
 */
public sealed interface AgentStateWireInput {
    public data class Frame(public val frame: AgentStateFrame) : AgentStateWireInput

    /** Transport keepalive/comment pulse; illegal before the first authoritative [AgentStateFrame.Snapshot]. */
    public data object Keepalive : AgentStateWireInput

    /** Empty readiness marker (e.g. legacy empty `ready`); never establishes A72 readiness. */
    public data object EmptyReady : AgentStateWireInput

    /** Stream reached EOF; zero-frame EOF before an authoritative [AgentStateFrame.Snapshot] is unavailable. */
    public data object EndOfStream : AgentStateWireInput
}

/** Deterministic protocol or handshake rejection reason on an A72 observation stream (§4.3, §4.5). */
public sealed interface AgentStateFrameRejection {
    /** Keepalive arrived before a valid target [AgentStateFrame.Snapshot] established readiness. */
    public data object KeepaliveBeforeSnapshot : AgentStateFrameRejection

    /** Empty Ready marker arrived before a valid target [AgentStateFrame.Snapshot] established readiness. */
    public data object EmptyReadyBeforeSnapshot : AgentStateFrameRejection

    /** Unexpected empty Ready marker arrived on an A72 stream after readiness. */
    public data object UnexpectedEmptyReady : AgentStateFrameRejection

    /** Stream closed with EOF before any authoritative target [AgentStateFrame.Snapshot] arrived. */
    public data object ZeroFrameEofBeforeSnapshot : AgentStateFrameRejection

    /** First business frame was not an [AgentStateFrame.Snapshot] (e.g. `Updated`, `Deleted`, `ChildrenChanged`). */
    public data class NonSnapshotFirstFrame(
        public val frame: AgentStateFrame,
    ) : AgentStateFrameRejection

    /** Incoming frame addressed an [AgentId] different from the bound target. */
    public data class TargetAgentIdMismatch(
        public val expected: AgentId,
        public val actual: AgentId,
    ) : AgentStateFrameRejection

    /** Incoming frame carried an [AgentIdentity] different from the bound/established target identity. */
    public data class TargetIdentityMismatch(
        public val expected: AgentIdentity,
        public val actual: AgentIdentity,
    ) : AgentStateFrameRejection

    /** Business frame arrived after an authoritative [AgentStateFrame.Deleted] sealed the target. */
    public data class FrameAfterTargetDeleted(
        public val frame: AgentStateFrame,
    ) : AgentStateFrameRejection

    /** Target `D`/`L` plane failed §1.5 validation or version-consistency merge and requires rebuild. */
    public data class ProjectionRejected(
        public val rejection: AgentProjectionRejection,
    ) : AgentStateFrameRejection
}

/** Pure decision of evaluating the opening wire event of an A72 stream (§4.3). */
public sealed interface AgentStateHandshakeDecision {
    /** First wire event was an authoritative target-matched [AgentStateFrame.Snapshot] establishing readiness. */
    public data class Established(
        public val target: AgentIdentity,
        public val projection: AgentProjection,
        public val liveBaselineMode: LiveBaselineMode,
    ) : AgentStateHandshakeDecision

    /** Opening wire event failed A72 first-frame legality and MUST NOT establish readiness. */
    public data class Rejected(
        public val reason: AgentStateFrameRejection,
    ) : AgentStateHandshakeDecision
}

/** Pure per-connection state of one target-scoped A72 stream (§4.3, §4.5). */
public sealed interface AgentStateStreamState {
    public val binding: AgentStateTargetBinding
    public val isReady: Boolean

    /** Stream has not yet received a legal target-matched [AgentStateFrame.Snapshot]. */
    public data class AwaitingSnapshot(
        public override val binding: AgentStateTargetBinding,
        public val priorProjection: AgentProjection? = null,
    ) : AgentStateStreamState {
        init {
            if (priorProjection != null) {
                require(priorProjection.identity.agentId == binding.targetAgentId) {
                    "priorProjection.identity.agentId (${priorProjection.identity.agentId}) " +
                        "must match binding.targetAgentId (${binding.targetAgentId})."
                }
                val expected = binding.expectedIdentity
                if (expected != null) {
                    require(priorProjection.identity == expected) {
                        "priorProjection.identity (${priorProjection.identity}) must match expectedIdentity ($expected)."
                    }
                }
            }
        }

        public override val isReady: Boolean
            get() = false
    }

    /** Stream established readiness from an authoritative target-matched [AgentStateFrame.Snapshot]. */
    public data class Ready(
        public override val binding: AgentStateTargetBinding,
        public val target: AgentIdentity,
        public val projection: AgentProjection,
    ) : AgentStateStreamState {
        init {
            require(target.agentId == binding.targetAgentId) {
                "target.agentId (${target.agentId}) must match binding.targetAgentId (${binding.targetAgentId})."
            }
            val expected = binding.expectedIdentity
            if (expected != null) {
                require(target == expected) {
                    "target ($target) must match binding.expectedIdentity ($expected)."
                }
            }
            require(projection.identity == target) {
                "projection.identity (${projection.identity}) must match target ($target)."
            }
        }

        public override val isReady: Boolean
            get() = true
    }

    /** Stream received an authoritative [AgentStateFrame.Deleted] for [target]. */
    public data class TargetDeleted(
        public override val binding: AgentStateTargetBinding,
        public val target: AgentIdentity,
        public val lastProjection: AgentProjection,
    ) : AgentStateStreamState {
        init {
            require(target.agentId == binding.targetAgentId) {
                "target.agentId (${target.agentId}) must match binding.targetAgentId (${binding.targetAgentId})."
            }
            val expected = binding.expectedIdentity
            if (expected != null) {
                require(target == expected) {
                    "target ($target) must match binding.expectedIdentity ($expected)."
                }
            }
            require(lastProjection.identity == target) {
                "lastProjection.identity (${lastProjection.identity}) must match target ($target)."
            }
        }

        public override val isReady: Boolean
            get() = true
    }
}

/** Atomic step outcome of reducing one [AgentStateWireInput] against [AgentStateStreamState]. */
public sealed interface AgentStateStreamStep {
    /** Initial legal [AgentStateFrame.Snapshot] transitioned [AgentStateStreamState.AwaitingSnapshot] to [state]. */
    public data class ReadyEstablished(
        public val state: AgentStateStreamState.Ready,
        public val liveBaselineMode: LiveBaselineMode,
    ) : AgentStateStreamStep

    /** Subsequent [AgentStateFrame.Snapshot] or [AgentStateFrame.Updated] merged atomically into [state]. */
    public data class Updated(
        public val state: AgentStateStreamState.Ready,
    ) : AgentStateStreamStep

    /** Target-matched [AgentStateFrame.ChildrenChanged] invalidated direct-child scope for [parentAgentId]. */
    public data class ChildrenInvalidated(
        public val state: AgentStateStreamState.Ready,
        public val parentAgentId: AgentId,
    ) : AgentStateStreamStep

    /** Target-matched [AgentStateFrame.Deleted] transitioned the stream to [state]. */
    public data class Deleted(
        public val state: AgentStateStreamState.TargetDeleted,
    ) : AgentStateStreamStep

    /** Post-readiness transport keepalive ignored without altering target projection state. */
    public data class KeepaliveIgnored(
        public val state: AgentStateStreamState,
    ) : AgentStateStreamStep

    /** Stream reached EOF after readiness was already established. */
    public data class Closed(
        public val state: AgentStateStreamState,
        public val afterTargetDeleted: Boolean,
    ) : AgentStateStreamStep

    /** Wire event violated A72 handshake, target-identity, or §1.5 version-consistency invariants. */
    public data class Rejected(
        public val reason: AgentStateFrameRejection,
    ) : AgentStateStreamStep
}

/**
 * Constructs a target-verified [AgentStateFrame.Snapshot] ensuring [target], [durable], and [live]
 * share exact [AgentIdentity] co-location and valid §1 versions (§1.5, §4.3, §4.5).
 */
public expect fun buildAgentStateSnapshotFrame(
    target: AgentIdentity,
    durable: DurableAgentState,
    live: IdentifiedLiveTurnState,
    liveBaselineMode: LiveBaselineMode = LiveBaselineMode.Merge,
): AgentStateFrameBuildResult<AgentStateFrame.Snapshot>

/**
 * Constructs a target-verified [AgentStateFrame.Updated] ensuring at least one of [durable] or
 * [live] is present, both match [target], and both satisfy §1 version invariants (§1.5, §4.5).
 */
public expect fun buildAgentStateUpdatedFrame(
    target: AgentIdentity,
    durable: DurableAgentState? = null,
    live: IdentifiedLiveTurnState? = null,
): AgentStateFrameBuildResult<AgentStateFrame.Updated>

/**
 * Pure A72 first-frame handshake predicate (§4.3, §4.5).
 *
 * Establishes readiness ONLY when [input] is an [AgentStateWireInput.Frame] carrying an
 * [AgentStateFrame.Snapshot] whose target identity matches [binding] and whose `(D, L)` planes are
 * co-located, valid, and (when [priorProjection] is present) mergeable under `liveBaselineMode`.
 * Rejects keepalive, empty Ready, zero-frame EOF, non-Snapshot frames, and non-target frames.
 */
public expect fun evaluateAgentStateFirstFrame(
    binding: AgentStateTargetBinding,
    input: AgentStateWireInput,
    priorProjection: AgentProjection? = null,
): AgentStateHandshakeDecision

/**
 * Pure A72 stream state reducer enforcing first-frame legality, target-identity pinning, §1.5
 * orthogonal `(D, L)` atomic merging, direct-child scope invalidation, and post-delete sealing.
 */
public expect fun reduceAgentStateWireInput(
    state: AgentStateStreamState,
    input: AgentStateWireInput,
): AgentStateStreamStep
