package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.LiveBaselineMode
import io.github.stream29.kodex.agentturn.contract.LiveTurnState
import kotlinx.serialization.Serializable

/**
 * Pairs a [LiveTurnState] snapshot with the [AgentIdentity] from its verified source (such as an
 * authenticated Redis live route or authorized G168/A72 stream frame).
 *
 * [LiveTurnState] carries only `(turnClock, phaseSeq)` versioning and no identity field, so every
 * Kotlin composition and live-merge entrypoint requires this pairing rather than trusting comments.
 * This wrapper is an in-memory boundary guard, not an extra persisted field on [AgentProjection].
 */
public data class IdentifiedLiveTurnState(
    public val identity: AgentIdentity,
    public val state: LiveTurnState,
)

/**
 * Combined read projection of an agent's orthogonal durable ([durable]) and live ([live]) planes.
 *
 * Only [durable] and [live] are stored or serialized; derived properties ([identity], [head],
 * [displayRunning]) have no backing fields. Cross PG/Redis reads do not assert an atomic history
 * cut, and neither this projection nor [displayRunning] grants control, stop, or write authority
 * (active stop requires a valid lease; parked stop validates its historical target and bound turn).
 *
 * Direct Kotlin construction is disabled so components can enter only through
 * [composeAgentProjection] and the merge extensions, which enforce matching [AgentIdentity].
 * Deserializing via `serializer()` is reserved for trusted authenticated boundaries whose payload
 * omits redundant live identity; `init` still rejects invalid versions.
 *
 * @throws IllegalArgumentException if [durable]'s `durableVersion < 1` or [live] violates
 * [LiveTurnState] invariants (`Idle -> phaseSeq == FINAL_SEQ`, `Active -> turnClock > 0`,
 * `phaseSeq in 0..MAX_ACTIVE_SEQ`, non-parked-stop lease, and matching `RequestLlm` stream ref).
 */
@Serializable
public class AgentProjection private constructor(
    public val durable: DurableAgentState,
    public val live: LiveTurnState,
) {
    init {
        require(durable.durableVersion >= InitialDurableVersion) {
            "durableVersion must be >= $InitialDurableVersion, got ${durable.durableVersion}."
        }
        require(isValidLiveTurnState(live)) {
            "Invalid live turn state version for projection: $live."
        }
    }

    /** Authoritative identity of both bound planes. */
    public val identity: AgentIdentity
        get() = durable.identity

    /** Latest durable timeline head from [durable]. */
    public val head: TimelineHead
        get() = durable.head

    /**
     * Display-only running indicator: `live is LiveTurnState.Active || durable.durablePhase == DurablePhase.AwaitPending`.
     * Does not imply live lease validity or stop/write permission.
     */
    public val displayRunning: Boolean
        get() = live is LiveTurnState.Active || durable.durablePhase == DurablePhase.AwaitPending

    public operator fun component1(): DurableAgentState = durable

    public operator fun component2(): LiveTurnState = live

    override fun equals(other: Any?): Boolean =
        this === other || (other is AgentProjection && durable == other.durable && live == other.live)

    override fun hashCode(): Int = 31 * durable.hashCode() + live.hashCode()

    override fun toString(): String = "AgentProjection(durable=$durable, live=$live)"

    public companion object {
        internal fun fromVerifiedComponents(
            durable: DurableAgentState,
            live: LiveTurnState,
        ): AgentProjection = AgentProjection(durable, live)
    }
}

/** Deterministic rejection reason returned when composition or merge cannot safely proceed. */
public sealed interface AgentProjectionRejection {
    /** Whether the caller must discard the incoming update and rebuild an authoritative baseline. */
    public val requiresRebuild: Boolean

    /** Components or projections belong to different [AgentIdentity] values. */
    public data class IdentityMismatch(
        public val expected: AgentIdentity,
        public val actual: AgentIdentity,
    ) : AgentProjectionRejection {
        override val requiresRebuild: Boolean get() = true
    }

    /** Two unequal [DurableAgentState] values share the same `durableVersion`. */
    public data class DurableVersionConflict(
        public val version: Long,
    ) : AgentProjectionRejection {
        override val requiresRebuild: Boolean get() = true
    }

    /** Two unequal [LiveTurnState] values share the same `(turnClock, phaseSeq)`. */
    public data class LiveVersionConflict(
        public val turnClock: TurnClock,
        public val phaseSeq: Long,
    ) : AgentProjectionRejection {
        override val requiresRebuild: Boolean get() = true
    }

    /** Both durable and live planes conflicted at equal versions with unequal values simultaneously. */
    public data class BothVersionsConflict(
        public val durableVersion: Long,
        public val turnClock: TurnClock,
        public val phaseSeq: Long,
    ) : AgentProjectionRejection {
        override val requiresRebuild: Boolean get() = true
    }

    /** Durable version is outside the valid `1..Long.MAX_VALUE` range. */
    public data class InvalidDurableVersion(
        public val durableVersion: Long,
    ) : AgentProjectionRejection {
        override val requiresRebuild: Boolean get() = true
    }

