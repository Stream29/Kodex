package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.AgentWorkspaceSnapshot
import kotlinx.coroutines.flow.StateFlow

/** Shared empty state for Agent handles whose daemon binding has not loaded yet. */
public expect fun defaultAgentEnvironmentIdState(): StateFlow<String>

/** Shared constant state flow carrying `null` when no live [EnvironmentDescriptor] is bound. */
public expect fun defaultAgentEnvironmentDescriptorState(): StateFlow<EnvironmentDescriptor?>

/** Shared constant state flow carrying `null` when no combined workspace snapshot is exposed. */
public expect fun defaultAgentWorkspaceState(): StateFlow<AgentWorkspaceSnapshot?>

/** Shared constant state flow carrying [AgentWorkspaceSyncState.Synced] for non-workspace-synced views. */
public expect fun defaultAgentWorkspaceSyncState(): StateFlow<AgentWorkspaceSyncState>
