package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpClientScopeTransferResult
import io.github.stream29.kodex.agentschedule.ScheduleService
import io.github.stream29.kodex.agentsession.AgentControlOperations
import io.github.stream29.kodex.agentsession.AgentOperationRejected
import io.github.stream29.kodex.agentsession.SessionOperations
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserUnavailable
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.AgentTurnError
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.app.backend.persistence.PostgresMcpServerStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSessionCatalog
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSettingsStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUserNotificationHookStore
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogInvalidation
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.auth.BusinessCredentialKey
import io.github.stream29.kodex.auth.EmailVerificationService
import io.github.stream29.kodex.auth.TenantInvitationService
import io.github.stream29.kodex.auth.TenantMembershipService
import io.github.stream29.kodex.auth.withAuthenticatedAgentCaller
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.toBusinessRejected
import io.github.stream29.kodex.provider.catalog.ProviderRejection
import io.github.stream29.kodex.agentschedule.contract.ScheduleRejection
import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessUtf8
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.backend.http.globalRejection
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.requireWriteOwner
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.environment.host.EnvironmentScopeTransferResult
import io.github.stream29.kodex.environment.host.InvalidEnvironmentConnectRequest
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.mcp.backend.McpLogin
import io.github.stream29.kodex.mcp.backend.McpBackendManager
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.ProviderOAuth
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.rpc.contract.http.encodeExpectedSubject
import io.github.stream29.kodex.rpc.models.AccessDeviceRole
import io.github.stream29.kodex.rpc.models.AccessDeviceToken
import io.github.stream29.kodex.rpc.models.AccessPasskey
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.AgentForkSelection
import io.github.stream29.kodex.rpc.models.CurrentSubjectReceipt
import io.github.stream29.kodex.rpc.models.EnvironmentConnectBaseUrlSource
import io.github.stream29.kodex.rpc.models.IssuedAccessDeviceToken
import io.github.stream29.kodex.rpc.models.TenantInvitationInfo
import io.github.stream29.kodex.rpc.models.normalizeDisplayName
import io.github.stream29.kodex.shell.ShellCatalogService
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionHasRunningSubagents
import io.github.stream29.kodex.utils.rpcexception.SessionHasSchedules
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * Registers Global business HTTP/SSE routes onto [CloudBusinessRoutes].
 */
