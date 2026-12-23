package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.ResponseItemId
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

private const val NativeTag = "CompactionPoint.Native"
internal const val SummaryTag = "CompactionPoint.Summary"
private const val PrunedTag = "CompactionPoint.Pruned"
private const val RepairedTag = "CompactionPoint.Repaired"
internal const val HandoffTag = "CompactionPoint.Handoff"
internal const val SummaryField = "summary"
internal const val ThroughCommitField = "through_commit_index"
internal const val ThroughPartField = "through_part_index"
internal const val RetainedItemsField = "retained_items"
internal const val CommandIdField = "command_id"

/** Checkpoint facts visible in history, without recovery data or command identity. */
@Serializable
public sealed interface CompactionCut : HistoryIndexEvent {
    @Serializable
    @SerialName(NativeTag)
    public data object Native : CompactionCut

    @Serializable
    @SerialName(SummaryTag)
    public data class Summary(@SerialName(SummaryField) public val summary: String) : CompactionCut

    @Serializable
    @SerialName(PrunedTag)
    public data object Pruned : CompactionCut

    @Serializable
    @SerialName(RepairedTag)
    public data object Repaired : CompactionCut

    /** @throws IllegalArgumentException if the commit is not positive or the part is negative. */
    @Serializable
    @SerialName(HandoffTag)
    public data class Handoff(
        @SerialName(ThroughCommitField) public val throughCommitIndex: Long,
        @SerialName(ThroughPartField) public val throughPartIndex: Int,
    ) : CompactionCut {
        init { require(throughCommitIndex > 0L && throughPartIndex >= 0) }
    }
}

/**
 * A self-contained replacement window, never a reference to a previous agent's prompt.
 * @property commandId The associated command, or null if none was recorded.
 */
@Serializable
public sealed interface CompactionPoint : IndexCommit {
    public val cut: CompactionCut
    public val retainedItems: List<CompactionRetainedItem> get() = emptyList()
    public val commandId: String? get() = null

    /** @property id Provider item ID, or null if none was supplied. */
    @Serializable
    @SerialName(NativeTag)
    public data class Native(
        public val id: ResponseItemId? = null,
        @SerialName("encrypted_content") public val encryptedContent: String,
        @SerialName(RetainedItemsField) override val retainedItems: List<CompactionRetainedItem> = emptyList(),
        @SerialName(CommandIdField) override val commandId: String? = null,
    ) : CompactionPoint {
        override val cut: CompactionCut.Native get() = CompactionCut.Native
    }

    @Serializable(with = SummaryPointSerializer::class)
    @SerialName(SummaryTag)
    public data class Summary(
        override val cut: CompactionCut.Summary,
        override val retainedItems: List<CompactionRetainedItem> = emptyList(),
        override val commandId: String? = null,
    ) : CompactionPoint {
        /** @param commandId The associated command, or null if none was recorded. */
        public constructor(
            summary: String,
            retainedItems: List<CompactionRetainedItem> = emptyList(),
            commandId: String? = null,
        ) : this(CompactionCut.Summary(summary), retainedItems, commandId)

        public val summary: String get() = cut.summary
    }

    @Serializable
    @SerialName(PrunedTag)
    public data class Pruned(public val items: List<AgentCommit>) : CompactionPoint {
        override val cut: CompactionCut.Pruned get() = CompactionCut.Pruned
    }

    @Serializable
    @SerialName(RepairedTag)
    public data class Repaired(public val items: List<AgentCommit>) : CompactionPoint {
        override val cut: CompactionCut.Repaired get() = CompactionCut.Repaired
    }

    @Serializable(with = HandoffPointSerializer::class)
    @SerialName(HandoffTag)
    public data class Handoff(
        override val cut: CompactionCut.Handoff,
        override val retainedItems: List<CompactionRetainedItem> = emptyList(),
    ) : CompactionPoint {
        /** @throws IllegalArgumentException if the coordinates are invalid for [CompactionCut.Handoff]. */
        public constructor(
            throughCommitIndex: Long,
            throughPartIndex: Int,
            retainedItems: List<CompactionRetainedItem> = emptyList(),
        ) : this(CompactionCut.Handoff(throughCommitIndex, throughPartIndex), retainedItems)

        public val throughCommitIndex: Long get() = cut.throughCommitIndex
        public val throughPartIndex: Int get() = cut.throughPartIndex
    }
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
internal expect object SummaryPointSerializer : KSerializer<CompactionPoint.Summary> {
    override val descriptor: SerialDescriptor
    override fun serialize(encoder: Encoder, value: CompactionPoint.Summary)
    override fun deserialize(decoder: Decoder): CompactionPoint.Summary
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
internal expect object HandoffPointSerializer : KSerializer<CompactionPoint.Handoff> {
    override val descriptor: SerialDescriptor
    override fun serialize(encoder: Encoder, value: CompactionPoint.Handoff)
    override fun deserialize(decoder: Decoder): CompactionPoint.Handoff
}

public expect fun CompactionPoint.Handoff.render(agentId: AgentId, revertClock: Long): String
