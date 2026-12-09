package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.AgentWorkspaceSnapshot
import io.github.stream29.kodex.app.settings.contract.ExecutionUnavailableReason
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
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

private val DefaultNullLlmRequestMetaFlow: StateFlow<LlmRequestMeta?> =
    MutableStateFlow<LlmRequestMeta?>(null).asStateFlow()

private val DefaultNullExecutionUnavailableFlow: StateFlow<ExecutionUnavailableReason?> =
    MutableStateFlow<ExecutionUnavailableReason?>(null).asStateFlow()

private val DefaultEmptyProviderCatalogFlow: StateFlow<List<ProviderCatalogEntry>> =
    MutableStateFlow<List<ProviderCatalogEntry>>(emptyList()).asStateFlow()

private val DefaultEmptyAcpConfigOptionsFlow: StateFlow<List<AcpConfigOption>> =
    MutableStateFlow<List<AcpConfigOption>>(emptyList()).asStateFlow()

public actual fun defaultAgentEnvironmentIdState(): StateFlow<String> = UnboundEnvironmentIdFlow

public actual fun defaultAgentEnvironmentDescriptorState(): StateFlow<EnvironmentDescriptor?> =
    DefaultNullEnvironmentDescriptorFlow

public actual fun defaultAgentWorkspaceState(): StateFlow<AgentWorkspaceSnapshot?> =
    DefaultNullWorkspaceFlow

public actual fun defaultAgentWorkspaceSyncState(): StateFlow<AgentWorkspaceSyncState> =
    DefaultSyncedWorkspaceFlow

public actual fun defaultAgentLlmRequestMetaState(): StateFlow<LlmRequestMeta?> =
    DefaultNullLlmRequestMetaFlow

public actual fun defaultAgentExecutionUnavailableState(): StateFlow<ExecutionUnavailableReason?> =
    DefaultNullExecutionUnavailableFlow

public actual fun defaultAgentProviderCatalogState(): StateFlow<List<ProviderCatalogEntry>> =
    DefaultEmptyProviderCatalogFlow

public actual fun defaultAgentAcpConfigOptionsState(): StateFlow<List<AcpConfigOption>> =
    DefaultEmptyAcpConfigOptionsFlow