internal fun CloudBusinessRoutes.registerGlobalDomains(
    admission: CloudAdmission,
    catalogAdmission: CloudAdmission,
    sessions: SessionOperations,
    schedules: ScheduleService,
    providers: ProviderManager,
    unified: PostgresUnifiedSettingsStore,
    hooks: PostgresUserNotificationHookStore,
    acp: AcpClientConfigService,
    usage: AcpAccountUsageStore,
    shells: ShellCatalogService,
    mcp: McpBackendManager,
    login: McpLogin,
    oauthStore: ProviderOAuth,
    mcpStore: PostgresMcpServerStore,
    connectStore: EnvironmentInventory,
    environmentBridge: CloudEnvironmentRuntimeBridge,
    turnErrors: (UserContext) -> Flow<AgentTurnError>,
    reportFrontendError: suspend (UserContext, String?) -> Unit,
    catalogNonce: (UserContext) -> Flow<Long>,
    catalogInvalidations: (UserContext) -> Flow<CatalogInvalidation>,
    catalog: PostgresUnifiedSessionCatalog,
    database: PostgresDatabase? = environmentBridge.currentDatabase(),
    agent: AgentControlOperations? = null,
    backendInstanceId: String? = null,
    refreshMcpAuthorizing: suspend () -> Unit = {},
) {
    registerCliSettingsDomains(admission, unified, hooks, connectStore, environmentBridge)
    registerMcpDomains(admission, mcpStore, mcp, login, oauthStore, refreshMcpAuthorizing)
    registerResourceDomains(admission, providers, acp, usage, connectStore, environmentBridge)
    registerEnvironmentDomains(admission, connectStore, environmentBridge, shells)

    unary(G.transferResourceScope) { _, body ->
        handleTransferResourceScope(admission, body, providers, connectStore, mcpStore, acp)
    }

    stream(G.turnErrors) { _, _ -> turnErrors(identity.user) }
    stream(G.unifiedSessionCatalogNonce) { _, _ ->
        requireProjectionOperator()
        admission.read { catalogNonce(identity.user) }
    }
    stream(G.sessionCatalogInvalidations) { _, _ ->
        requireProjectionOperator()
        admission.read { catalogInvalidations(identity.user) }
    }
    suspend fun <T> CloudBusinessCall.catalogRead(block: suspend () -> T): T {
        requireProjectionOperator()
        return globalOutcome { catalogAdmission.run(cancelWithCaller = true, block) }
    }
    unary(G.readCatalog) { _, query ->
        catalogRead {
            if (!query.isValid()) throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Invalid session catalog query.")
            catalog.readCatalog(query)
        }
    }
    unary(G.readTabs) { _, query ->
        catalogRead {
            if (!query.isValid()) throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Expected at most 32 unique agent IDs.")
            catalog.readTabs(query)
        }
    }
    unary(G.listTaskSessions) { _, b ->
        catalogRead {
            requireIdleLimit(b.idleLimit)
            catalog.tasks(b)
        }
    }
    unary(G.listSubagents) { p, query ->
        catalogRead {
            requireCompletedLimit(query.completedLimit)
            catalog.subagents(p.agentId, query) ?: throw AgentNotFound()
        }
    }

    unary(G.reportFrontendError) { _, b -> admission.run { reportFrontendError(identity.user, b.message) } }
    unary(G.spawnSession) { _, b -> globalOutcome { sessions.spawnSession(b) } }

    unary(G.deleteSchedule) { _, b -> admission.run { schedules.delete(b.scheduleId) } }
    unary(G.listAllSchedules) { _, _ -> admission.read { schedules.listAll() } }
    unary(G.updateSchedule) { _, b ->
        handleUpdateSchedule(admission, schedules, environmentBridge, b)
    }

    unary(G.forkAgentHistory) { p, b ->
        withVerifiedAgentCaller {
            globalOutcome {
                when (b) {
                    is AgentForkSelection.Explicit -> sessions.forkAgentHistory(p.agentId, b.untilExclusive, b.expectedRevertClock)
                    AgentForkSelection.Whole -> sessions.forkAgent(p.agentId)
                }
            }
        }
    }
    unary(G.deleteSession) { p, _ -> globalOutcome { sessions.deleteSession(p.rootAgentId) } }
    unary(G.archiveSession) { p, _ -> globalOutcome { sessions.archiveSession(p.rootAgentId) } }
    unary(G.unarchiveSession) { p, _ -> globalOutcome { sessions.unarchiveSession(p.rootAgentId) } }

    // --- CLI R5 Shared Global Session, Subject, Live Environment & Schedule Routes (G150–G156) ---
    unary(G.currentSubject) { _, _ ->
        val instanceId = resolveBackendInstanceId(backendInstanceId, environmentBridge)
        CurrentSubjectReceipt(encodeExpectedSubject(instanceId, identity.user.userId, identity.user.tenantId))
    }
    unary(G.orchestratedSpawn) { _, body ->
        executeOrchestratedSpawn(
            admission = admission,
            sessions = sessions,
            agent = agent,
            providers = providers,
            unified = unified,
            database = database,
            environmentBridge = environmentBridge,
            request = body,
        )
    }
    unary(G.listSessionSummaries) { _, query ->
        withVerifiedAgentCaller { handleListSessionSummaries(sessions, query.includeArchived) }
    }
    unary(G.listAgents) { _, query ->
        withVerifiedAgentCaller { handleListAgents(admission, sessions, connectStore, query) }
    }
    unary(G.listEnvironmentsLive) { _, _ ->
        admission.read { connectStore.list(identity.user) }
    }
    unary(G.listAgentSchedules) { _, query ->
        handleListAgentSchedules(admission, schedules, database, environmentBridge, query)
    }
    unary(G.createSchedule) { _, body ->
        handleCreateSchedule(admission, schedules, database, environmentBridge, body)
    }
}

