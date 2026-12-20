package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.ResponseItemId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A self-contained replacement window, never a reference to a previous agent's prompt. */
@Serializable
public sealed interface CompactionPoint : IndexCommit {
    public val retainedItems: List<CompactionRetainedItem> get() = emptyList()
    public val commandId: String? get() = null

    @Serializable
    @SerialName("CompactionPoint.Native")
    public data class Native(
        public val id: ResponseItemId? = null,
        @SerialName("encrypted_content") public val encryptedContent: String,
        @SerialName("retained_items") override val retainedItems: List<CompactionRetainedItem> = emptyList(),
        @SerialName("command_id") override val commandId: String? = null,
    ) : CompactionPoint

    @Serializable
    @SerialName("CompactionPoint.Summary")
    public data class Summary(
        public val summary: String,
        @SerialName("retained_items") override val retainedItems: List<CompactionRetainedItem> = emptyList(),
        @SerialName("command_id") override val commandId: String? = null,
    ) : CompactionPoint

    @Serializable
    @SerialName("CompactionPoint.Pruned")
    public data class Pruned(public val items: List<AgentCommit>) : CompactionPoint

    @Serializable
    @SerialName("CompactionPoint.Repaired")
    public data class Repaired(public val items: List<AgentCommit>) : CompactionPoint

    @Serializable
    @SerialName("CompactionPoint.Handoff")
    public data class Handoff(
        @SerialName("through_commit_index") public val throughCommitIndex: Long,
        @SerialName("through_part_index") public val throughPartIndex: Int,
        @SerialName("retained_items") override val retainedItems: List<CompactionRetainedItem> = emptyList(),
    ) : CompactionPoint {
        init { require(throughCommitIndex > 0L && throughPartIndex >= 0) }
    }
}

public expect fun CompactionPoint.Handoff.render(agentId: AgentId, revertClock: Long): String
