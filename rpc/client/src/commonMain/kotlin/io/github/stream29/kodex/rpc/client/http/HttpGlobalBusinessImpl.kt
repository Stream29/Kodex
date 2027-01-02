package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentSqlQueryResult
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.WorkspaceSubscribeRequest
import io.github.stream29.kodex.app.sessioncatalog.contract.isValidWorkspaceCursor
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters as P
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests as B
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.rpc.contract.http.encodeExpectedSubject
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

public actual fun httpGlobalBusiness(client: BusinessHttpClient): GlobalBusiness = HttpGlobalBusiness(client, ExpectedSubject(null))

public actual fun httpGlobalBusiness(client: BusinessHttpClient, session: AuthSession): GlobalBusiness =
    HttpGlobalBusiness(client, expectedSubject(session))

public actual fun httpGlobalBusiness(client: BusinessHttpClient, subject: CurrentSubjectReceipt): GlobalBusiness =
    HttpGlobalBusiness(client, expectedSubject(subject))

internal fun expectedSubject(session: AuthSession): ExpectedSubject {
    require(session.authenticated)
    val encoded = encodeExpectedSubject(
        requireNotNull(session.backendInstanceId), requireNotNull(session.userId), requireNotNull(session.tenantId),
    )
    return ExpectedSubject(encoded)
}