internal fun CloudBusinessRoutes.registerAccountAccessDomains(
    auth: AuthService,
    tokenStore: PostgresAuthTokenStore,
    inventory: EnvironmentInventory,
    config: CloudBackendServerConfig,
    proxies: TrustedProxyAllowlist,
    membership: TenantMembershipService,
    invitations: TenantInvitationService,
    emailVerification: EmailVerificationService,
    admission: CloudAdmission,
    backendBaseUrl: () -> String = { "" },
    onTokenRevoked: (String) -> Unit,
) {
    val io = tokenStore.ioDispatcher
    fun <B, R> account(
        spec: BusinessHttpRoute<Unit, B, R>,
        managerOnly: Boolean = false,
        ownerOnly: Boolean = false,
        handle: suspend CloudBusinessCall.(B) -> R,
    ) {
        unary(spec, operatorOnly = true) { _, body ->
            requireProjectionOperator()
            if (ownerOnly && identity.user.role != TenantRole.Owner) rejectBusiness(BusinessErrorCode.FORBIDDEN)
            if (managerOnly && !identity.user.role.canManageTenant) rejectBusiness(BusinessErrorCode.FORBIDDEN)
            handle(body)
        }
    }
    account(G.updateProfile) {
        val displayName = normalizeDisplayName(it.displayName) ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        membership.updateProfile(identity.user, displayName)
    }
    account(G.getTenant) { membership.tenant(identity.user) }
    account(G.updateTenantName, managerOnly = true) {
        if (it.name.isBlank() || '\u0000' in it.name) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        membership.rename(identity.user, it.name)
    }
    account(G.listTenantMembers) { membership.members(identity.user) }
    account(G.updateMemberRole, managerOnly = true) { membership.changeRole(identity.user, it.userId, it.role) }
    account(G.transferTenantOwnership, ownerOnly = true) { membership.transferOwnership(identity.user, it.targetUserId) }
    account(G.removeMember, managerOnly = true) { membership.remove(identity.user, it.userId) }
    account(G.listTenantInvitations, managerOnly = true) { query ->
        invitationPagePrefix(invitations.list(identity.user, query))
    }
    account(G.createTenantInvitation, managerOnly = true) {
        if (it.role == TenantRole.Owner) rejectBusiness(BusinessErrorCode.FORBIDDEN)
        if (it.expiresInHours <= 0) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        invitations.create(identity.user, it)
    }
    account(G.revokeTenantInvitation, managerOnly = true) { invitations.revoke(identity.user, it.inviteId) }
    unary(G.createEnvironmentConnectCommand) { _, body ->
        val baseUrl = when (body.baseUrlSource) {
            EnvironmentConnectBaseUrlSource.RequestOrigin ->
                resolveEffectiveOrigin(requestCall, config, proxies).effectivePublicBaseUrl
            EnvironmentConnectBaseUrlSource.BackendResolved ->
                backendBaseUrl().takeIf(String::isNotBlank) ?: rejectBusiness(BusinessErrorCode.UNAVAILABLE)
        }
        globalOutcome { inventory.createConnectCommand(identity.user, identity.user.requireWriteOwner(body.scope), baseUrl, body) }
    }
    account(G.listDeviceTokens) { withContext(io) { auth.listTokens(identity.user).map { it.accessInfo() } } }
    account(G.createDeviceToken) { request -> globalOutcome {
        val wireRole = if (request.role == AccessDeviceRole.Frontend) "frontend" else "agent"
        val target = DeviceTokenTarget.parse(wireRole, request.label, request.environmentId)
            ?: throw IllegalArgumentException(
                "Use a device label and role frontend, or role agent with an environment ID.", InvalidAccessDeviceTarget(),
            )
        val expiresAt = request.expiresInDays?.let {
            if (it !in 1..3650) throw IllegalArgumentException("Device token lifetime must be 1–3650 days.", InvalidAccessDeviceTarget())
            Clock.System.now() + it.days
        }
        withContext(io) {
            val issued = auth.createToken(identity.user, target, expiresAt, request.scope)
            IssuedAccessDeviceToken(issued.record.accessInfo(), issued.plaintextToken)
        }
    } }
    account(G.revokeDeviceToken) { request ->
        val id = request.id.trim()
        val revoked = withContext(io) { auth.revokeToken(identity.user, id) }
        if (revoked) onTokenRevoked(id)
        revoked
    }
    account(G.listPasskeys) { withContext(io) {
        auth.listPasskeys(identity.user).map { AccessPasskey(it.id, it.label, it.createdAt, it.lastUsedAt) }
    } }
    account(G.deletePasskey) { request -> withContext(io) { auth.deletePasskey(identity.user, request.id) } }
    account(G.changeAccessPassword) { request ->
        val browser = if (identity.caller == BusinessCaller.OperatorCookie) {
            identity.credential?.key as? BusinessCredentialKey.Browser
                ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        } else {
            null
        }
        val rateLimitIp = clientIpRateLimitKey(requestCall, proxies)
        val current = request.currentPassword.toCharArray()
        val replacement = request.newPassword.toCharArray()
        try {
            withContext(io) {
                auth.changePassword(identity.user, rateLimitIp, current, replacement, browser = browser)
            }.also { result ->
                if (browser != null && result == AccessPasswordChangeResult.Changed) {
                    recordSelfRevokedPasswordChange(browser)
                }
            }
        } finally {
            current.fill('\u0000')
            replacement.fill('\u0000')
        }
    }
    account(G.accountEmail) {
        val caller = identity.user
        admission.read { withContext(io) { emailVerification.accountEmail(caller) } }
    }
    account(G.sendAccountEmailCode) { request ->
        val caller = identity.user
        val rateLimitIp = clientIpRateLimitKey(requestCall, proxies)
        admission.run { withContext(io) { emailVerification.sendAccountEmailCode(caller, rateLimitIp, request) } }
    }
    account(G.confirmAccountEmail) { request ->
        val caller = identity.user
        val rateLimitIp = clientIpRateLimitKey(requestCall, proxies)
        admission.run { withContext(io) { emailVerification.confirmAccountEmail(caller, rateLimitIp, request) } }
    }

    account(G.logoutAllBrowserSessions) { withContext(io) { auth.logoutAllBrowserSessions(identity.user) } }
}

