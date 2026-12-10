package io.github.stream29.kodex.cli.agent

import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot

/** One action available for an Agent in its compact toolbar. */
public enum class AgentRuntimeControl {
    Stop,
    ClearPending,
    Resume,
    Compact,
}

/** Presentation only: the backend still checks command admission at execution. */
public expect fun AgentStateSnapshot.runtimeControls(turnState: TurnState): List<AgentRuntimeControl>

public expect fun AgentRuntimeControl.label(): String