internal fun expectedSubject(subject: CurrentSubjectReceipt): ExpectedSubject {
    val encoded = subject.expectedSubject
    require(encoded.isNotBlank()) { "Expected subject must not be blank." }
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
        call(G.transferResourceScope, B.TransferResourceScope(resource = resource, targetScope = targetScope)).owner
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
        withContext(subject) { call(G.saveUserNotificationHook, request).hook }
    override suspend fun deleteUserNotificationHook(hookId: String) =
        withContext(subject) { call(G.deleteUserNotificationHook, B.DeleteHook(hookId = hookId)) }

    override fun getProvidersFlow(): Flow<List<ProviderSummary>> = watch(G.getProvidersFlow)
    override suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest): ProviderSummary =
        call(G.upsertApiKeyProvider, UpsertApiKeyProviderWireRequest.fromDomain(request))
    override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary =
        call(G.updateProvider, UpdateProviderWireRequest.fromDomain(request))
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
    ): AcpClientConfig = call(
        G.upsertAcpClientConfig,
        B.UpsertAcpClientConfig(
            id = id,
            name = name,
            environmentId = environmentId,
            command = command,
            args = args,
            defaults = defaults,
            scope = scope,
        ),
    )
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
        call(G.deleteMcpServer, DeleteMcpServerRequest(McpServerMutationTarget.Selected(target), scope))
    override suspend fun setMcpServerEnabled(target: McpServerTarget, enabled: Boolean, scope: ResourceScope?) {
        call(
            G.setMcpServerEnabled,
            SetMcpServerEnabledRequest(McpServerMutationTarget.Selected(target), enabled, scope, returnState = false),
        )
    }
    override suspend fun loginMcpServer(serverName: String, scope: ResourceScope?) = call(G.loginMcpServer, B.McpServer(serverName, scope))
    override suspend fun reconnectMcpServer(target: McpServerTarget, scope: ResourceScope?) {
        call(
            G.reconnectMcpServer,
            ReconnectMcpServerRequest(McpServerMutationTarget.Selected(target), scope, returnState = false),
        )
    }
    override suspend fun logoutMcpServer(serverName: String, scope: ResourceScope?) = call(G.logoutMcpServer, B.McpServer(serverName, scope))

    override fun getEnvironmentsFlow() = watch(G.getEnvironmentsFlow)
    override suspend fun revokeEnvironment(environmentId: EnvironmentId, scope: ResourceScope?) =
        call(G.revokeEnvironment, B.RevokeEnvironment(environmentId = environmentId, scope = scope)).removed
    override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String, scope: ResourceScope?) =
        call(G.renameEnvironment, B.RenameEnvironment(environmentId = environmentId, displayName = displayName, scope = scope))
    override suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest) =
        call(G.createEnvironmentConnectCommand, request)
    override suspend fun listEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog =
        call(G.listEnvironmentShells, ListEnvironmentShellsRequest(environmentId = environmentId))
    override suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog =
        call(G.upsertEnvironmentShell, UpsertEnvironmentShellWireRequest.fromDomain(request))
    override suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog =
        call(G.deleteEnvironmentShell, DeleteEnvironmentShellWireRequest.fromDomain(request))
    override suspend fun refreshEnvironmentShells(environmentId: EnvironmentId, scope: ResourceScope?): EnvironmentShellCatalog =
        call(G.refreshEnvironmentShells, RefreshEnvironmentShellsRequest(environmentId = environmentId, scope = scope))
    override fun workspaceStateChanges(request: WorkspaceSubscribeRequest): Flow<WorkspaceFrame> {
        request.cursor?.let { cursor ->
            require(isValidWorkspaceCursor(cursor)) {
                "G168 WorkspaceSubscribeRequest.cursor is invalid."
            }
        }
        val singleAttempt = Mutex()
        return flow {
            check(singleAttempt.tryLock()) {
                "G168 workspaceStateChanges Flow allows strictly one subscription round; " +
                    "construct a new WorkspaceSubscribeRequest from the reducer's confirmed cursor to reconnect."
            }
            emitAll(http.snapshots(G.workspaceStateChanges, Unit, request))
        }
    }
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
        http.unary(G.forkAgentHistory, P.Agent(agentId), AgentForkSelection.Explicit(untilExclusive, expectedRevertClock))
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

    // --- CLI R5 Shared Business Ports ---

    override suspend fun currentSubject(): CurrentSubjectReceipt = call(G.currentSubject)

    override suspend fun orchestratedSpawn(request: OrchestratedSpawnRequest): OrchestratedSpawnResult =
        call(G.orchestratedSpawn, request)

    override suspend fun listSessionSummaries(query: SessionSummaryListQuery): List<SessionSummaryItem> =
        call(G.listSessionSummaries, query)

    override suspend fun listAgents(query: AgentListQuery): AgentListPage =
        call(G.listAgents, query)

    override suspend fun listEnvironmentsLive(): List<EnvironmentDescriptor> =
        call(G.listEnvironmentsLive)

    override suspend fun listAgentSchedules(query: AgentScheduleListQuery): List<ScheduleRecord> =
        call(G.listAgentSchedules, query)

    override suspend fun createSchedule(request: CreateScheduleRequest): ScheduleRecord =
        call(G.createSchedule, request)

    override suspend fun updateScheduleRequest(request: B.UpdateSchedule): ScheduleRecord =
        call(G.updateSchedule, request)

    override suspend fun spawnEnvironmentTerminal(request: SpawnScriptRunRequest): EnvironmentTerminalOutputResult =
        call(G.spawnEnvironmentTerminal, request)

    override suspend fun getEnvironmentTerminalDetails(ref: ScriptRunRef): EnvironmentTerminalDetails =
        http.unary(G.getEnvironmentTerminalDetails, P.Terminal(ref), Unit)

    override suspend fun readEnvironmentTerminalOutput(ref: ScriptRunRef, query: ScriptRunReadQuery): StdoutSlice =
        http.unary(G.readEnvironmentTerminalOutput, P.Terminal(ref), query)

    override suspend fun writeEnvironmentTerminal(
        ref: ScriptRunRef,
        request: WriteScriptRunRequest,
    ): EnvironmentTerminalOutputResult = http.unary(G.writeEnvironmentTerminal, P.Terminal(ref), request)

    override suspend fun listMcpTools(request: ListMcpToolsRequest): List<McpCatalogTool> =
        call(G.listMcpTools, request)

    override suspend fun callMcpTool(request: CallMcpToolRequest): CallToolResult =
        call(G.callMcpTool, request)

    override suspend fun runWebSearch(request: RunWebSearchRequest): SearchResponse =
        call(G.runWebSearch, request)

    override suspend fun forkAgent(agentId: AgentId): AgentId =
        http.unary(G.forkAgentHistory, P.Agent(agentId), AgentForkSelection.Whole)

    override suspend fun revokeEnvironmentByName(
        environmentName: String,
        scope: ResourceScope?,
    ): EnvironmentRevokeReceipt = call(
        G.revokeEnvironment,
        B.RevokeEnvironment(environmentId = null, scope = scope, environmentName = environmentName),
    )

    override suspend fun renameEnvironmentByName(
        environmentName: String,
        displayName: String,
        scope: ResourceScope?,
    ): EnvironmentDescriptor = call(
        G.renameEnvironment,
        B.RenameEnvironment(
            environmentId = null,
            displayName = displayName,
            scope = scope,
            environmentName = environmentName,
        ),
    )

    override suspend fun transferEnvironmentScopeByName(
        environmentName: String,
        targetScope: ResourceScope,
    ): ResourceScopeTransferReceipt = call(
        G.transferResourceScope,
        B.TransferResourceScope(resource = null, targetScope = targetScope, environmentName = environmentName),
    )

    override suspend fun saveUserNotificationHookWithReceipt(
        request: SaveUserNotificationHookRequest,
    ): SaveUserNotificationHookReceipt = withContext(subject) { call(G.saveUserNotificationHook, request) }

    override suspend fun deleteUserNotificationHookByName(
        kind: UserNotificationHookKind,
        name: String,
    ): Boolean = withContext(subject) {
        call(G.deleteUserNotificationHook, B.DeleteHook(kind = kind, name = name))
    }

    override suspend fun upsertAcpClientConfigRequest(request: B.UpsertAcpClientConfig): AcpClientConfig =
        call(G.upsertAcpClientConfig, request)

    override suspend fun deleteMcpServerByName(serverName: String, scope: ResourceScope?) {
        call(G.deleteMcpServer, DeleteMcpServerRequest(McpServerMutationTarget.ByName(serverName), scope))
    }

    override suspend fun setMcpServerEnabledByName(
        serverName: String,
        enabled: Boolean,
        scope: ResourceScope?,
    ): McpManagedServerState {
        val state = call(
            G.setMcpServerEnabled,
            SetMcpServerEnabledRequest(McpServerMutationTarget.ByName(serverName), enabled, scope, returnState = true),
        ).state ?: throw BusinessCallException(
            BusinessCallFailure.Unconfirmed,
            G.setMcpServerEnabled.id,
            "MCP server enable response omitted confirmed state",
        )
        if (state.enabled != enabled) {
            throw BusinessCallException(
                BusinessCallFailure.Unconfirmed,
                G.setMcpServerEnabled.id,
                "MCP server enable response state did not match requested enabled=$enabled",
            )
        }
        return state
    }

    override suspend fun reconnectMcpServerByName(
        serverName: String,
        scope: ResourceScope?,
    ): McpManagedServerState = call(
        G.reconnectMcpServer,
        ReconnectMcpServerRequest(McpServerMutationTarget.ByName(serverName), scope, returnState = true),
    ).state ?: throw BusinessCallException(
        BusinessCallFailure.Unconfirmed,
        G.reconnectMcpServer.id,
        "MCP server reconnect response omitted confirmed state",
    )

    override suspend fun readAgentSqlSchema(): AgentSqlSchemaWireOutcome = call(G.readAgentSqlSchema)

    override suspend fun queryAgentSql(request: AgentSqlQueryRequest): AgentSqlQueryResult =
        http.unary(G.queryAgentSql, Unit, request, mayRetry = { request.queryFile == null })

    override fun awaitEvents(request: AwaitEventsRequest): Flow<AwaitEventWaitResult> = flow {
        var received = false
        http.snapshots(G.awaitEvents, Unit, request)
            .take(1)
            .collect { outcome ->
                received = true
                emit(outcome)
            }
        if (!received) {
            throw BusinessCallException(
                BusinessCallFailure.Transient,
                G.awaitEvents.id,
                "Event await stream ended before delivering an outcome",
            )
        }
    }

    override suspend fun generateImage(request: GenerateImageRequest): GenerateImageResult =
        call(G.generateImage, request)

    override suspend fun upsertApiKeyProviderRequest(request: UpsertApiKeyProviderWireRequest): ProviderSummary =
        call(G.upsertApiKeyProvider, request)

    override suspend fun updateProviderRequest(request: UpdateProviderWireRequest): ProviderSummary =
        call(G.updateProvider, request)

    override suspend fun listEnvironmentShellsRequest(request: ListEnvironmentShellsRequest): EnvironmentShellCatalog =
        call(G.listEnvironmentShells, request)

    override suspend fun upsertEnvironmentShellRequest(request: UpsertEnvironmentShellWireRequest): EnvironmentShellCatalog =
        call(G.upsertEnvironmentShell, request)

    override suspend fun deleteEnvironmentShellRequest(request: DeleteEnvironmentShellWireRequest): EnvironmentShellCatalog =
        call(G.deleteEnvironmentShell, request)

    override suspend fun refreshEnvironmentShellsRequest(request: RefreshEnvironmentShellsRequest): EnvironmentShellCatalog =
        call(G.refreshEnvironmentShells, request)
}
