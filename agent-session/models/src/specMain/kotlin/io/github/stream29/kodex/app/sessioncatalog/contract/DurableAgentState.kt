package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Initial `durable_version` assigned when an Agent durable projection is created or backfilled. */
public const val InitialDurableVersion: Long = 1L

/**
 * Immutable ownership and tree identity sourced from a trusted `agents` row.
 * Roots self-reference [rootAgentId], while subagents inherit `rootAgentId`, `tenantId`, and
 * `ownerUserId` from an existing parent and never reference themselves as parent or root.
 * Identity is immutable across an agent's lifetime (no reparenting or ID reuse).
 */
@Serializable
public data class AgentIdentity(
    public val tenantId: TenantId,
    public val ownerUserId: UserId,
    public val agentId: AgentId,
    public val rootAgentId: AgentId,
    public val parentAgentId: AgentId?,
) {
    init {
        if (parentAgentId == null) {
            require(rootAgentId == agentId) {
                "Root agent identity must have rootAgentId == agentId (got rootAgentId=$rootAgentId, agentId=$agentId)."
            }
        } else {
            require(parentAgentId != agentId) {
                "Subagent identity cannot be its own parent (agentId=$agentId)."
            }
            require(rootAgentId != agentId) {
                "Subagent identity must have rootAgentId != agentId (agentId=$agentId)."
            }
        }
    }

    public val isRoot: Boolean get() = parentAgentId == null
}

/**
 * Ten-value durable execution phase stored in `agents.durable_phase`.
 * Splits `Completed.Failure` into [CompletedFailure] and [CompletedCancelled] while preserving
 * [hasError] and the legacy nine-value `error` catalog frontier folding for both.
 */
@Serializable
public enum class DurablePhase(public val wireName: String) {
    @SerialName("empty")
    Empty("empty"),

    @SerialName("user_message")
    UserMessage("user_message"),

    @SerialName("assistant_commentary")
    AssistantCommentary("assistant_commentary"),

    @SerialName("completed_success")
    CompletedSuccess("completed_success"),

    @SerialName("completed_failure")
    CompletedFailure("completed_failure"),

    @SerialName("completed_cancelled")
    CompletedCancelled("completed_cancelled"),

    @SerialName("tool_pending")
    ToolPending("tool_pending"),

    @SerialName("await_pending")
    AwaitPending("await_pending"),

    @SerialName("tool_completed")
    ToolCompleted("tool_completed"),

    @SerialName("resuming")
    Resuming("resuming");

    /** True for both failure and cancellation outcomes, preserving the Tasks attention rule. */
    public val hasError: Boolean
        get() = this == CompletedFailure || this == CompletedCancelled

    /** True only when the effective pending snapshot is non-empty and contains exclusively await records. */
    public val awaitingEvent: Boolean
        get() = this == AwaitPending

    public val isCompleted: Boolean
        get() = this == CompletedSuccess || hasError

    /** Legacy nine-value `agents.catalog_frontier` folding used for v33→v34 reconciliation, view compatibility, and rollback. */
    public val legacyCatalogFrontier: String
        get() = when (this) {
            CompletedFailure, CompletedCancelled -> "error"
            else -> wireName
        }

    public companion object {
        private val byWireName: Map<String, DurablePhase> =
            entries.associateBy { it.wireName }

        public fun fromWireName(wireName: String): DurablePhase =
            byWireName[wireName] ?: throw IllegalArgumentException("Unknown DurablePhase wireName: $wireName")
    }
}

/**
 * Minimal runner reference carried in durable catalog projections, excluding provider settings,
 * credentials, candidate lists, and reachability state.
 */
@Serializable
public data class RunnerRef(
    public val kind: SessionRunnerKind,
    public val clientConfigId: String?,
) {
    init {
        require(clientConfigId == null || clientConfigId.isNotBlank()) {
            "RunnerRef.clientConfigId must be null or non-blank."
        }
        if (kind == SessionRunnerKind.Acp) {
            require(clientConfigId != null) {
                "ACP RunnerRef requires a non-blank clientConfigId."
            }
        } else {
            require(clientConfigId == null) {
                "Only ACP RunnerRef may carry clientConfigId (got kind=$kind)."
            }
        }
    }
}

/** Result of evolving a [DurableAgentState] against a candidate durable snapshot. */
public sealed interface DurableVersionAdvance {
    /** No outward durable fact changed; [state] and its `durableVersion` stay unchanged. */
    public data class Unchanged(public val state: DurableAgentState) : DurableVersionAdvance

    /** Outward durable facts changed; [state] carries `previous.durableVersion + 1L`. */
    public data class Advanced(public val state: DurableAgentState) : DurableVersionAdvance

    /**
     * Outward durable facts changed while `durableVersion == Long.MAX_VALUE`.
     * Never wraps around; maps to `GENERATION_EXHAUSTED` at storage and RPC boundaries.
     */
    public data object GenerationExhausted : DurableVersionAdvance
}

