package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters as P
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests as B
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.rpc.contract.http.encodeExpectedSubject
import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

public actual fun httpGlobalBusiness(client: BusinessHttpClient): GlobalBusiness = HttpGlobalBusiness(client, ExpectedSubject(null))

public actual fun httpGlobalBusiness(client: BusinessHttpClient, session: AuthSession): GlobalBusiness =
    HttpGlobalBusiness(client, expectedSubject(session))

internal fun expectedSubject(session: AuthSession): ExpectedSubject {
    require(session.authenticated)
    val encoded = encodeExpectedSubject(
        requireNotNull(session.backendInstanceId), requireNotNull(session.userId), requireNotNull(session.tenantId),
    )
    return ExpectedSubject(encoded)
}

internal class ExpectedSubject(val encoded: String?) : AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<ExpectedSubject>
}

private class HttpGlobalBusiness(
    private val http: BusinessHttpClient,
    private val subject: ExpectedSubject,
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
    override suspend fun accountEmail() = withContext(subject) { call(G.accountEmail) }
    override suspend fun sendAccountEmailCode(request: AccountEmailCodeRequest) =
        withContext(subject) { call(G.sendAccountEmailCode, request) }
    override suspend fun confirmAccountEmail(request: ConfirmEmailRequest) =
        withContext(subject) { call(G.confirmAccountEmail, request) }
    override suspend fun logoutAllBrowserSessions() = call(G.logoutAllBrowserSessions)
    override suspend fun updateProfile(request: UpdateProfileRequest) = call(G.updateProfile, request)
    override suspend fun getTenant() = call(G.getTenant)
    override suspend fun updateTenantName(request: UpdateTenantNameRequest) = call(G.updateTenantName, request)
    override suspend fun listTenantMembers() = call(G.listTenantMembers)
    override suspend fun updateMemberRole(request: UpdateMemberRoleRequest) = call(G.updateMemberRole, request)
    override suspend fun transferTenantOwnership(request: TransferTenantOwnershipRequest) = call(G.transferTenantOwnership, request)
    override suspend fun transferResourceScope(resource: ResourceRef, targetScope: ResourceScope): ResourceOwner =
        call(G.transferResourceScope, B.TransferResourceScope(resource, targetScope))
    override suspend fun removeMember(request: RemoveMemberRequest) = call(G.removeMember, request)
    override suspend fun listTenantInvitations(query: TenantInvitationQuery) = call(G.listTenantInvitations, query)
    override suspend fun createTenantInvitation(request: CreateTenantInvitationRequest) = call(G.createTenantInvitation, request)
    override suspend fun revokeTenantInvitation(request: RevokeTenantInvitationRequest) = call(G.revokeTenantInvitation, request)

    override suspend fun validateEnvironmentDirectory(environmentId: String, query: DirectoryQuery) =
        http.unary(G.validateEnvironmentDirectory, P.Environment(EnvironmentId(environmentId)), query)
    override suspend fun listEnvironmentEntries(environmentId: String, query: EnvironmentEntriesQuery) =
        http.unary(G.listEnvironmentEntries, P.Environment(EnvironmentId(environmentId)), query)
    override suspend fun openEnvironmentFileLocally(environmentId: String, query: EnvironmentFileQuery) =
        http.unary(G.openEnvironmentFileLocally, P.Environment(EnvironmentId(environmentId)), query)

    override suspend fun getSharedSettings() = withContext(subject) { call(G.getSharedSettings) }
    override fun getSharedSettingsFlow() = watch(G.getSharedSettingsFlow).flowOn(subject)
    override suspend fun compareAndSetUserSettings(request: CompareAndSetUserSettingsRequest) =
        withContext(subject) { call(G.compareAndSetUserSettings, request) }
    override suspend fun compareAndSetTenantSettings(request: CompareAndSetTenantSettingsRequest) =
        withContext(subject) { call(G.compareAndSetTenantSettings, request) }
    override suspend fun listUserNotificationHooks(kind: UserNotificationHookKind) =
        withContext(subject) { http.listUserNotificationHooks(kind) }
    override suspend fun saveUserNotificationHook(request: SaveUserNotificationHookRequest) =
        withContext(subject) { call(G.saveUserNotificationHook, request) }
    override suspend fun deleteUserNotificationHook(hookId: String) =
        withContext(subject) { call(G.deleteUserNotificationHook, B.DeleteHook(hookId)) }

    override fun getProvidersFlow(): Flow<List<ProviderSummary>> = watch(G.getProvidersFlow)
    override suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest): ProviderSummary =
        call(G.upsertApiKeyProvider, request)
    override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary =
        call(G.updateProvider, request)
    override suspend fun deleteProvider(providerId: String, scope: ResourceScope?): Boolean =
        call(G.deleteProvider, B.ProviderId(providerId, scope))
    override suspend fun testProviderConnection(providerId: String, scope: ResourceScope?): TestProviderConnectionResult =
        call(G.testProviderConnection, B.ProviderId(providerId, scope))
    override fun getProviderCatalogsFlow(): Flow<List<ProviderCatalogEntry>> = watch(G.getProviderCatalogsFlow)
    override suspend fun refreshProviderModelCatalog(providerId: String, scope: ResourceScope?): ModelCatalogRefreshResult =
        call(G.refreshProviderModelCatalog, B.ProviderId(providerId, scope))
    override suspend fun getProviderAccountUsage(providerId: String): SettingsAccountUsageState =
        http.unary(G.getProviderAccountUsage, P.Provider(providerId), Unit)
    override suspend fun refreshProviderAccountUsage(providerId: String, scope: ResourceScope?) =
        http.unary(G.refreshProviderAccountUsage, P.Provider(providerId), B.WriteScope(scope))
    override suspend fun getAcpClientAccountUsage(clientId: String): AcpAccountUsageState =
        http.unary(G.getAcpClientAccountUsage, P.AcpClient(clientId), Unit)
    override suspend fun refreshAcpClientAccountUsage(clientId: String, maxAgeSeconds: Long?, scope: ResourceScope?) =
        http.unary(G.refreshAcpClientAccountUsage, P.AcpClient(clientId), B.RefreshAcpClientUsage(maxAgeSeconds, scope))
    override suspend fun consumeProviderUsageReset(providerId: String, creditId: String, scope: ResourceScope?): CodexRateLimitResetOutcome =
        http.unary(G.consumeProviderUsageReset, P.Provider(providerId), B.ConsumeReset(creditId, scope))

    override suspend fun listAcpClientConfigs(): List<AcpClientConfig> = call(G.listAcpClientConfigs)
    override suspend fun upsertAcpClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
        scope: ResourceScope?,
    ): AcpClientConfig = call(G.upsertAcpClientConfig, B.UpsertAcpClientConfig(id, name, environmentId, command, args, defaults, scope))
    override suspend fun deleteAcpClientConfig(id: String, scope: ResourceScope?): Boolean =
        call(G.deleteAcpClientConfig, B.DeleteAcpClientConfig(id, scope))
    override suspend fun probeAcpClientConfigOptions(id: String, cwd: String?, scope: ResourceScope?): AcpClientConfig =
        call(G.probeAcpClientConfigOptions, B.ProbeAcpClientConfig(id, cwd, scope))

    override suspend fun getMcpOAuthRedirectUri() = call(G.getMcpOAuthRedirectUri)
    override suspend fun startOAuthAttempt(target: OAuthTarget, scope: ResourceScope?) = call(G.startOAuthAttempt, B.StartOAuth(target, scope))
    override fun observeOAuthAttempt(ref: AttemptRef) = http.oauthAttemptStates(ref)
    override suspend fun releasePendingOAuthAttempt(ref: AttemptRef) =
        http.unary(G.releasePendingOAuthAttempt, P.Attempt(ref), Unit)
    override suspend fun cancelOAuthAttempt(ref: AttemptRef) =
        http.unary(G.cancelOAuthAttempt, P.Attempt(ref), Unit)
    override suspend fun reportFrontendError(message: String?) = call(G.reportFrontendError, B.FrontendError(message))

    override fun getMcpServersFlow() = watch(G.getMcpServersFlow)
    override suspend fun listMcpServers() = call(G.listMcpServers)
    override suspend fun saveMcpServer(request: SaveMcpServerRequest) = call(G.saveMcpServer, request)
    override suspend fun deleteMcpServer(target: McpServerTarget, scope: ResourceScope?) =
        call(G.deleteMcpServer, B.McpServerCommand(target, scope))
    override suspend fun setMcpServerEnabled(target: McpServerTarget, enabled: Boolean, scope: ResourceScope?) =
        call(G.setMcpServerEnabled, B.SetMcpServerEnabled(target, enabled, scope))
    override suspend fun loginMcpServer(serverName: String, scope: ResourceScope?) = call(G.loginMcpServer, B.McpServer(serverName, scope))
    override suspend fun reconnectMcpServer(target: McpServerTarget, scope: ResourceScope?) =
        call(G.reconnectMcpServer, B.McpServerCommand(target, scope))
    override suspend fun logoutMcpServer(serverName: String, scope: ResourceScope?) = call(G.logoutMcpServer, B.McpServer(serverName, scope))

    override fun getEnvironmentsFlow() = watch(G.getEnvironmentsFlow)
    override suspend fun revokeEnvironment(environmentId: EnvironmentId, scope: ResourceScope?) =
        call(G.revokeEnvironment, B.RevokeEnvironment(environmentId, scope))
    override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String, scope: ResourceScope?) =
        call(G.renameEnvironment, B.RenameEnvironment(environmentId, displayName, scope))
    override suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest) =
        call(G.createEnvironmentConnectCommand, request)
    override suspend fun listEnvironmentShells(environmentId: EnvironmentId) =
        http.unary(G.listEnvironmentShells, P.Environment(environmentId), Unit)
    override suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest) =
        call(G.upsertEnvironmentShell, request)
    override suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest) =
        call(G.deleteEnvironmentShell, request)
    override suspend fun refreshEnvironmentShells(environmentId: EnvironmentId, scope: ResourceScope?) =
        http.unary(G.refreshEnvironmentShells, P.Environment(environmentId), B.WriteScope(scope))
    override fun unifiedSessionCatalogNonce() = watch(G.unifiedSessionCatalogNonce)
    override fun sessionCatalogInvalidations() = watch(G.sessionCatalogInvalidations)
    override suspend fun readCatalog(query: CatalogReadQuery) = call(G.readCatalog, query)
    override suspend fun readTabs(query: TabsQuery) = call(G.readTabs, query)
    override suspend fun listTaskSessions(query: UnifiedTasksQuery) = call(G.listTaskSessions, query)
    override suspend fun listSubagents(agentId: AgentId, query: io.github.stream29.kodex.rpc.models.SubagentsQuery) =
        http.unary(G.listSubagents, P.Agent(agentId), query)
    override suspend fun spawnSession(request: SessionSpawnRequest) = call(G.spawnSession, request)

    override suspend fun deleteSchedule(scheduleId: Long) = call(G.deleteSchedule, B.DeleteSchedule(scheduleId))
    override suspend fun listAllSchedules() = call(G.listAllSchedules)
    override suspend fun updateSchedule(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec?,
        description: String?,
        message: String?,
        enabled: Boolean?,
    ) = call(G.updateSchedule, B.UpdateSchedule(scheduleId, trigger, description, message, enabled))

    override suspend fun forkAgentHistory(agentId: AgentId, untilExclusive: Long, expectedRevertClock: Long) =
        http.unary(G.forkAgentHistory, P.Agent(agentId), B.HistoryBoundary(untilExclusive, expectedRevertClock))
    override suspend fun deleteSession(rootAgentId: AgentId) = http.unary(G.deleteSession, P.Root(rootAgentId), Unit)
    override suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt =
        http.unary(G.archiveSession, P.Root(rootAgentId), Unit)
    override suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt =
        http.unary(G.unarchiveSession, P.Root(rootAgentId), Unit)

    override fun listEnvironmentTerminalsFlow(environmentName: String?, agentId: AgentId?) =
        http.snapshots(G.listEnvironmentTerminalsFlow, Unit, B.EnvironmentTerminalList(environmentName, agentId))
    override fun followEnvironmentTerminalOutput(
        ref: ScriptRunRef,
        offset: ULong,
    ): Flow<EnvironmentTerminalOutputFrame> = http.snapshots(
        G.followEnvironmentTerminalOutput,
        P.TerminalFollow(ref, offset),
        Unit,
    )
    override suspend fun killEnvironmentTerminal(ref: ScriptRunRef) =
        http.unary(G.killEnvironmentTerminal, P.Terminal(ref), Unit)
}
