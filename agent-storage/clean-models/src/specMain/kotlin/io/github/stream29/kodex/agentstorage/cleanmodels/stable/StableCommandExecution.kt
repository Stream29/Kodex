package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.stableFunctionCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.stableJsonOutput
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.stableTextOutput
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.SpawnTerminalArguments
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecOutput
import io.github.stream29.kodex.tool.unifiedexec.WriteStdinArguments
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Stable clean projection of a command execution or process interaction.
 *
 * [action] distinguishes the local unified-exec functions without retaining
 * their raw JSON arguments.
 */
@Serializable
@SerialName("command_execution_tool_event")
public data class StableCommandExecution(
    @SerialName("call_id")
    public val callId: String,
    @SerialName("item_id")
    public val itemId: ResponseItemId? = null,
    public val action: StableCommandExecutionAction,
    public val result: StableCommandExecutionResult,
) : WorkCommit, AgentCommit.CompletedTool, ExpandableToolCommit {
    public fun toResponseHistoryItems(): List<ResponseItem.HistoryItem> =
        listOf(
            action.toFunctionCall(callId, itemId),
            result.toFunctionOutput(callId),
        )
}

/** Strongly typed command or process interaction. */
@Serializable
public sealed interface StableCommandExecutionAction {
    /** Starts a shell command through `exec_command`. */
    @Serializable
    @SerialName("exec_command")
    public data class ExecCommand(
        public val arguments: ExecCommandArguments,
    ) : StableCommandExecutionAction

    /** Writes to or polls a running unified-exec session. */
    @Serializable
    @SerialName("write_stdin")
    public data class WriteStdin(
        public val arguments: WriteStdinArguments,
    ) : StableCommandExecutionAction

    @Serializable
    @SerialName("spawn_terminal")
    public data class SpawnTerminal(
        public val arguments: SpawnTerminalArguments,
    ) : StableCommandExecutionAction
}

/** Completed local command outcome. */
@Serializable
public sealed interface StableCommandExecutionResult {
    /** Structured output returned by a command execution tool. */
    @Serializable
    @SerialName("output")
    public data class Output(
        public val value: UnifiedExecOutput,
    ) : StableCommandExecutionResult

    /** Command execution failed before a structured output was produced. */
    @Serializable
    @SerialName("failure")
    public data class Failure(
        public val message: String,
    ) : StableCommandExecutionResult
}

private fun StableCommandExecutionAction.toFunctionCall(
    callId: String,
    itemId: ResponseItemId?,
): ResponseItem.FunctionCall =
    when (this) {
        is StableCommandExecutionAction.ExecCommand ->
            stableFunctionCall(
                callId = callId,
                itemId = itemId,
                name = "exec_command",
                serializer = ExecCommandArguments.serializer(),
                arguments = arguments,
            )

        is StableCommandExecutionAction.WriteStdin ->
            stableFunctionCall(
                callId = callId,
                itemId = itemId,
                name = "write_stdin",
                serializer = WriteStdinArguments.serializer(),
                arguments = arguments,
            )

        is StableCommandExecutionAction.SpawnTerminal ->
            stableFunctionCall(
                callId = callId,
                itemId = itemId,
                name = "spawn_terminal",
                serializer = SpawnTerminalArguments.serializer(),
                arguments = arguments,
            )
    }

private fun StableCommandExecutionResult.toFunctionOutput(
    callId: String,
): ResponseItem.FunctionCallOutput =
    when (this) {
        is StableCommandExecutionResult.Output ->
            stableJsonOutput(
                callId = callId,
                serializer = UnifiedExecOutput.serializer(),
                result = value,
                success = true,
            )

        is StableCommandExecutionResult.Failure ->
            stableTextOutput(
                callId = callId,
                text = message,
                success = false,
            )
    }