private fun invitationPagePrefix(rows: List<TenantInvitationInfo>): List<TenantInvitationInfo> {
    val limit = G.listTenantInvitations.budget.responseBytes.toLong()
    var bytes = 2L // Array brackets.
    for ((index, row) in rows.withIndex()) {
        if (index > 0) bytes++ // Comma.
        bytes += BusinessUtf8.byteCount(BusinessJson.encode(TenantInvitationInfo.serializer(), row)).toLong()
        // Never signal end for an oversized first row. serveUnary rechecks credentials before enforcing the limit.
        if (bytes > limit) return rows.take(index.coerceAtLeast(1))
    }
    return rows
}

internal class InvalidAccessDeviceTarget : Exception()

private fun DeviceTokenRecord.accessInfo(): AccessDeviceToken = AccessDeviceToken(
    id = tokenId,
    label = label,
    role = when (role) {
        TokenRole.FrontendClient -> AccessDeviceRole.Frontend
        TokenRole.EnvironmentAgent -> AccessDeviceRole.Agent
        TokenRole.AgentCli -> error("CLI credentials are not durable device tokens.")
    },
    environmentId = boundEnvironmentId?.value,
    createdAt = createdAt,
    expiresAt = expiresAt,
    revokedAt = revokedAt,
)

internal suspend fun <T> CloudBusinessCall.withVerifiedAgentCaller(block: suspend () -> T): T {
    val host = identity.host ?: return block()
    return withAuthenticatedAgentCaller(host.agentId, host.invocationId, block)
}

internal fun CloudBusinessCall.requireProjectionOperator() {
    if (identity.caller != BusinessCaller.OperatorBearer && identity.caller != BusinessCaller.OperatorCookie) {
        rejectBusiness(BusinessErrorCode.FORBIDDEN)
    }
}

internal suspend inline fun <T> globalOutcome(call: () -> T): T = try {
    call()
} catch (failure: AgentNotFound) {
    rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND, cause = failure)
} catch (failure: AgentNotActive) {
    rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND, cause = failure)
} catch (failure: SessionNotFound) {
    rejectBusiness(BusinessErrorCode.SESSION_NOT_FOUND, cause = failure)
} catch (failure: RevertClockMismatchException) {
    rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH, cause = failure)
} catch (failure: AskUserUnavailable) {
    rejectBusiness(BusinessErrorCode.ASK_UNAVAILABLE, cause = failure)
} catch (failure: AskUserAlreadyAnswered) {
    rejectBusiness(BusinessErrorCode.ASK_ALREADY_ANSWERED, cause = failure)
} catch (failure: DynamicEventException) {
    if (failure.code == DynamicEventErrorCode.GenerationExhausted) {
        rejectBusiness(BusinessErrorCode.GENERATION_EXHAUSTED, cause = failure)
    }
    throw failure
} catch (failure: SessionHasRunningSubagents) {
    rejectBusiness(BusinessErrorCode.SESSION_HAS_RUNNING_SUBAGENTS, cause = failure)
} catch (failure: SessionHasSchedules) {
    rejectBusiness(BusinessErrorCode.SESSION_HAS_SCHEDULES, cause = failure)
} catch (failure: AgentOperationRejected) {
    throw failure.toBusinessRejected()
} catch (failure: IllegalArgumentException) {
    throw classifyGlobalIllegalArgument(failure)
}

/**
 * Translates marked [IllegalArgumentException] rejections (such as [GlobalOperationRejected]) while
 * allowing dedicated session/agent domain exceptions to reach structured CLI envelope handlers.
 */
