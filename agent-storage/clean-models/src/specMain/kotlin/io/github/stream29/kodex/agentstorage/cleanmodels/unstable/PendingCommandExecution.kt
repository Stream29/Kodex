package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import io.github.stream29.kodex.openai.ResponseItemId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Local command or process interaction waiting for execution. */
@Serializable
@SerialName("command_execution")
public data class PendingCommandExecution(
    @SerialName("call_id")
    override val callId: String,
    @SerialName("item_id")
    override val itemId: ResponseItemId? = null,
    public val action: PendingCommandExecutionAction,
) : PendingToolCall {
    override val toolName: String
        get() = when (action) {
            is PendingCommandExecutionAction.ExecCommand -> "exec_command"
            is PendingCommandExecutionAction.WriteStdin -> "write_stdin"
            is PendingCommandExecutionAction.SpawnTerminal -> "spawn_terminal"
        }
    override val toolNamespace: String? = null
}
