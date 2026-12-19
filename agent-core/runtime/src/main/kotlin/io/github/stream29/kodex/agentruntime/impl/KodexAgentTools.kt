package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.tool.visibleToolSpecs
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient

internal data class KodexAgentFixedTools(
    val tools: List<Tool>,
    val spawnTerminalClient: SpawnTerminalClient,
) {
    val specs = visibleToolSpecs(tools.map { it.spec })
}

internal fun KodexAgentStorage.fixedTools(
    dependencies: KodexAgentDependencies,
    invocationId: String,
): KodexAgentFixedTools {
    val (tools, execClient) = checkNotNull(
        dependencies.toolSetFactory?.invoke(this, dependencies, invocationId),
    ) { "No tool set configured for this Agent runtime." }
    return KodexAgentFixedTools(tools, execClient)
}
