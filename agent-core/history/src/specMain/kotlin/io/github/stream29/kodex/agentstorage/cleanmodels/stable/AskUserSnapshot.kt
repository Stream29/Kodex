@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Delivery semantics when an `ask_user` entry is answered. */
@Serializable
public enum class AskUserDeliveryMode {
    /** Answer enqueues a `StableAskUserEvent` steer/continuation turn for the agent. */
    @SerialName("steer_turn")
    SteerTurn,

    /**
     * Answer persists the updated [AskUserSnapshot], waking waiting `kodex ask create --wait` /
     * `kodex ask wait` callers via timeline-head invalidation without enqueueing
     * [StableAskUserEvent] or preempting/starting a turn for the asking Agent.
     *
     * PostgreSQL also emits `DynamicEventId.Resolved` with `ownerAgentId = null` in the event
     * ledger for non-owner observers (never writing the Owner outbox); in-memory storage only
     * updates the snapshot.
     */
    @SerialName("synchronous_cli")
    SynchronousCli,
}

/** Immutable completion payload recorded once an `ask_user` entry has been answered. */
@Serializable
public data class AskUserAnswer(
    public val response: RequestUserInputResponse,
    @SerialName("answered_at")
    public val answeredAt: Instant,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("resolved_revert_clock")
    public val resolvedRevertClock: RevertClock? = null,
)

/** Provider identity for one logical ask, scoped to its owning Agent's timeline. */
@Serializable
public sealed interface AskUserSource {
    @Serializable
    @SerialName("acp_native")
    public data class AcpNative(
        @SerialName("external_session_id")
        public val externalSessionId: String,
        @SerialName("tool_call_id")
        public val toolCallId: String,
    ) : AskUserSource
}

/**
 * One agent-local `ask_user` interaction stored on the `ask_user` snapshot timeline in `agent_commits`.
 *
 * Fork copies only answered entries and strips `source` and `answer.resolved_revert_clock` (pending entries
 * are omitted and the source branch's answer event identity is not inherited).
 *
 * Leaving an active ACP continuation via `switch_llm` without reuse preserves pending
 * [AskUserSource.AcpNative] entries for that session and only clears `source = null` so they remain
 * answerable as ordinary [AskUserDeliveryMode.SteerTurn] asks. Explicit `TurnAborted` (including
 * Stop and cancel handoff), online confirmed `external_session_missing`, durable `cancel_unfenced`
 * quarantine, cursor-dropping summary/native compaction, and turn sealing for an unhanded-over ACP
 * dispatch (`waitingForAskIds == emptySet()`) withdraw matching pending [AskUserSource.AcpNative]
 * entries without affecting answered history, ordinary unbound [AskUserDeliveryMode.SteerTurn] asks,
 * or normal Subagent completion.
 *
 * `revert` restores the [AskUserSnapshot] at the target history boundary, drops retained pending
 * [AskUserDeliveryMode.SynchronousCli] entries and still-bound pending [AskUserSource.AcpNative]
 * entries, and preserves answered entries as well as unbound pending
 * [AskUserDeliveryMode.SteerTurn] entries.
 */
@Serializable
public data class AskUserEntry(
    @SerialName("ask_id")
    public val askId: AskId,
    public val questions: RequestUserInputArgs,
    public val answer: AskUserAnswer? = null,
    @SerialName("created_at")
    public val createdAt: Instant,
    @SerialName("delivery_mode")
    public val deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SteerTurn,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val source: AskUserSource? = null,
) {
    public val isPending: Boolean get() = answer == null
}

@Serializable
public sealed interface Snapshot : AgentCommit {
    @Serializable
    @SerialName("Snapshot.PendingTools")
    public data class PendingTools(public val items: List<PendingRecord>) : Snapshot

    @Serializable
    @SerialName("Snapshot.AskUser")
    public data class AskUser(public val entries: List<AskUserEntry>) : Snapshot
}

public typealias AskUserSnapshot = Snapshot.AskUser
