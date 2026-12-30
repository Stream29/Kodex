package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmConfig
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.ExecutionWorkspace
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRejection
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

internal fun executionTarget(cwd: AgentCwd?, config: LlmConfig): ExecutionConfigurationIntent.Target =
    ExecutionConfigurationIntent.Target(cwd?.let(::ExecutionWorkspace), config)

@OptIn(ExperimentalUuidApi::class)
internal suspend fun BuiltInSessionCore.switchExecution(
    agentId: AgentId,
    intent: ExecutionConfigurationIntent,
    expectedRevertClock: RevertClock,
    resume: Boolean?,
): ReconfigureAgentExecutionResult {
    if (subscriptions.head.value.revertClock != expectedRevertClock) {
        return ReconfigureAgentExecutionResult.Rejected(ReconfigureAgentExecutionRejection.BaselineMismatch)
    }
    val request = TurnControlRequests.SwitchLlm(Uuid.random().toString(), expectedRevertClock, intent, resume)
    admit { runtime.switchLlm(agentId, request) }
    return ReconfigureAgentExecutionResult.Accepted
}