/**
 * Advances a valid `durableVersion` (`>= 1L`) by exactly `1L`, or returns `null` when
 * [current] has reached [Long.MAX_VALUE] (`GENERATION_EXHAUSTED`). Never wraps around.
 */
public fun nextDurableVersionOrNull(current: Long): Long? {
    require(current >= InitialDurableVersion) {
        "durableVersion must be >= $InitialDurableVersion (got $current)."
    }
    return if (current == Long.MAX_VALUE) null else current + 1L
}

/**
 * Durable Agent projection (plane D), sourced solely from PostgreSQL `agents`.
 * Live turn execution state, PG turn-issuing proof (`committedTurnClock`), internal cancellation
 * handoff obligations (`cancelling_handoff_pending`), environment reachability, and schedule
 * records stay orthogonal and are excluded from [DurableAgentState] and [hasSameDurableFacts].
 *
 * [durableVersion] starts at [InitialDurableVersion] (`1L`) and advances once per transaction
 * that changes outward durable facts (rejecting changes at [Long.MAX_VALUE] with
 * [DurableVersionAdvance.GenerationExhausted] without wrapping). [head] is non-null with
 * `headIndex == 0L` for empty history; non-empty history (`headIndex > 0L`) may still project
 * [DurablePhase.Empty] when only non-state commits or transparent switch checkpoints exist.
 * [hasPendingAsk] reflects the latest effective Ask snapshot rather than historical existence or
 * [DurablePhase.AwaitPending]. [activityAt] is the `created_at` of the latest effective commit
 * part (null for empty history); [updatedAt] retains business timestamp semantics and may decrease
 * on revert, while renaming never creates history activity. [childCount] counts direct children
 * only.
 */
@Serializable
public data class DurableAgentState(
    public val identity: AgentIdentity,
    public val durableVersion: Long,
    public val head: TimelineHead,
    public val durablePhase: DurablePhase,
    public val hasPendingAsk: Boolean,
    public val name: String?,
    public val cwd: AgentCwd,
    public val runnerRef: RunnerRef,
    public val createdAt: Instant?,
    public val updatedAt: Instant?,
    public val activityAt: Instant?,
    public val lifecycle: SessionLifecycle?,
    public val childCount: Long,
) {
    init {
        require(durableVersion >= InitialDurableVersion) {
            "durableVersion must be >= $InitialDurableVersion (got $durableVersion)."
        }
        require(identity.isRoot == (lifecycle != null)) {
            if (identity.isRoot) {
                "Root agent ${identity.agentId} requires a non-null lifecycle."
            } else {
                "Subagent ${identity.agentId} must have lifecycle == null."
            }
        }
        require(childCount >= 0L) {
            "childCount must be non-negative (got $childCount)."
        }
        if (head.headIndex == 0L) {
            require(durablePhase == DurablePhase.Empty) {
                "Empty history (headIndex == 0) requires durablePhase == Empty (got $durablePhase)."
            }
            require(!hasPendingAsk) {
                "Empty history (headIndex == 0) cannot have hasPendingAsk == true."
            }
            require(activityAt == null) {
                "Empty history (headIndex == 0) must have activityAt == null."
            }
        }
    }

    public val hasError: Boolean get() = durablePhase.hasError

    public val awaitingEvent: Boolean get() = durablePhase.awaitingEvent

    /** Compares [identity] and all outward durable facts, ignoring [durableVersion]. */
    public fun hasSameDurableFacts(other: DurableAgentState): Boolean =
        identity == other.identity &&
            head == other.head &&
            durablePhase == other.durablePhase &&
            hasPendingAsk == other.hasPendingAsk &&
            name == other.name &&
            cwd == other.cwd &&
            runnerRef == other.runnerRef &&
            createdAt == other.createdAt &&
            updatedAt == other.updatedAt &&
            activityAt == other.activityAt &&
            lifecycle == other.lifecycle &&
            childCount == other.childCount

    /**
     * Evolves this state toward [next] while enforcing immutable [identity].
     * No-op and idempotent transitions leave [durableVersion] unchanged even at [Long.MAX_VALUE];
     * changed facts advance this state's version by exactly `1L` (ignoring `next.durableVersion`)
     * or return [DurableVersionAdvance.GenerationExhausted] without wrapping around.
     */
    public fun advanceTo(next: DurableAgentState): DurableVersionAdvance {
        require(identity == next.identity) {
            "Cannot advance durable state across different identities: $identity vs ${next.identity}."
        }
        if (hasSameDurableFacts(next)) return DurableVersionAdvance.Unchanged(this)
        val nextVersion = nextDurableVersionOrNull(durableVersion) ?: return DurableVersionAdvance.GenerationExhausted
        return DurableVersionAdvance.Advanced(next.copy(durableVersion = nextVersion))
    }
}
