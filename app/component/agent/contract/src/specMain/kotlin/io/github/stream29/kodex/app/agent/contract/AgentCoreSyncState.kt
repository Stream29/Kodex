package io.github.stream29.kodex.app.agent.contract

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
