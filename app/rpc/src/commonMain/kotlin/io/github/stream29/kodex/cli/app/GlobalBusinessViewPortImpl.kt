package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionHasRunningSubagents
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject

public actual fun globalBusinessViewPort(business: GlobalBusiness): GlobalRpc = GlobalBusinessViewPort(business)

private class GlobalBusinessViewPort(private val g: GlobalBusiness) : GlobalRpc {
    override suspend fun listDeviceTokens() = g.listDeviceTokens()
    override suspend fun createDeviceToken(request: CreateAccessDeviceToken) = g.createDeviceToken(request)
    override suspend fun revokeDeviceToken(id: String) = g.revokeDeviceToken(id)
    override suspend fun listPasskeys() = g.listPasskeys()
    override suspend fun deletePasskey(id: String) = g.deletePasskey(id)
    override suspend fun changeAccessPassword(request: ChangeAccessPassword) = g.changeAccessPassword(request)
    override suspend fun logoutAllBrowserSessions() = g.logoutAllBrowserSessions()
    override suspend fun validateDirectory(query: DirectoryQuery) = g.validateDirectory(query)
    override suspend fun listDirectories(query: DirectoryQuery) = g.listDirectories(query)
    override suspend fun evaluateContextPaths(query: ContextPathQuery) = g.evaluateContextPaths(query)
    override suspend fun getFrontendSettings() = g.getFrontendSettings()
    override fun getFrontendSettingsFlow() = g.getFrontendSettingsFlow()
    override suspend fun compareAndSetFrontendSettings(expect: CliFrontendSettings, update: CliFrontendSettings) =
        g.compareAndSetFrontendSettings(expect, update)
    override suspend fun getSettings() = g.getSettings()
    override fun getSettingsFlow() = g.getSettingsFlow()
    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings) =
        g.compareAndSetSettings(expect, update)

    // --- Providers Registry, Per-Provider Catalogs & Usage ---
    override suspend fun listProviders() = g.listProviders()
    override fun getProvidersFlow() = g.getProvidersFlow()
    override suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest) =
        g.upsertCodexApiProvider(request)
    override suspend fun updateProvider(request: UpdateProviderRequest) = g.updateProvider(request)
    override suspend fun deleteProvider(providerId: String) = g.deleteProvider(providerId)
    override suspend fun testProviderConnection(providerId: String) = g.testProviderConnection(providerId)
    override suspend fun getProviderCatalogs() = g.getProviderCatalogs()
    override fun getProviderCatalogsFlow() = g.getProviderCatalogsFlow()
    override suspend fun refreshProviderModelCatalog(providerId: String) = g.refreshProviderModelCatalog(providerId)
    override suspend fun getProviderAccountUsage(providerId: String) = g.getProviderAccountUsage(providerId)
    override fun getProviderAccountUsageFlow(providerId: String) = g.getProviderAccountUsageFlow(providerId)
    override suspend fun refreshProviderAccountUsage(providerId: String) = g.refreshProviderAccountUsage(providerId)
    override suspend fun consumeProviderUsageReset(providerId: String, creditId: String) =
        g.consumeProviderUsageReset(providerId, creditId)

    // --- ACP Client Profiles ---
    override suspend fun listAcpEnvironments() = g.listAcpEnvironments()
    override suspend fun listAcpClientConfigs() = g.listAcpClientConfigs()
    override suspend fun upsertAcpClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ) = g.upsertAcpClientConfig(id, name, environmentId, command, args, defaults)
    override suspend fun deleteAcpClientConfig(id: String) = g.deleteAcpClientConfig(id)
    override suspend fun probeAcpClientConfigOptions(id: String, cwd: String?) =
        g.probeAcpClientConfigOptions(id, cwd)

    // --- Retired single-account legacy GlobalRpc members (never called by HTTP frontend) ---
    override suspend fun getModels(): List<ModelInfo> = g.getProviderCatalogs()
        .filter { ProviderCapability.Llm in it.provider.capabilities }
        .flatMap { it.models }
        .distinctBy { it.slug }
    override fun getModelsFlow(): Flow<List<ModelInfo>> = g.getProviderCatalogsFlow().map { catalogs ->
        catalogs.filter { ProviderCapability.Llm in it.provider.capabilities }
            .flatMap { it.models }
            .distinctBy { it.slug }
    }
    override suspend fun getModelCatalogStatus(): ModelCatalogStatus =
        error("Legacy single-account model catalog status is retired; use getProviderCatalogs.")
    override suspend fun refreshModelCatalog(): ModelCatalogRefreshResult =
        error("Legacy single-account model catalog refresh is retired; use refreshProviderModelCatalog.")
    override suspend fun getAuthentication(): SettingsAuthenticationState =
        error("Legacy single-account authentication is retired; use listProviders.")
    override fun getAuthenticationFlow(): Flow<SettingsAuthenticationState> =
        error("Legacy single-account authentication is retired; use getProvidersFlow.")
    override suspend fun getAccountUsage(): SettingsAccountUsageState =
        error("Legacy single-account usage is retired; use getProviderAccountUsage.")
    override fun getAccountUsageFlow(): Flow<SettingsAccountUsageState> =
        error("Legacy single-account usage is retired; use getProviderAccountUsageFlow.")
    override suspend fun refreshAccountUsage(): Unit =
        error("Legacy single-account usage is retired; use refreshProviderAccountUsage.")
    override suspend fun consumeUsageReset(creditId: String): CodexRateLimitResetOutcome =
        error("Legacy single-account usage reset is retired; use consumeProviderUsageReset.")
    override fun startOAuthLogin(target: OAuthTarget): Flow<OAuthLoginEvent> =
        error("Inject the exact-attempt login factory; there is no legacy OAuth adapter.")
    override suspend fun cancelOAuthLogin(attemptId: Long): Unit =
        error("Legacy OAuth attempt IDs cannot address HTTP OAuth.")
    override suspend fun reportFrontendError(message: String?) = g.reportFrontendError(message)
    override suspend fun removeAuthentication(credentialId: String): Unit =
        error("Legacy removeAuthentication is retired; use deleteProvider.")
    override suspend fun listOpenAiCredentials(): List<CloudOpenAiCredentialSummary> =
        error("Legacy OpenAI credentials list is retired; use listProviders.")
    override fun getOpenAiCredentialsFlow(): Flow<List<CloudOpenAiCredentialSummary>> =
        error("Legacy OpenAI credentials flow is retired; use getProvidersFlow.")
    override suspend fun renameOpenAiCredential(id: String, label: String): CloudOpenAiCredentialSummary =
        error("Legacy renameOpenAiCredential is retired; use updateProvider.")

    override suspend fun getMcpServers() = g.getMcpServers()
    override fun getMcpServersFlow() = g.getMcpServersFlow()
    override suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean) = g.setMcpServerEnabled(serverName, enabled)
    override suspend fun reconnectMcpServer(serverName: String) = g.reconnectMcpServer(serverName)
    override suspend fun logoutMcpServer(serverName: String) = g.logoutMcpServer(serverName)
    override suspend fun getSessionCatalog(includeArchived: Boolean) = g.getSessionCatalog(includeArchived)
    override suspend fun getEnvironments() = g.getEnvironments()
    override fun getEnvironmentsFlow() = g.getEnvironmentsFlow()
    override suspend fun revokeEnvironment(environmentId: EnvironmentId) = g.revokeEnvironment(environmentId)
    override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String) =
        knownRejection { g.renameEnvironment(environmentId, displayName) }
    override suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest) =
        g.createEnvironmentConnectCommand(request)
    override suspend fun getSessionEnvironmentId(rootAgentId: AgentId) = knownRejection { g.getSessionEnvironmentId(rootAgentId) }
    override fun getSessionGroupsNonceFlow() = g.getSessionGroupsNonceFlow()
    override fun unifiedSessionCatalogNonce() = g.unifiedSessionCatalogNonce()
    override suspend fun listSessionGroupHeads() = g.listSessionGroupHeads()
    override suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery) = g.listUnifiedSessionsInGroup(query)
    override suspend fun listTaskSessions(query: UnifiedTasksQuery) = g.listTaskSessions(query)
    override suspend fun listSessionGroups() = g.listSessionGroups()
    override fun getSessionGroupNonceFlow(cwd: String?, environmentId: String) = g.getSessionGroupNonceFlow(cwd, environmentId)
    override suspend fun listSessionsInGroup(cwd: String?, includeArchived: Boolean, limit: Int?, environmentId: String) =
        g.listSessionsInGroup(cwd, includeArchived, limit, environmentId)
    override suspend fun isRootAgent(agentId: AgentId) = g.isRootAgent(agentId)
    override suspend fun createSession(
        cwd: String,
        environmentId: String,
        providerId: String?,
        acpClientConfigId: String?,
        acpConfigOverrides: Map<String, String>,
    ) = g.createSession(cwd, environmentId, providerId, acpClientConfigId, acpConfigOverrides)
    override suspend fun spawnSession(request: SessionSpawnRequest) = g.spawnSession(request)
    override suspend fun queryAgentSql(sql: String) = g.queryAgentSql(sql)
    override suspend fun getAgentSqlSchema() = g.getAgentSqlSchema()
    override suspend fun createSchedule(agentId: AgentId, trigger: ScheduleTriggerSpec, description: String) =
        knownRejection { g.createSchedule(agentId, trigger, description) }
    override suspend fun listSchedules(agentId: AgentId) = g.listSchedules(agentId)
    override suspend fun deleteSchedule(scheduleId: Long) = g.deleteSchedule(scheduleId)
    override suspend fun listAllSchedules() = g.listAllSchedules()
    override fun getSchedulesFlow() = g.getSchedulesFlow()
    override suspend fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) =
        g.updateSchedule(scheduleId, trigger, description)
    override suspend fun listMcpTools() = g.listMcpTools()
    override suspend fun callMcpTool(serverName: String, toolName: String, arguments: JsonObject) =
        g.callMcpTool(serverName, toolName, arguments)
    override suspend fun archiveSession(rootAgentId: AgentId) = knownRejection { g.archiveSession(rootAgentId) }
    override suspend fun unarchiveSession(rootAgentId: AgentId) = knownRejection { g.unarchiveSession(rootAgentId) }
    override suspend fun forkAgent(agentId: AgentId) = knownRejection { g.forkAgent(agentId) }
    override suspend fun forkAgentHistory(agentId: AgentId, untilExclusive: Int, expectedCacheNonce: Long) =
        knownRejection { g.forkAgentHistory(agentId, untilExclusive, expectedCacheNonce) }
    override suspend fun deleteSession(rootAgentId: AgentId) = knownRejection { g.deleteSession(rootAgentId) }
}

/** Unchanged view/CLI consumers recognize these exact legacy exceptions. Never infer one from transport. */
private suspend inline fun <T> knownRejection(call: () -> T): T = try {
    call()
} catch (failure: BusinessCallException) {
    val rejection = (failure.failure as? BusinessCallFailure.Reported)?.error ?: throw failure
    if (rejection.effect != BusinessEffect.NotApplied) throw failure
    throw when (rejection.code) {
        BusinessErrorCode.AGENT_NOT_FOUND -> AgentNotFound()
        BusinessErrorCode.AGENT_NOT_ACTIVE -> AgentNotActive()
        BusinessErrorCode.CACHE_NONCE_MISMATCH -> CacheNonceMismatch()
        BusinessErrorCode.SESSION_NOT_FOUND -> SessionNotFound()
        BusinessErrorCode.SESSION_HAS_RUNNING_SUBAGENTS -> SessionHasRunningSubagents()
        else -> failure
    }
}
