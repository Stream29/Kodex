package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.AgentWorkspaceSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private val UnboundEnvironmentIdFlow: StateFlow<String> = MutableStateFlow("").asStateFlow()

private val DefaultNullEnvironmentDescriptorFlow: StateFlow<EnvironmentDescriptor?> =
    MutableStateFlow<EnvironmentDescriptor?>(null).asStateFlow()

private val DefaultNullWorkspaceFlow: StateFlow<AgentWorkspaceSnapshot?> =
    MutableStateFlow<AgentWorkspaceSnapshot?>(null).asStateFlow()

private val DefaultSyncedWorkspaceFlow: StateFlow<AgentWorkspaceSyncState> =
    MutableStateFlow<AgentWorkspaceSyncState>(AgentWorkspaceSyncState.Synced).asStateFlow()

public actual fun defaultAgentEnvironmentIdState(): StateFlow<String> = UnboundEnvironmentIdFlow

public actual fun defaultAgentEnvironmentDescriptorState(): StateFlow<EnvironmentDescriptor?> =
    DefaultNullEnvironmentDescriptorFlow

public actual fun defaultAgentWorkspaceState(): StateFlow<AgentWorkspaceSnapshot?> =
    DefaultNullWorkspaceFlow

public actual fun defaultAgentWorkspaceSyncState(): StateFlow<AgentWorkspaceSyncState> =
    DefaultSyncedWorkspaceFlow