internal suspend inline fun <T> globalMarkerOutcome(call: () -> T): T = try {
    call()
} catch (failure: IllegalArgumentException) {
    throw classifyGlobalIllegalArgument(failure)
}

internal fun classifyGlobalIllegalArgument(failure: IllegalArgumentException): Throwable {
    val original = generateSequence(failure) { it.cause as? IllegalArgumentException }.last()
    val marker = when (val cause = original.cause) {
        is ProviderRejection -> cause.takeIf { it.globalMarker }?.toBusinessRejected()
        is ScheduleRejection -> cause.toBusinessRejected()
        else -> null
    }
    if (marker != null) return BusinessRejected(marker.code, marker.effect, message = failure.message, cause = failure)
    return when (val classified = original.cause) {
        is InvalidAccessDeviceTarget -> BusinessRejected(
            BusinessErrorCode.INVALID_ACCESS_TARGET,
            BusinessEffect.NotApplied,
            message = failure.message,
            cause = failure,
        )
        is InvalidEnvironmentConnectRequest -> BusinessRejected(
            BusinessErrorCode.INVALID_REQUEST,
            BusinessEffect.NotApplied,
            message = failure.message,
            cause = failure,
        )
        is GlobalOperationRejected -> BusinessRejected(
            classified.code,
            classified.effect,
            message = failure.message,
            cause = failure,
        )
        is McpOperationRejected -> BusinessRejected(
            when (classified.reason) {
                McpOperationRejected.Reason.MissingServer -> BusinessErrorCode.MCP_SERVER_NOT_FOUND
                McpOperationRejected.Reason.DisabledServer -> BusinessErrorCode.MCP_SERVER_DISABLED
                McpOperationRejected.Reason.ClientUnavailable -> BusinessErrorCode.UNAVAILABLE
                McpOperationRejected.Reason.OAuthBusy -> BusinessErrorCode.OAUTH_BUSY
            },
            BusinessEffect.NotApplied,
            message = failure.message,
            cause = failure,
        )
        else -> failure
    }
}

internal suspend fun executeResourceScopeTransfer(
    caller: UserContext,
    resource: ResourceRef,
    targetScope: ResourceScope,
    providers: ProviderManager,
    inventory: EnvironmentInventory,
    mcpStore: PostgresMcpServerStore,
    acp: AcpClientConfigService,
): ResourceOwner {
    if (!caller.role.canManageTenant) rejectBusiness(BusinessErrorCode.FORBIDDEN)
    return when (resource) {
        is ResourceRef.Provider -> {
            val id = resource.providerId.trim().takeIf(String::isNotEmpty)
                ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Provider ID must not be blank.")
            providers.transferScope(caller, id, targetScope)
        }
        is ResourceRef.Environment -> when (val result = inventory.transferScope(caller, resource.environmentId, targetScope)) {
            is EnvironmentScopeTransferResult.Transferred -> result.owner
            EnvironmentScopeTransferResult.NotFound -> rejectBusiness(BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY)
            EnvironmentScopeTransferResult.Forbidden -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
            EnvironmentScopeTransferResult.NameConflict -> rejectBusiness(BusinessErrorCode.RESOURCE_NAME_CONFLICT)
        }
        is ResourceRef.McpServer -> {
            val name = resource.serverName.takeIf(String::isNotBlank)
                ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "MCP server name must not be blank.")
            mcpStore.transferScope(caller, name, targetScope)
        }
        is ResourceRef.McpServerById -> {
            val id = resource.serverId.takeIf(String::isNotBlank)
                ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "MCP server ID must not be blank.")
            mcpStore.transferScopeById(caller, id, targetScope)
        }
        is ResourceRef.AcpClient -> {
            val id = resource.clientId.takeIf(String::isNotBlank)
                ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "ACP client ID must not be blank.")
            when (val result = acp.transferClientConfigScope(caller, id, targetScope)) {
                is AcpClientScopeTransferResult.Transferred -> result.owner
                AcpClientScopeTransferResult.NotFound -> rejectBusiness(BusinessErrorCode.ACP_CLIENT_NOT_FOUND)
                AcpClientScopeTransferResult.Forbidden -> rejectBusiness(BusinessErrorCode.FORBIDDEN)
                AcpClientScopeTransferResult.NameConflict -> rejectBusiness(BusinessErrorCode.RESOURCE_NAME_CONFLICT)
            }
        }
    }
}

private fun requireIdleLimit(limit: Int?) {
    if (limit != null && limit < 0) throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Idle limit must not be negative.")
}

private fun requireCompletedLimit(limit: Int) {
    if (limit < 0) throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Completed limit must not be negative.")
}
