package io.github.stream29.kodex.cli.agent

import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot

public actual fun AgentRuntimeControl.label(): String = when (this) {
    AgentRuntimeControl.Stop -> "Stop"
    AgentRuntimeControl.ClearPending -> "Clear pending"
    AgentRuntimeControl.Resume -> "Resume"
    AgentRuntimeControl.Compact -> "Compact"
}

public actual fun AgentStateSnapshot.runtimeControls(turnState: TurnState): List<AgentRuntimeControl> {
    if (turnState != TurnState.NotActive) return listOf(AgentRuntimeControl.Stop)
    return when (this) {
        AgentStateSnapshot.Empty, AgentStateSnapshot.Compacted -> emptyList()
        AgentStateSnapshot.AssistantFinal -> listOf(AgentRuntimeControl.Compact)
        AgentStateSnapshot.UserMessage, AgentStateSnapshot.AssistantCommentary,
        AgentStateSnapshot.ToolCompleted, AgentStateSnapshot.Error ->
            listOf(AgentRuntimeControl.Resume, AgentRuntimeControl.Compact)
        is AgentStateSnapshot.ToolPending -> listOf(AgentRuntimeControl.Resume, AgentRuntimeControl.ClearPending)
        is AgentStateSnapshot.AwaitPending -> listOf(AgentRuntimeControl.ClearPending)
    }
}
