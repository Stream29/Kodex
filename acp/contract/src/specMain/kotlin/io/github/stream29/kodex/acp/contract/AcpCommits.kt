package io.github.stream29.kodex.acp.contract

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Index commits anchor history; work between two anchors may be grouped. */
public enum class AcpCommitFamily { Index, Work }

@Serializable
public enum class AcpCommitType(public val wireName: String, public val family: AcpCommitFamily) {
    @SerialName("user_message")
    UserMessage("user_message", AcpCommitFamily.Index),
    @SerialName("assistant_message")
    AssistantMessage("assistant_message", AcpCommitFamily.Index),
    @SerialName("plan")
    Plan("plan", AcpCommitFamily.Index),
    @SerialName("ask_user_snapshot")
    AskUserSnapshot("ask_user_snapshot", AcpCommitFamily.Index),
    @SerialName("error")
    Error("error", AcpCommitFamily.Index),
    @SerialName("turn_finished")
    TurnFinished("turn_finished", AcpCommitFamily.Index),
    @SerialName("stopped")
    Stopped("stopped", AcpCommitFamily.Index),
    @SerialName("reasoning")
    Reasoning("reasoning", AcpCommitFamily.Work),
    @SerialName("tool_call")
    ToolCall("tool_call", AcpCommitFamily.Work);

    public companion object {
        private val byWireName = entries.associateBy { it.wireName }
        public val IndexTypes: Set<AcpCommitType> = entries.filter { it.family == AcpCommitFamily.Index }.toSet()
        public val WorkTypes: Set<AcpCommitType> = entries.filter { it.family == AcpCommitFamily.Work }.toSet()
        public fun fromWireNameOrNull(raw: String): AcpCommitType? = byWireName[raw]
    }
}

/** Direction selects the end of the interval to page from, not the result order. */
@Serializable
public enum class AcpCommitDirection { Asc, Desc }

@Serializable
public data class AcpCommitRecord(
    public val commitIndex: Int,
    public val type: AcpCommitType,
    public val createdAt: Instant,
    public val payloadJson: String,
) {
    init {
        require(commitIndex >= 0) { "Commit index must be non-negative." }
    }
}

/** A bounded set of matching records, always ordered by ascending commit index. */
@Serializable
public data class AcpCommitPage(public val records: List<AcpCommitRecord>)
