package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.agentschedule.ScheduleService
import io.github.stream29.kodex.agentsession.AgentOperationRejected
import io.github.stream29.kodex.agentsession.SessionOperations
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentturn.contract.AgentTurnError
import io.github.stream29.kodex.app.backend.persistence.InvalidFrontendSettings
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSessionCatalog
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSettingsStore
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.DeviceTokenRecord
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.backend.http.globalRejection
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.EnvironmentInventory
import io.github.stream29.kodex.environment.host.InvalidEnvironmentConnectRequest
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.mcp.impl.McpLogin
import io.github.stream29.kodex.mcp.impl.McpManagerImpl
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.ProviderOAuth
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.models.AccessDeviceRole
import io.github.stream29.kodex.rpc.models.AccessDeviceToken
import io.github.stream29.kodex.rpc.models.AccessPasskey
import io.github.stream29.kodex.rpc.models.IssuedAccessDeviceToken
import io.github.stream29.kodex.shell.ShellCatalogService
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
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
    sessions: SessionOperations,
    schedules: ScheduleService,
    providers: ProviderManager,
    unified: PostgresUnifiedSettingsStore,
    edits: CloudSettingsEdits,
    acp: AcpClientConfigService,
    usage: AcpAccountUsageStore,
    shells: ShellCatalogService,
    mcp: McpManagerImpl,
    login: McpLogin,
    oauthStore: ProviderOAuth,
    connectStore: EnvironmentInventory,
    environmentBridge: CloudEnvironmentRuntimeBridge,
    turnErrors: Flow<AgentTurnError>,
    reportFrontendError: suspend (String?) -> Unit,
    catalogNonce: Flow<Long>,
    catalog: PostgresUnifiedSessionCatalog,
) {
    // Selection never waits for the independently cancellable enumeration request.
    unary(G.validateEnvironmentDirectory) { p, query -> daemon { admission.read { EnvironmentFileSystem.validateDirectory(environmentBridge.currentHub()?.channel, p.environmentId.value, query) } } }
    unary(G.listEnvironmentEntries) { p, query -> daemon { admission.read {
        val channel = environmentBridge.currentHub()?.channel
        EnvironmentFileSystem.listEntries(channel, p.environmentId.value, query) { environmentBridge.currentHub()?.channel === channel }
    } } }
    unary(G.openEnvironmentFileLocally) { p, query -> daemon { admission.run { EnvironmentFileSystem.bind(environmentBridge.currentHub()?.channel, p.environmentId.value).openFileLocally(query) } } }

    stream(G.turnErrors) { _, _ -> turnErrors }
    stream(G.unifiedSessionCatalogNonce) { _, _ ->
        requireProjectionOperator()
        admission.read { catalogNonce }
    }
    unary(G.readCatalog) { _, query ->
        requireProjectionOperator()
        globalOutcome { admission.run(cancelWithCaller = true) {
            if (!query.isValid()) throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Invalid session catalog query.")
            catalog.readCatalog(query)
        } }
    }
    unary(G.readTabs) { _, query ->
        requireProjectionOperator()
        globalOutcome { admission.run(cancelWithCaller = true) {
            if (!query.isValid()) throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Expected at most 32 unique agent IDs.")
            catalog.readTabs(query)
        } }
    }
    unary(G.listTaskSessions) { _, b ->
        requireProjectionOperator()
        globalOutcome { admission.run(cancelWithCaller = true) {
            requireIdleLimit(b.idleLimit)
            catalog.tasks(b)
        } }
    }
    unary(G.listSubagents) { p, query ->
        requireProjectionOperator()
        globalOutcome { admission.run(cancelWithCaller = true) {
            requireIdleLimit(query.idleLimit)
            catalog.subagents(p.agentId, query) ?: throw AgentNotFound()
        } }
    }

    stream(G.getFrontendSettingsFlow) { _, _ -> admission.read { unified.frontendSettings } }
    unary(G.compareAndSetFrontendSettings) { _, b ->
        globalOutcome { admission.run { edits.compareAndSetFrontendSettings(b.expect, b.update) } }
    }
    stream(G.getSettingsFlow) { _, _ -> admission.read { unified.settings } }
    unary(G.compareAndSetSettings) { _, b -> globalOutcome { admission.run { edits.updateBackend(b.expect, b.update, providers, acp) } } }
    unary(G.reportFrontendError) { _, b -> admission.run { reportFrontendError(b.message) } }

    // G89–G100: Providers Registry, Per-Provider Catalogs & Per-Provider Usage
    stream(G.getProvidersFlow) { _, _ -> admission.read { providers.providersFlow } }
    unary(G.upsertApiKeyProvider) { _, b -> globalOutcome { admission.run { providers.upsertApiKey(b) } } }
    unary(G.updateProvider) { _, b -> globalOutcome { admission.run { providers.update(b) } } }
    unary(G.deleteProvider) { _, b -> globalOutcome { admission.run { providers.delete(b.providerId) } } }
    unary(G.testProviderConnection) { _, b -> globalOutcome { admission.run { providers.testConnection(b.providerId) } } }
    stream(G.getProviderCatalogsFlow) { _, _ -> admission.read { providers.catalog.catalogsFlow } }
    unary(G.refreshProviderModelCatalog) { _, b ->
        if (b.providerId.isBlank()) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        globalOutcome { admission.run { providers.catalog.refreshModelCatalog(b.providerId) } }
    }
    unary(G.getProviderAccountUsage) { p, _ -> globalOutcome { admission.run { providers.catalog.getProviderAccountUsage(p.providerId) } } }
    unary(G.refreshProviderAccountUsage) { p, _ -> globalOutcome { admission.run { providers.catalog.refreshAccountUsage(p.providerId) } } }
    unary(G.consumeProviderUsageReset) { p, b ->
        if (b.creditId.isBlank()) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        globalOutcome { admission.run { providers.catalog.consumeUsageReset(p.providerId, b.creditId) } }
    }

    // G102–G105: ACP Client Profiles
    unary(G.listAcpClientConfigs) { _, _ -> admission.run { acp.listClientConfigs() } }
    unary(G.upsertAcpClientConfig) { _, b ->
        globalOutcome {
            admission.run { acp.upsertChecked(b.id, b.name, b.environmentId, b.command, b.args, b.defaults) }
        }
    }
    unary(G.deleteAcpClientConfig) { _, b -> globalOutcome { admission.run { acp.deleteClientConfig(b.id) } } }
    unary(G.probeAcpClientConfigOptions) { _, b ->
        globalOutcome { admission.run { acp.probeChecked(b.id, b.cwd) } }
    }
    unary(G.getAcpClientAccountUsage) { p, _ -> globalOutcome { admission.run(cancelWithCaller = true) { usage.readUsage(p.clientId) } } }
    unary(G.refreshAcpClientAccountUsage) { p, b ->
        globalOutcome { admission.run { usage.refreshChecked(p.clientId, b.maxAgeSeconds) } }
    }

    stream(G.getMcpServersFlow) { _, _ -> admission.read { edits.projectedMcpServersFlow } }
    unary(G.reconnectMcpServer) { _, b -> globalOutcome { admission.run { mcp.reconnect(b.serverName) } } }
    unary(G.logoutMcpServer) { _, b -> globalOutcome { admission.run { login.logout(b.serverName, oauthStore) } } }

    stream(G.getEnvironmentsFlow) { _, _ -> admission.read { environmentBridge.getEnvironmentsFlow() } }
    unary(G.revokeEnvironment) { _, b -> admission.run { connectStore.revoke(b.environmentId) } }
    unary(G.renameEnvironment) { _, b -> globalOutcome { admission.run { connectStore.renameChecked(b.environmentId, b.displayName) } } }
    unary(G.listEnvironmentShells) { p, _ -> globalOutcome { admission.read { shells.list(p.environmentId) } } }
    unary(G.upsertEnvironmentShell) { _, b -> globalOutcome { admission.run { shells.upsert(b) } } }
    unary(G.deleteEnvironmentShell) { _, b -> globalOutcome { admission.run { shells.removeDerived(b) } } }
    unary(G.refreshEnvironmentShells) { p, _ -> daemon { globalOutcome { admission.run { shells.refresh(p.environmentId) } } } }
    unary(G.spawnSession) { _, b -> globalOutcome { sessions.spawnSession(b) } }

    unary(G.deleteSchedule) { _, b -> admission.run { schedules.delete(b.scheduleId) } }
    unary(G.listAllSchedules) { _, _ -> admission.read { schedules.listAll() } }
    unary(G.updateSchedule) { _, b ->
        globalOutcome { admission.run { schedules.update(b.scheduleId, b.trigger, b.description, b.message, b.enabled) } }
    }

    unary(G.forkAgentHistory) { p, b -> globalOutcome { sessions.forkAgentHistory(p.agentId, b.untilExclusive, b.expectedCacheNonce) } }
    unary(G.deleteSession) { p, _ -> globalOutcome { sessions.deleteSession(p.rootAgentId) } }
    unary(G.archiveSession) { p, _ -> globalOutcome { sessions.archiveSession(p.rootAgentId) } }
    unary(G.unarchiveSession) { p, _ -> globalOutcome { sessions.unarchiveSession(p.rootAgentId) } }
}

