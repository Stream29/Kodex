package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.tool.intentname.isValidIntentName
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * A watched background terminal exit or disconnect steered into the Agent.
 *
 * Kept distinct from [StableUserMessage] so UIs can render the terminal completion;
 * the model sees it as a User message. Not a [CompactionRetainedItem]: once acted on,
 * the completion is covered by the compaction summary.
 */
@Serializable
@SerialName("Work.Event.TerminalExited")
public data class StableScriptRunExitedEvent(
    @SerialName("terminal_id")
    public val terminalId: ScriptRunRef? = null,
    @SerialName("session_id")
    public val sessionId: Int? = null,
    /** The registered intent name, preserved as nonblank, single-line text. */
    public val name: String,
    public val command: String,
    public val status: Status = Status.Exited,
    @SerialName("exit_code")
    public val exitCode: Int? = null,
) : WorkCommit, AgentCommit.Steerable {
    /** Compatibility constructor for callers using the legacy integer session ID. */
    public constructor(sessionId: Int, name: String, command: String, exitCode: Int) :
        this(terminalId = null, sessionId = sessionId, name = name, command = command, exitCode = exitCode)

    init {
        require(terminalId != null || sessionId != null) { "A terminal or session ID is required." }
        require(name.isValidIntentName()) { "`name` must be nonblank, single-line text." }
    }

    @Serializable
    @SerialName("io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent.Status")
    public enum class Status {
        @SerialName("exited")
        Exited,

        @SerialName("killed")
        Killed,

        @SerialName("disconnected")
        Disconnected,
    }

    public val notice: String
        get() {
            val id = terminalId?.value ?: "#$sessionId"
            val outcome = when (status) {
                Status.Exited -> "exited with code $exitCode"
                Status.Killed -> "was killed"
                Status.Disconnected -> "disconnected (exit code unknown)"
            }
            return "Script Run $id ($name) $outcome: $command"
        }

    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> {
        return listOf(
            ResponseItem.Message(
                role = MessageRole.User,
                content = listOf(
                    ContentItem.InputText(projectedModelNotice()),
                ),
            ),
        )
    }
}
