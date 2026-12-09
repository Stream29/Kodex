package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.AgentWorkspaceSnapshot
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import kotlinx.coroutines.flow.StateFlow

/** Shared empty state for Agent handles whose daemon binding has not loaded yet. */
public expect fun defaultAgentEnvironmentIdState(): StateFlow<String>

/** Shared constant state flow carrying `null` when no live [EnvironmentDescriptor] is bound. */
public expect fun defaultAgentEnvironmentDescriptorState(): StateFlow<EnvironmentDescriptor?>

/** Shared constant state flow carrying `null` when no combined workspace snapshot is exposed. */
public expect fun defaultAgentWorkspaceState(): StateFlow<AgentWorkspaceSnapshot?>

/** Shared constant state flow carrying [AgentWorkspaceSyncState.Synced] for non-workspace-synced views. */
public expect fun defaultAgentWorkspaceSyncState(): StateFlow<AgentWorkspaceSyncState>

/** Shared constant state flow carrying `null` when no latest [LlmRequestMeta] is exposed. */
public expect fun defaultAgentLlmRequestMetaState(): StateFlow<LlmRequestMeta?>

/** Shared constant state flow carrying `null` when no [ExecutionUnavailableReason] is active. */
public expect fun defaultAgentExecutionUnavailableState(): StateFlow<ExecutionUnavailableReason?>

/** Shared constant state flow carrying an empty list of [ProviderCatalogEntry]. */
public expect fun defaultAgentProviderCatalogState(): StateFlow<List<ProviderCatalogEntry>>

/** Shared constant state flow carrying an empty list of [AcpConfigOption]. */
public expect fun defaultAgentAcpConfigOptionsState(): StateFlow<List<AcpConfigOption>>
