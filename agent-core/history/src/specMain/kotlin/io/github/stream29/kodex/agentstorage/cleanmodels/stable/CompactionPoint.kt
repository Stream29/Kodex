@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.openai.ResponseItemId
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** All coordinates are local: [anchor] indexes retained history, [groups] index active work. */
@Serializable
public data class CompactionWindowState(
    public val v: Int,
    public val anchor: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val groups: List<CompactionGroup> = emptyList(),
    public val privateBinding: CompactionPrivateBinding? = null,
) {
    init {
        require(v == 1)
        require(anchor == null || anchor >= 0)
        for (i in 1 until groups.size) require(groups[i - 1].end <= groups[i].first)
    }
}

/** Half-open interval. Call IDs retain their generation order, not result arrival order. */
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

@Serializable
public data class CompactionPrivateBinding(
    public val protocol: String,
    public val providerId: String,
    public val model: String,
    public val cwd: AgentCwd,
    public val generation: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("agent_id") public val agentId: AgentId? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("revert_clock") public val revertClock: Long? = null,
) {
    init {
        require(protocol.isNotBlank() && providerId.isNotBlank() && model.isNotBlank() && generation.isNotBlank())
        require(revertClock == null || revertClock >= 0L)
    }
}

/** Display-only cut. Never disclose native ciphertext, private binding, or retained work. */
@Serializable
public sealed interface CompactionCut : HistoryIndexEvent {
    @Serializable @SerialName("Window.None")
    public data object None : CompactionCut

    @Serializable @SerialName("Window.Native")
    public data object Native : CompactionCut

    @Serializable @SerialName("Window.Summary")
    public data class Summary(public val summary: String) : CompactionCut

    @Serializable @SerialName("Window.Handoff")
    public data class Handoff(
        @SerialName("through_commit_index") public val throughCommitIndex: Long,
        @SerialName("through_part_index") public val throughPartIndex: Int,
    ) : CompactionCut {
        init { require(throughCommitIndex > 0L && throughPartIndex >= 0) }
    }
}

/** A single transparent checkpoint. Neither its artifact nor copied work is a top-level event. */
@Serializable
@SerialName("CompactionPoint.Window")
public data class CompactionPoint(
    @SerialName("retained_items") public val retainedItems: List<CompactionRetainedItem>,
    public val artifact: Artifact?,
    public val active: List<AgentCommit>,
    @SerialName("window_state") public val windowState: CompactionWindowState,
) : IndexCommit {
    init {
        require(active.none { it is CompactionPoint })
        require(windowState.anchor?.let { retainedItems.getOrNull(it) is StableUserMessage } != false)
        require(windowState.groups.all { it.end <= active.size })
    }

    @Serializable
    public sealed interface Artifact

    @Serializable @SerialName("Native")
    public data class Native(
        public val id: ResponseItemId? = null,
        @SerialName("encrypted_content") public val encryptedContent: String,
    ) : Artifact

    @Serializable @SerialName("Summary")
    public data class Summary(public val summary: String) : Artifact

    @Serializable @SerialName("Handoff")
    public data class Handoff(
        @SerialName("through_commit_index") public val throughCommitIndex: Long,
        @SerialName("through_part_index") public val throughPartIndex: Int,
    ) : Artifact {
        init { require(throughCommitIndex > 0L && throughPartIndex >= 0) }
    }

    public val cut: CompactionCut
        get() = when (val value = artifact) {
            null -> CompactionCut.None
            is Native -> CompactionCut.Native
            is Summary -> CompactionCut.Summary(value.summary)
            is Handoff -> CompactionCut.Handoff(value.throughCommitIndex, value.throughPartIndex)
        }
}

public expect fun CompactionPoint.Handoff.render(agentId: AgentId, revertClock: Long): String
