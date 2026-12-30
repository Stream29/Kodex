@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.openai.ResponseItemId
import kotlinx.serialization.EncodeDefault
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
internal const val WindowStateField = "window_state"

/** Local coordinates only: [anchor] indexes the prefix, [groups] index the active suffix. */
@Serializable
public data class CompactionWindowState(
    public val v: Int,
    public val anchor: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val groups: List<CompactionGroup> = emptyList(),
    public val privateBinding: CompactionPrivateBinding? = null,
    public val acp: CompactionAcpState? = null,
) {
    init {
        require(v == 1) { "Unsupported compaction window version: $v" }
        require(anchor == null || anchor >= 0)
        for (i in 1 until groups.size) require(groups[i - 1].end <= groups[i].first)
    }

    internal fun validate(history: List<CompactionRetainedItem>, activeSize: Int) {
        require(anchor == null || history.getOrNull(anchor) is StableUserMessage)
        require(groups.isEmpty() || groups.last().end <= activeSize)
    }
}

/** A half-open interval. [callIds] is the complete ordered expectation of the original generation. */
@Serializable
public data class CompactionGroup(
    public val first: Int,
    public val end: Int,
    public val role: CompactionRole,
    public val status: CompactionDelivery,
    public val businessId: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val callIds: List<String> = emptyList(),
    public val providerId: String? = null,
    public val requestedModel: String? = null,
) {
    init {
        require(first >= 0 && first < end)
        require(businessId == null || businessId.isNotBlank())
        require(callIds.none { it.isBlank() } && callIds.toSet().size == callIds.size)
        require(providerId == null || providerId.isNotBlank())
        require(requestedModel == null || requestedModel.isNotBlank())
        require(callIds.isNotEmpty() || (providerId == null && requestedModel == null))
    }
}

@Serializable
public enum class CompactionRole {
    @SerialName("inbound") Inbound,
    @SerialName("generation") Generation,
    @SerialName("result") Result,
    @SerialName("media") Media,
    @SerialName("guide") Guide,
}

@Serializable
public enum class CompactionDelivery {
    @SerialName("pending") Pending,
    @SerialName("unknown") Unknown,
    @SerialName("covered") Covered,
}

/** Non-secret binding identity; distinct from a tool group's generating provider. */
@Serializable
public data class CompactionPrivateBinding(
    public val protocol: String,
    public val providerId: String,
    public val model: String,
    public val cwd: AgentCwd,
    public val generation: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("agent_id")
    public val agentId: AgentId? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("revert_clock")
    public val revertClock: Long? = null,
) {
    init {
        require(protocol.isNotBlank() && providerId.isNotBlank() && model.isNotBlank() && generation.isNotBlank())
        require(revertClock == null || revertClock >= 0L)
    }
}

/** Facts that cannot be recovered from a copied ACP cursor. Null wait sets denote legacy uncertainty. */
@Serializable
public data class CompactionAcpState(
    public val clientConfigId: String,
    public val cwd: AgentCwd,
    public val externalSessionId: String,
    public val origin: Origin,
    public val terminated: Boolean,
    public val inputAfterOrigin: Boolean,
    public val explicitResumeAfterOrigin: Boolean,
    public val waitingForAskIds: Set<AskId>? = null,
    public val unconsumedResume: Resume? = null,
) {
    init {
        require(clientConfigId.isNotBlank() && externalSessionId.isNotBlank())
    }

    @Serializable
    public enum class Origin {
        @SerialName("dispatch") Dispatch,
        @SerialName("handover") Handover,
        @SerialName("unknown") Unknown,
    }
}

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
    public val windowState: CompactionWindowState?

    /** @property id Provider item ID, or null if none was supplied. */
    @Serializable
    @SerialName(NativeTag)
    public data class Native(
        public val id: ResponseItemId? = null,
        @SerialName("encrypted_content") public val encryptedContent: String,
        @SerialName(RetainedItemsField) override val retainedItems: List<CompactionRetainedItem> = emptyList(),
        @SerialName(CommandIdField) override val commandId: String? = null,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        @SerialName(WindowStateField) override val windowState: CompactionWindowState? = null,
    ) : CompactionPoint {
        init { windowState?.validate(retainedItems, 0) }
        override val cut: CompactionCut.Native get() = CompactionCut.Native
    }

    @Serializable(with = SummaryPointSerializer::class)
    @SerialName(SummaryTag)
    public data class Summary(
        override val cut: CompactionCut.Summary,
        override val retainedItems: List<CompactionRetainedItem> = emptyList(),
        override val commandId: String? = null,
        override val windowState: CompactionWindowState? = null,
    ) : CompactionPoint {
        init { windowState?.validate(retainedItems, 0) }

        /** @param commandId The associated command, or null if none was recorded. */
        public constructor(
            summary: String,
            retainedItems: List<CompactionRetainedItem> = emptyList(),
            commandId: String? = null,
            windowState: CompactionWindowState? = null,
        ) : this(CompactionCut.Summary(summary), retainedItems, commandId, windowState)

        public val summary: String get() = cut.summary
    }

    @Serializable
    @SerialName(PrunedTag)
    public data class Pruned(
        public val items: List<AgentCommit>,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        @SerialName(WindowStateField) override val windowState: CompactionWindowState? = null,
    ) : CompactionPoint {
        init { validateComposite(items, windowState) }
        override val cut: CompactionCut.Pruned get() = CompactionCut.Pruned
    }

    @Serializable
    @SerialName(RepairedTag)
    public data class Repaired(
        public val items: List<AgentCommit>,
        @EncodeDefault(EncodeDefault.Mode.NEVER)
        @SerialName(WindowStateField) override val windowState: CompactionWindowState? = null,
    ) : CompactionPoint {
        init { validateComposite(items, windowState) }
        override val cut: CompactionCut.Repaired get() = CompactionCut.Repaired
    }

    @Serializable(with = HandoffPointSerializer::class)
    @SerialName(HandoffTag)
    public data class Handoff(
        override val cut: CompactionCut.Handoff,
        override val retainedItems: List<CompactionRetainedItem> = emptyList(),
        override val windowState: CompactionWindowState? = null,
    ) : CompactionPoint {
        init { windowState?.validate(retainedItems, 0) }

        /** @throws IllegalArgumentException if the coordinates are invalid for [CompactionCut.Handoff]. */
        public constructor(
            throughCommitIndex: Long,
            throughPartIndex: Int,
            retainedItems: List<CompactionRetainedItem> = emptyList(),
            windowState: CompactionWindowState? = null,
        ) : this(CompactionCut.Handoff(throughCommitIndex, throughPartIndex), retainedItems, windowState)

        public val throughCommitIndex: Long get() = cut.throughCommitIndex
        public val throughPartIndex: Int get() = cut.throughPartIndex
    }
}

private fun validateComposite(items: List<AgentCommit>, state: CompactionWindowState?) {
    for ((index, item) in items.withIndex()) {
        if (item !is CompactionPoint) continue
        require(item.windowState == null) { "Only the outer checkpoint can carry window_state" }
        if (state != null) require(index == 0 && item !is CompactionPoint.Pruned && item !is CompactionPoint.Repaired)
    }
    val boundary = items.firstOrNull() as? CompactionPoint
    state?.validate(boundary?.retainedItems.orEmpty(), if (boundary == null) items.size else items.size - 1)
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