    /** Live state violates `Idle -> phaseSeq == FINAL_SEQ` or `Active -> turnClock > 0`, `phaseSeq in 0..MAX_ACTIVE_SEQ`, non-parked-stop lease, and valid `RequestLlm` stream ref. */
    public data class InvalidLiveState(
        public val turnClock: TurnClock,
        public val phaseSeq: Long,
        public val isIdle: Boolean,
    ) : AgentProjectionRejection {
        override val requiresRebuild: Boolean get() = true
    }
}

/** Atomic result of composing or merging [AgentProjection] components; never returns a partial merge on rejection. */
public sealed interface AgentProjectionMergeResult {
    public data class Accepted(public val projection: AgentProjection) : AgentProjectionMergeResult

    public data class Rejected(public val rejection: AgentProjectionRejection) : AgentProjectionMergeResult
}

internal expect fun isValidLiveTurnState(state: LiveTurnState): Boolean

/**
 * Composes [durable] and source-verified [live] into an [AgentProjection].
 *
 * Rejects cross-identity pairs and out-of-range durable or live versions with `requiresRebuild = true`.
 */
public expect fun composeAgentProjection(
    durable: DurableAgentState,
    live: IdentifiedLiveTurnState,
): AgentProjectionMergeResult

/**
 * Merges [incoming] durable state into this projection without modifying [AgentProjection.live].
 *
 * Requires matching [AgentIdentity]. Picks the greater `durableVersion`; equal version with equal
 * value is idempotent, while equal version with unequal value is rejected with `requiresRebuild = true`.
 */
public expect fun AgentProjection.mergeDurable(
    incoming: DurableAgentState,
): AgentProjectionMergeResult

/**
 * Merges source-verified [incoming] live state into this projection within the same valid Redis
 * run generation without modifying [AgentProjection.durable] (§1.5).
 *
 * Requires matching [AgentIdentity]. Compares `(turnClock, phaseSeq)` lexicographically so
 * `(k, 0..FINAL_SEQ-1) < (k, FINAL_SEQ) < (k + 1, 0)`; once `Idle(k, FINAL_SEQ)` holds for turn `k`,
 * any `Active(k, seq)` of the same turn cannot resurrect it. Equal version with unequal value is
 * rejected with `requiresRebuild = true`.
 *
 * For cross-generation replacement baselines (`ReplaceLiveBaseline`), use [applyLiveBaseline] with
 * [LiveBaselineMode.Replace] so prior live state cannot participate in `max_{v_L}`.
 */
public expect fun AgentProjection.mergeLive(
    incoming: IdentifiedLiveTurnState,
): AgentProjectionMergeResult

/**
 * Applies source-verified [incoming] live state onto this projection's live plane under [mode]
 * without modifying [AgentProjection.durable] (§1.5, §3.5).
 *
 * Requires matching [AgentIdentity] and a valid [incoming] live state. Under
 * [LiveBaselineMode.Merge] (same valid Redis run generation), joins strictly via [mergeLive].
 * Under [LiveBaselineMode.Replace] (Redis run generation change, snapshot restore, or companion
 * corruption recovery), discards this projection's prior [AgentProjection.live] unconditionally so
 * no older `turnClock`, higher `phaseSeq`, `FINAL_SEQ`, or equal-version difference from an
 * invalidated run can shadow or conflict with the verified replacement baseline.
 */
public expect fun AgentProjection.applyLiveBaseline(
    incoming: IdentifiedLiveTurnState,
    mode: LiveBaselineMode,
): AgentProjectionMergeResult

/**
 * Independently merges the durable and live planes of [incoming] into this projection within the
 * same valid Redis run generation (§1.5).
 *
 * Never compares `(durable, live)` as a single tuple. Both planes must pass identity, validity,
 * and equal-version consistency checks; if either plane is rejected, the entire merge is rejected
 * with `requiresRebuild = true` and no partial update or field splicing is produced.
 *
 * For cross-generation replacement baselines (`ReplaceLiveBaseline`), use [applyBaseline] with
 * [LiveBaselineMode.Replace].
 */
public expect fun AgentProjection.merge(
    incoming: AgentProjection,
): AgentProjectionMergeResult

/**
 * Applies a full [incoming] baseline projection onto this projection under [liveBaselineMode]
 * (§1.5, §3.5, §4.3).
 *
 * Requires matching [AgentIdentity]. The durable plane (`D`) always merges strictly by
 * `durableVersion` (`max_{v_D}`) and rejects equal-version durable conflicts atomically. The live
 * plane (`L`) joins by `(turnClock, phaseSeq)` under [LiveBaselineMode.Merge] and replaces this
 * projection's prior [AgentProjection.live] unconditionally under [LiveBaselineMode.Replace] so
 * invalidated live state never participates in `max_{v_L}` or live conflict checks. If either
 * plane is rejected, no partial update is produced.
 */
public expect fun AgentProjection.applyBaseline(
    incoming: AgentProjection,
    liveBaselineMode: LiveBaselineMode,
): AgentProjectionMergeResult
