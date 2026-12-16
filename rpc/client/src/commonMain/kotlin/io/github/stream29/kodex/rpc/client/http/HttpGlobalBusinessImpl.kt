package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters as P
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests as B
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow

public actual fun httpGlobalBusiness(client: BusinessHttpClient): GlobalBusiness = HttpGlobalBusiness(client)

private class HttpGlobalBusiness(
    private val http: BusinessHttpClient,
) : GlobalBusiness {
    private suspend fun <R> call(route: BusinessHttpRoute<Unit, Unit, R>) = http.unary(route, Unit, Unit)
    private suspend fun <B, R> call(route: BusinessHttpRoute<Unit, B, R>, body: B) = http.unary(route, Unit, body)
    private fun <R> watch(route: BusinessHttpRoute<Unit, Unit, R>) = http.snapshots(route, Unit, Unit)

    override fun turnErrors(): Flow<AgentTurnError> = watch(G.turnErrors)

    override suspend fun listDeviceTokens() = call(G.listDeviceTokens)
    override suspend fun createDeviceToken(request: CreateAccessDeviceToken) = call(G.createDeviceToken, request)
    override suspend fun revokeDeviceToken(id: String) = call(G.revokeDeviceToken, B.AccessId(id))
    override suspend fun listPasskeys() = call(G.listPasskeys)
    override suspend fun deletePasskey(id: String) = call(G.deletePasskey, B.AccessId(id))
    override suspend fun changeAccessPassword(request: ChangeAccessPassword) = call(G.changeAccessPassword, request)
    override suspend fun logoutAllBrowserSessions() = call(G.logoutAllBrowserSessions)

    override suspend fun validateDirectory(query: DirectoryQuery) = call(G.validateDirectory, query)
    override suspend fun listDirectories(query: DirectoryQuery) = call(G.listDirectories, query)
    override suspend fun listWorkspaceEntries(query: WorkspaceEntriesQuery): WorkspaceEntriesResult =
        call(G.listWorkspaceEntries, query)
    override suspend fun openWorkspaceFileLocally(query: WorkspaceFileQuery): WorkspaceFileOpenLocalResult =
        call(G.openWorkspaceFileLocally, query)

    override fun getFrontendSettingsFlow() = watch(G.getFrontendSettingsFlow)
    override suspend fun compareAndSetFrontendSettings(expect: CliFrontendSettings, update: CliFrontendSettings) =
        call(G.compareAndSetFrontendSettings, B.CompareAndSet(expect, update))
    override fun getSettingsFlow() = watch(G.getSettingsFlow)
    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings) =
        call(G.compareAndSetSettings, B.CompareAndSet(expect, update))

    override suspend fun listProviders(): List<ProviderSummary> = call(G.listProviders)
    override fun getProvidersFlow(): Flow<List<ProviderSummary>> = watch(G.getProvidersFlow)
    override suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest): ProviderSummary =
        call(G.upsertApiKeyProvider, request)
    override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary =
        call(G.updateProvider, request)
    override suspend fun deleteProvider(providerId: String): Boolean =
        call(G.deleteProvider, B.ProviderId(providerId))
    override suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult =
        call(G.testProviderConnection, B.ProviderId(providerId))
    override fun getProviderCatalogsFlow(): Flow<List<ProviderCatalogEntry>> = watch(G.getProviderCatalogsFlow)
    override suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult =
        call(G.refreshProviderModelCatalog, B.ProviderId(providerId))
    override fun getProviderAccountUsageFlow(providerId: String): Flow<SettingsAccountUsageState> =
        http.snapshots(G.getProviderAccountUsageFlow, P.Provider(providerId), Unit)
    override suspend fun refreshProviderAccountUsage(providerId: String) =
        http.unary(G.refreshProviderAccountUsage, P.Provider(providerId), Unit)
    override fun getAcpClientAccountUsageFlow(clientId: String): Flow<AcpAccountUsageState> =
        flow {
            var hadSnapshot = false
            http.snapshots(G.getAcpClientAccountUsageFlow, P.AcpClient(clientId), Unit).catch { failure ->
                // Standalone SSE cannot distinguish a clean EOF from a truncated connection.
                // Re-opening a deleted resource returns 404; only an already-open stream ends normally.
                if (!hadSnapshot || (failure as? BusinessCallException)?.reportedError?.code !=
                    BusinessErrorCode.ACP_CLIENT_NOT_FOUND) throw failure
            }.collect {
                hadSnapshot = true
                emit(it)
            }
        }
    override suspend fun refreshAcpClientAccountUsage(clientId: String, maxAgeSeconds: Long?) =
        http.unary(G.refreshAcpClientAccountUsage, P.AcpClient(clientId), B.RefreshAcpClientUsage(maxAgeSeconds))
    override suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome =
        http.unary(G.consumeProviderUsageReset, P.Provider(providerId), B.ConsumeReset(creditId))

    override suspend fun listAcpClientConfigs(): List<AcpClientConfig> = call(G.listAcpClientConfigs)
    override suspend fun upsertAcpClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig = call(G.upsertAcpClientConfig, B.UpsertAcpClientConfig(id, name, environmentId, command, args, defaults))
    override suspend fun deleteAcpClientConfig(id: String): Boolean =
        call(G.deleteAcpClientConfig, B.DeleteAcpClientConfig(id))
    override suspend fun probeAcpClientConfigOptions(id: String, cwd: String?): AcpClientConfig =
        call(G.probeAcpClientConfigOptions, B.ProbeAcpClientConfig(id, cwd))

    override suspend fun startOAuthAttempt(target: OAuthTarget) = call(G.startOAuthAttempt, B.StartOAuth(target))
    override fun observeOAuthAttempt(ref: AttemptRef) = http.oauthAttemptStates(ref)
    override suspend fun releasePendingOAuthAttempt(ref: AttemptRef) =
        http.unary(G.releasePendingOAuthAttempt, P.Attempt(ref), Unit)
    override suspend fun cancelOAuthAttempt(ref: AttemptRef) =
        http.unary(G.cancelOAuthAttempt, P.Attempt(ref), Unit)
    override suspend fun reportFrontendError(message: String?) = call(G.reportFrontendError, B.FrontendError(message))

    override fun getMcpServersFlow() = watch(G.getMcpServersFlow)
    override suspend fun reconnectMcpServer(serverName: String) = call(G.reconnectMcpServer, B.McpServer(serverName))
    override suspend fun logoutMcpServer(serverName: String) = call(G.logoutMcpServer, B.McpServer(serverName))

    override fun getEnvironmentsFlow() = watch(G.getEnvironmentsFlow)
    override suspend fun revokeEnvironment(environmentId: EnvironmentId) =
        call(G.revokeEnvironment, B.RevokeEnvironment(environmentId))
    override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String) =
        call(G.renameEnvironment, B.RenameEnvironment(environmentId, displayName))
    override suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest) =
        call(G.createEnvironmentConnectCommand, request)
    override suspend fun listEnvironmentShells(environmentId: EnvironmentId) =
        http.unary(G.listEnvironmentShells, P.Environment(environmentId), Unit)
    override suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest) =
        call(G.upsertEnvironmentShell, request)
    override suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest) =
        call(G.deleteEnvironmentShell, request)
    override suspend fun setEnvironmentDefaultShell(request: SetEnvironmentDefaultShellRequest) =
        call(G.setEnvironmentDefaultShell, request)
    override suspend fun refreshEnvironmentShells(environmentId: EnvironmentId) =
        http.unary(G.refreshEnvironmentShells, P.Environment(environmentId), Unit)
    override fun unifiedSessionCatalogNonce() = watch(G.unifiedSessionCatalogNonce)
    override suspend fun readCatalog(query: CatalogReadQuery) = call(G.readCatalog, query)
    override suspend fun readTabs(query: TabsQuery) = call(G.readTabs, query)
    override suspend fun listSessionGroupHeads() = call(G.listSessionGroupHeads)
    override suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery) = call(G.listUnifiedSessionsInGroup, query)
    override suspend fun listTaskSessions(query: UnifiedTasksQuery) = call(G.listTaskSessions, query)
    override suspend fun listSubagents(agentId: AgentId, query: io.github.stream29.kodex.rpc.models.SubagentsQuery) =
        http.unary(G.listSubagents, P.Agent(agentId), query)
    override suspend fun isRootAgent(agentId: AgentId) = http.unary(G.isRootAgent, P.Agent(agentId), Unit)
    override suspend fun spawnSession(request: SessionSpawnRequest) = call(G.spawnSession, request)

    override suspend fun deleteSchedule(scheduleId: Long) = call(G.deleteSchedule, B.DeleteSchedule(scheduleId))
    override fun getSchedulesFlow() = watch(G.getSchedulesFlow)
    override suspend fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) =
        call(G.updateSchedule, B.UpdateSchedule(scheduleId, trigger, description))

    override suspend fun forkAgentHistory(agentId: AgentId, untilExclusive: Int, expectedCacheNonce: Long) =
        http.unary(G.forkAgentHistory, P.Agent(agentId), B.HistoryBoundary(untilExclusive, expectedCacheNonce))
    override suspend fun deleteSession(rootAgentId: AgentId) = http.unary(G.deleteSession, P.Root(rootAgentId), Unit)
    override suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt =
        http.unary(G.archiveSession, P.Root(rootAgentId), Unit)
    override suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt =
        http.unary(G.unarchiveSession, P.Root(rootAgentId), Unit)

    override fun listEnvironmentTerminalsFlow(environmentName: String?, agentId: AgentId?) =
        http.snapshots(G.listEnvironmentTerminalsFlow, Unit, B.EnvironmentTerminalList(environmentName, agentId))
    override fun followEnvironmentTerminalOutput(
        ref: EnvironmentTerminalRef,
        offset: ULong,
    ): Flow<EnvironmentTerminalOutputFrame> = http.snapshots(
        G.followEnvironmentTerminalOutput,
        P.TerminalFollow(ref, offset),
        Unit,
    )
    override suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef) =
        http.unary(G.killEnvironmentTerminal, P.Terminal(ref), Unit)
}