internal fun CloudBusinessRoutes.registerAccountAccessDomains(
    auth: AuthService,
    tokenStore: PostgresAuthTokenStore,
    inventory: EnvironmentInventory,
    config: CloudBackendServerConfig,
    proxies: TrustedProxyAllowlist,
    onTokenRevoked: (String) -> Unit,
) {
    val io = tokenStore.ioDispatcher
    fun CloudBusinessCall.accessOrigin(): Pair<String, String> =
        resolveEffectiveOrigin(requestCall, config, proxies).effectivePublicBaseUrl to clientIpRateLimitKey(requestCall, proxies)

    fun <P, B, R> account(spec: BusinessHttpRoute<P, B, R>, handle: suspend (B, String) -> R) {
        unary(spec) { _, body ->
            requireProjectionOperator()
            handle(body, accessOrigin().second)
        }
    }
    unary(G.createEnvironmentConnectCommand) { _, body ->
        globalOutcome { inventory.createConnectCommand(accessOrigin().first, body) }
    }
    account(G.listDeviceTokens) { _, _ -> withContext(io) { auth.listTokens().map { it.accessInfo() } } }
    account(G.createDeviceToken) { request, _ -> globalOutcome {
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
            val issued = auth.createToken(target, expiresAt)
            IssuedAccessDeviceToken(issued.record.accessInfo(), issued.plaintextToken)
        }
    } }
    account(G.revokeDeviceToken) { request, _ ->
        val id = request.id.trim()
        val revoked = withContext(io) { auth.revokeToken(id) }
        if (revoked) onTokenRevoked(id)
        revoked
    }
    account(G.listPasskeys) { _, _ -> withContext(io) {
        auth.listPasskeys().map { AccessPasskey(it.id, it.label, it.createdAt, it.lastUsedAt) }
    } }
    account(G.deletePasskey) { request, _ -> withContext(io) { auth.deletePasskey(request.id) } }
    account(G.changeAccessPassword) { request, rateLimitIp ->
        val current = request.currentPassword.toCharArray()
        val replacement = request.newPassword.toCharArray()
        try {
            withContext(io) { auth.changePassword(rateLimitIp, current, replacement) }
        } finally {
            current.fill('\u0000')
            replacement.fill('\u0000')
        }
    }

    account(G.logoutAllBrowserSessions) { _, _ -> withContext(io) { auth.logoutAllBrowserSessions() } }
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
} catch (failure: CacheNonceMismatch) {
    rejectBusiness(BusinessErrorCode.CACHE_NONCE_MISMATCH, cause = failure)
} catch (failure: RevertClockMismatchException) {
    rejectBusiness(BusinessErrorCode.REVERT_CLOCK_MISMATCH, cause = failure)
} catch (failure: AskAnswerRejected) {
    val code = when {
        failure.alreadyAnswered -> BusinessErrorCode.ASK_ALREADY_ANSWERED
        failure.alreadyCancelled -> BusinessErrorCode.ASK_ALREADY_CANCELLED
        else -> BusinessErrorCode.ASK_NOT_FOUND
    }
    rejectBusiness(code, cause = failure)
} catch (failure: AskUserEntryNotFound) {
    rejectBusiness(BusinessErrorCode.ASK_NOT_FOUND, cause = failure)
} catch (failure: AskUserAlreadyAnswered) {
    rejectBusiness(BusinessErrorCode.ASK_ALREADY_ANSWERED, cause = failure)
} catch (failure: AskUserAlreadyCancelled) {
    rejectBusiness(BusinessErrorCode.ASK_ALREADY_CANCELLED, cause = failure)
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
    rejectBusiness(failure.code, cause = failure)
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
    return when (val classified = original.cause) {
        is InvalidFrontendSettings -> BusinessRejected(
            BusinessErrorCode.INVALID_SETTINGS,
            BusinessEffect.NotApplied,
            message = failure.message,
            cause = failure,
        )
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

private fun requireIdleLimit(limit: Int?) {
        if (limit != null && limit < 0) throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Idle limit must not be negative.")
    }
