package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

@Serializable
public data class HistoryPosition(public val index: Int, public val ordinal: Int) : Comparable<HistoryPosition> {
    override fun compareTo(other: HistoryPosition): Int =
        index.compareTo(other.index).takeIf { it != 0 } ?: ordinal.compareTo(other.ordinal)
}

public val IndexedAgentCommit.position: HistoryPosition get() = HistoryPosition(index, ordinal)

@Serializable
public enum class SwitchMode { Continue, Replay, Clip, Compact, ReadHistory }

/** Null [through] denotes the last record of the switch batch itself, never a predicted head. */
@Serializable
public data class SwitchBoundary(
    public val through: HistoryPosition? = null,
    public val readHistory: Boolean = false,
)

/** The initial marker is last in its batch. Later progress always points to that original marker. */
@Serializable
@OptIn(ExperimentalSerializationApi::class)
@SerialName("switch_handoff")
public data class StableSwitchHandoff(
    public val mode: SwitchMode,
    public val retriesRemaining: Int,
    public val through: HistoryPosition? = null,
    public val clipped: List<HistoryPosition> = emptyList(),
    public val compressionUsed: Boolean = false,
    public val accepted: Boolean = false,
    public val rejectedTokens: Long? = null,
    public val reason: String? = null,
    /** A rejected request or interrupted summary must resume selection, not send the old view. */
    public val selecting: Boolean = false,
    public val upstreamRejected: Boolean = false,
    /** The original native checkpoint cannot be used again when interrupted selection resumes. */
    public val unreadableNativeCheckpoint: Boolean = false,
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    public val progress: List<StableMessageCommit> = emptyList(),
) : AgentCommit {
    init {
        require(retriesRemaining >= 0)
        require((mode == SwitchMode.Clip) == clipped.isNotEmpty())
    }
}

/** Every replacement keeps a complete call/result pair or replaces the entire pair with a fact. */
public fun IndexedAgentCommit.clippedToolOrNull(): AgentCommit? {
    val reference = "Details omitted; read agent_commits ($index,$ordinal) with kodex agent sql. Do not rerun."
    return when (val item = commit) {
        is StableSpawnTerminal -> when (val result = item.result) {
            is StableSpawnTerminalResult.Output -> {
                if (result.value.status != TerminalExecutionStatus.Exited &&
                    result.value.status != TerminalExecutionStatus.Killed
                ) return null
                item.copy(result = StableSpawnTerminalResult.Output(result.value.copy(output = reference)))
            }
            is StableSpawnTerminalResult.Failure -> null
        }
        is StableFallbackJsonTool -> item.copy(result = JsonPrimitive(reference))
        is StablePatch -> if (item.result is StablePatchToolExecutionResult.Success) {
            StableDeveloperMessage(listOf(io.github.stream29.kodex.openai.ContentItem.InputText(
                "Prior apply_patch ${item.callId} succeeded. $reference",
            )))
        } else null
        else -> null
    }
}
