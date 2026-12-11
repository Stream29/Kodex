@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.tool.unifiedexec

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecutionAction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecutionAction
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.contract.typedTool
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecTools.ExecCommandName
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecTools.SpawnTerminalName

internal actual object UnifiedExecToolImplementation {
    public actual val spawnTerminalSpec: ResponsesApiTool =
        ResponsesApiTool(
            name = SpawnTerminalName,
            description = "Starts a command in a PTY and assigns a terminal_id. " +
                "With a positive timeout, this call then awaits completion, interruption, or the timeout in seconds. " +
                "A timeout returns a snapshot without stopping the process. " +
                "For a daemon or server, use timeout = 0 and notify_on_exit = false " +
                "to return without waiting or receiving a background exit notification.",
            parameters = SpawnTerminalParametersSchema,
        )

    public actual val execCommandSpec: ResponsesApiTool =
        ResponsesApiTool(
            name = ExecCommandName,
            description = renderExecCommandDescription(execCommandHostPlatform),
            strict = false,
            parameters = ExecCommandParametersSchema,
        )

    /** Creates the unified-exec model tool around [client]. */
    public actual fun createTool(client: UnifiedExecClient): Tool =
        CloseableUnifiedExecTool(
            delegate = typedTool(
                spec = execCommandSpec,
                select = { event ->
                    (event as? PendingCommandExecution)
                        ?.takeIf { it.action is PendingCommandExecutionAction.ExecCommand }
                },
            ) { pending ->
                val action = pending.action as PendingCommandExecutionAction.ExecCommand
                try {
                    StableCommandExecution(
                        callId = pending.callId,
                        itemId = pending.itemId,
                        action = StableCommandExecutionAction.ExecCommand(action.arguments),
                        result = StableCommandExecutionResult.Output(
                            client.execCommand(action.arguments),
                        ),
                    )
                } catch (failure: UnifiedExecToolException) {
                    StableCommandExecution(
                        callId = pending.callId,
                        itemId = pending.itemId,
                        action = StableCommandExecutionAction.ExecCommand(action.arguments),
                        result = StableCommandExecutionResult.Failure(
                            failure.message ?: "exec_command failed.",
                        ),
                    )
                }
            },
            client = client,
        )
}

private class CloseableUnifiedExecTool(
    private val delegate: Tool,
    private val client: UnifiedExecClient,
) : Tool {
    override val spec: ResponsesApiTool
        get() = delegate.spec as ResponsesApiTool

    override suspend fun handle(pending: PendingToolCall): AgentCommit.CompletedTool =
        delegate.handle(pending)

    override fun close() {
        client.close()
    }
}
