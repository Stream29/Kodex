package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecClient

internal data class KodexAgentFixedTools(
    val tools: List<Tool>,
    val unifiedExecToolClient: UnifiedExecClient,
)

internal fun KodexAgentState.fixedTools(
    dependencies: KodexAgentDependencies,
    invocationId: String,
    environmentId: String,
): KodexAgentFixedTools {
    val (tools, execClient) = checkNotNull(
        dependencies.toolSetFactory?.invoke(this, dependencies, invocationId, environmentId),
    ) { "No tool set configured for environment '$environmentId'." }
    return KodexAgentFixedTools(tools, execClient)
}
