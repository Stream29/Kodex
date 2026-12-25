package io.github.stream29.kodex.frontend.component.agent.contract

import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.models.AgentStateValue
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Freshness of an open Agent's core observations, independent of its last known runtime state. */
public enum class AgentCoreSyncState {
    Ready,
    Reconnecting,
    Busy,
}

private val alwaysReadyCoreSync: StateFlow<AgentCoreSyncState> =
    MutableStateFlow(AgentCoreSyncState.Ready).asStateFlow()

public fun defaultAgentCoreSyncState(): StateFlow<AgentCoreSyncState> = alwaysReadyCoreSync

/**
 * Shared history-editing gate across View and RPC admission: requires a synchronized core,
 * no active turn, and a durable position outside parked [AgentStateValue.AwaitPending].
 */
public fun canEditHistory(
    coreSync: AgentCoreSyncState,
    turnState: TurnState,
    state: AgentStateValue,
): Boolean =
    coreSync == AgentCoreSyncState.Ready &&
        turnState == TurnState.NotActive &&
        state.durablePosition !is AgentStateValue.AwaitPending
