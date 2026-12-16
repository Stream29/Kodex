@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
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
     * Answer persists `AskUserSnapshot` + `StableAskUserEvent` and wakes any waiting
     * `kodex ask create --wait` caller without preempting or starting a turn.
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
    @SerialName("resolved_epoch")
    public val resolvedEpoch: RevertClock? = null,
)

@Serializable
public enum class AskUserCancellationReason {
    /** Retained only for read-only decoding of historical snapshots; completion no longer cancels pending asks. */
    @SerialName("agent_completed")
    AgentCompleted,

    @SerialName("waiter_disconnected")
    WaiterDisconnected,

    @SerialName("reverted")
    Reverted,
}

@Serializable
public data class AskUserCancellation(
    public val reason: AskUserCancellationReason,
    @SerialName("cancelled_at")
    public val cancelledAt: Instant,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("resolved_epoch")
    public val resolvedEpoch: RevertClock? = null,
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
 * Because `AskUserSnapshot` lives directly in `agent_commits`, `createFork` naturally copies pending
 * and completed entries as an independent snapshot on the target Agent, and `revert` restores the
 * interaction state to the target history boundary.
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
    public val cancelled: AskUserCancellation? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val source: AskUserSource? = null,
) {
    init {
        require(answer == null || cancelled == null) { "ask_user #$askId cannot be both answered and cancelled." }
    }

    public val isPending: Boolean get() = answer == null && cancelled == null
}

/**
 * Persisted snapshot of `ask_user` interactions at a logical storage index (`ask_user` commit type).
 */
@Serializable
@SerialName("ask_user")
public data class AskUserSnapshot(
    public val entries: List<AskUserEntry>,
) : AgentCommit
