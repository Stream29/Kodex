package io.github.stream29.kodex.agentstorage.cleanmodels.unstable

import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.tool.unifiedexec.SpawnTerminalArguments
import io.github.stream29.kodex.tool.unifiedexec.WriteStdinArguments
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Strongly typed command or process input awaiting a result. */
@Serializable
public sealed interface PendingCommandExecutionAction {
    /** Starts a shell command through `exec_command`. */
    @Serializable
    @SerialName("exec_command")
    public data class ExecCommand(
        public val arguments: ExecCommandArguments,
    ) : PendingCommandExecutionAction

    /** Writes to or polls a running unified-exec session. */
    @Serializable
    @SerialName("write_stdin")
    public data class WriteStdin(
        public val arguments: WriteStdinArguments,
    ) : PendingCommandExecutionAction

    @Serializable
    @SerialName("spawn_terminal")
    public data class SpawnTerminal(
        public val arguments: SpawnTerminalArguments,
    ) : PendingCommandExecutionAction
}
