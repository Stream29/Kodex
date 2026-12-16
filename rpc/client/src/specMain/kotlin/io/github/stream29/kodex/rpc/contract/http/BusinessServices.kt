package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsSnapshot
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.flow.Flow

/** Service ports borrow backend capabilities. There is no shared connection or generic invocation in this API. */
public interface FrontendBusiness {
    public val global: GlobalBusiness
    public val agent: AgentBusiness
}

/**
 * Application-wide business capabilities. A Flow initially gives the current value, then source
 * updates, not a replayable log. Collection owns only its subscription. CAS false is a known
 * mismatch; acknowledgement loss is never a false return or automatic write retry.
 */
public interface GlobalBusiness {
    public suspend fun listDeviceTokens(): List<AccessDeviceToken>
    public suspend fun createDeviceToken(request: CreateAccessDeviceToken): IssuedAccessDeviceToken
    public suspend fun revokeDeviceToken(id: String): Boolean
    public suspend fun listPasskeys(): List<AccessPasskey>
    public suspend fun deletePasskey(id: String): Boolean
    public suspend fun changeAccessPassword(request: ChangeAccessPassword): AccessPasswordChangeResult
    public suspend fun logoutAllBrowserSessions()
    public suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult
    public suspend fun listDirectories(query: DirectoryQuery): DirectoryListResult
    /**
     * Lists directory metadata on the requested environment.
     * @throws BusinessCallException if the target rejects the read or cannot be reached (UNAVAILABLE).
     */
    public suspend fun listWorkspaceEntries(query: WorkspaceEntriesQuery): WorkspaceEntriesResult
    /**
     * Opens the original file at the same environment path as a preview. A lost reply must not trigger replay.
     * @throws BusinessCallException if the target rejects the request or cannot be reached (UNAVAILABLE).
     */
    public suspend fun openWorkspaceFileLocally(query: WorkspaceFileQuery): WorkspaceFileOpenLocalResult
    public fun getFrontendSettingsFlow(): Flow<CliFrontendSettings>
    public suspend fun compareAndSetFrontendSettings(expect: CliFrontendSettings, update: CliFrontendSettings): Boolean
    public fun getSettingsFlow(): Flow<BackendSettings>
    public suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean

    // --- Providers Registry, Per-Provider Catalog & Per-Provider Account Usage ---
    public suspend fun listProviders(): List<ProviderSummary>
    public fun getProvidersFlow(): Flow<List<ProviderSummary>>
    public suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest): ProviderSummary
    public suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary
    public suspend fun deleteProvider(providerId: String): Boolean
    public suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult
    public fun getProviderCatalogsFlow(): Flow<List<ProviderCatalogEntry>>
    public suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult
    public fun getProviderAccountUsageFlow(providerId: String): Flow<SettingsAccountUsageState>
    public suspend fun refreshProviderAccountUsage(providerId: String)
    public fun getAcpClientAccountUsageFlow(clientId: String): Flow<AcpAccountUsageState>
    public suspend fun refreshAcpClientAccountUsage(clientId: String, maxAgeSeconds: Long?)
    public suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome

    // --- ACP Client Profiles ---
    public suspend fun listAcpClientConfigs(): List<AcpClientConfig>
    public suspend fun upsertAcpClientConfig(
        id: String? = null,
        name: String,
        environmentId: String,
        command: String,
        args: List<String> = emptyList(),
        defaults: Map<String, String> = emptyMap(),
    ): AcpClientConfig
    public suspend fun deleteAcpClientConfig(id: String): Boolean
    public suspend fun probeAcpClientConfigOptions(id: String, cwd: String? = null): AcpClientConfig

    /** One start; a lost reply cannot be recovered by retrying start or looking up the target. */
    public suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted
    /** Each subscription starts with the current state of [ref] and ends after a terminal value. */
    public fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState>
    /** Releases only preparation/pending callback; not accepted exchange or persistence. */
    public suspend fun releasePendingOAuthAttempt(ref: AttemptRef)
    /** Requests cancellation even after callback acceptance; never rolls back proven commits. */
    public suspend fun cancelOAuthAttempt(ref: AttemptRef)
    public suspend fun reportFrontendError(message: String?)
    public fun getMcpServersFlow(): Flow<List<McpManagedServerState>>
    public suspend fun reconnectMcpServer(serverName: String)
    public suspend fun logoutMcpServer(serverName: String)
    public fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>>
    public suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean
    public suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor
    public suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest): EnvironmentConnectCommand
    public suspend fun listEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog
    public suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog
    public suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog
    public suspend fun setEnvironmentDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog
    public suspend fun refreshEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog
    /** Best-effort errors from all agents, with no initial value or replay. */
    public fun turnErrors(): Flow<AgentTurnError>
    public fun unifiedSessionCatalogNonce(): Flow<Long>
    public suspend fun readCatalog(query: CatalogReadQuery): CatalogReadResult
    public suspend fun readTabs(query: TabsQuery): TabsSnapshot
    public suspend fun listSessionGroupHeads(): List<UnifiedSessionGroupSummary>
    public suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage
    public suspend fun listTaskSessions(query: UnifiedTasksQuery = UnifiedTasksQuery()): UnifiedTasksSnapshot

    /** Reads direct children and the immediate parent without opening an Agent. Refresh on [unifiedSessionCatalogNonce]. */
    public suspend fun listSubagents(agentId: AgentId, query: SubagentsQuery = SubagentsQuery()): SubagentsSnapshot =
        throw UnsupportedOperationException("Subagent catalog is not available.")
    public suspend fun isRootAgent(agentId: AgentId): Boolean
    public suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult
    public suspend fun deleteSchedule(scheduleId: Long): Boolean
    /** Emits the initial Operator catalog and subsequent distinct full snapshots. */
    public fun getSchedulesFlow(): Flow<List<ManagedScheduleEntry>>
    /** Updates the supplied fields without changing the target. */
    public suspend fun updateSchedule(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec? = null,
        description: String? = null,
    ): ScheduleRecord
    public suspend fun forkAgentHistory(agentId: AgentId, untilExclusive: Int, expectedCacheNonce: Long): AgentId
    public suspend fun deleteSession(rootAgentId: AgentId): Boolean
    public suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    public suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    public fun listEnvironmentTerminalsFlow(
        environmentName: String? = null,
        agentId: AgentId? = null,
    ): Flow<List<EnvironmentTerminalSummary>>
    /**
     * One ordered stream attempt starting at [offset]. A clean EOF completes the flow.
     * On a transient transport interruption, reopen at the last applied slice's `nextOffset`.
     */
    public fun followEnvironmentTerminalOutput(
        ref: EnvironmentTerminalRef,
        offset: ULong = 0uL,
    ): Flow<EnvironmentTerminalOutputFrame>
    public suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef)
}
