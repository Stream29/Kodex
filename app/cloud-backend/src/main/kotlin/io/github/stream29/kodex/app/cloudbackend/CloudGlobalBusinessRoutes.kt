package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException
import io.github.stream29.kodex.agentsession.postgres.InvalidSessionGroupQuery
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.InvalidFrontendSettings
import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.server.AgentOperationRejected
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.GlobalOperationRejected
import io.github.stream29.kodex.rpc.server.GlobalProviderTools
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionHasRunningSubagents
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound

/**
 * Registers Global business HTTP/SSE routes onto [CloudBusinessRoutes].
 */
internal fun CloudBusinessRoutes.registerGlobalDomains(services: BackendServices) {
    val global = services.global
    val sessions = services.sessions

    // Selection never waits for the independently cancellable enumeration request.
    unary(G.validateDirectory) { _, query -> daemon { global.validateDirectory(query) } }
    unary(G.listDirectories) { _, query -> daemon { global.listDirectories(query) } }
    unary(G.evaluateContextPaths) { _, query -> global.evaluateContextPaths(query) }

    stream(G.getSessionGroupsNonceFlow) { _, _ -> global.getSessionGroupsNonceFlow() }
    unary(G.listSessionGroups) { _, _ -> global.listSessionGroups() }
    stream(G.getSessionGroupNonceFlow) { _, b -> global.getSessionGroupNonceFlow(b.cwd, b.environmentId) }
    unary(G.listSessionsInGroup) { _, b ->
        globalOutcome { global.listSessionsInGroup(b.cwd, b.includeArchived, b.limit, b.environmentId) }
    }
    stream(G.unifiedSessionCatalogNonce) { _, _ ->
        requireCatalogOperator()
        global.unifiedSessionCatalogNonce()
    }
    unary(G.listSessionGroupHeads) { _, _ ->
        requireCatalogOperator()
        global.listSessionGroupHeads()
    }
    unary(G.listUnifiedSessionsInGroup) { _, b ->
        requireCatalogOperator()
        globalOutcome { global.listUnifiedSessionsInGroup(b) }
    }
    unary(G.listTaskSessions) { _, b ->
        requireCatalogOperator()
        global.listTaskSessions(b)
    }
    unary(G.listSubagents) { p, _ ->
        requireCatalogOperator()
        globalOutcome { global.listSubagents(p.agentId) }
    }

    unary(G.listDeviceTokens) { _, _ -> access.listDeviceTokens() }
    unary(G.createDeviceToken) { _, b -> globalOutcome { access.createDeviceToken(b) } }
    unary(G.revokeDeviceToken) { _, b -> access.revokeDeviceToken(b.id) }
    unary(G.listPasskeys) { _, _ -> access.listPasskeys() }
    unary(G.deletePasskey) { _, b -> access.deletePasskey(b.id) }
    unary(G.changeAccessPassword) { _, b -> access.changeAccessPassword(b) }
    unary(G.logoutAllBrowserSessions) { _, _ -> access.logoutAllBrowserSessions() }

    unary(G.getFrontendSettings) { _, _ -> global.getFrontendSettings() }
    stream(G.getFrontendSettingsFlow) { _, _ -> global.getFrontendSettingsFlow() }
    unary(G.compareAndSetFrontendSettings) { _, b ->
        globalOutcome { global.compareAndSetFrontendSettings(b.expect, b.update) }
    }
    unary(G.getSettings) { _, _ -> global.getSettings() }
    stream(G.getSettingsFlow) { _, _ -> global.getSettingsFlow() }
    unary(G.compareAndSetSettings) { _, b -> globalOutcome { global.compareAndSetSettings(b.expect, b.update) } }
    unary(G.reportFrontendError) { _, b -> global.reportFrontendError(b.message) }

    // G88–G100: Providers Registry, Per-Provider Catalogs & Per-Provider Usage
    unary(G.listProviders) { _, _ -> global.listProviders() }
    stream(G.getProvidersFlow) { _, _ -> global.getProvidersFlow() }
    unary(G.upsertCodexApiProvider) { _, b -> globalOutcome { global.upsertCodexApiProvider(b) } }
    unary(G.updateProvider) { _, b -> globalOutcome { global.updateProvider(b) } }
    unary(G.deleteProvider) { _, b -> globalOutcome { global.deleteProvider(b.providerId) } }
    unary(G.testProviderConnection) { _, b -> globalOutcome { global.testProviderConnection(b.providerId) } }
    unary(G.getProviderCatalogs) { _, _ -> global.getProviderCatalogs() }
    stream(G.getProviderCatalogsFlow) { _, _ -> global.getProviderCatalogsFlow() }
    unary(G.refreshProviderModelCatalog) { _, b ->
        if (b.providerId.isBlank()) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        globalOutcome { global.refreshProviderModelCatalog(b.providerId) }
    }
    unary(G.getProviderAccountUsage) { p, _ -> globalOutcome { global.getProviderAccountUsage(p.providerId) } }
    stream(G.getProviderAccountUsageFlow) { p, _ -> global.getProviderAccountUsageFlow(p.providerId) }
    unary(G.refreshProviderAccountUsage) { p, _ -> globalOutcome { global.refreshProviderAccountUsage(p.providerId) } }
    unary(G.consumeProviderUsageReset) { p, b ->
        if (b.creditId.isBlank()) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        globalOutcome { global.consumeProviderUsageReset(p.providerId, b.creditId) }
    }

    // G101–G105: ACP Client Profiles
    unary(G.listAcpEnvironments) { _, _ -> global.listAcpEnvironments() }
    unary(G.listAcpClientConfigs) { _, _ -> global.listAcpClientConfigs() }
    unary(G.upsertAcpClientConfig) { _, b ->
        globalOutcome {
            global.upsertAcpClientConfig(b.id, b.name, b.environmentId, b.command, b.args, b.defaults)
        }
    }
    unary(G.deleteAcpClientConfig) { _, b -> globalOutcome { global.deleteAcpClientConfig(b.id) } }
    unary(G.probeAcpClientConfigOptions) { _, b ->
        globalOutcome { global.probeAcpClientConfigOptions(b.id, b.cwd) }
    }

    unary(G.getMcpServers) { _, _ -> global.getMcpServers() }
    stream(G.getMcpServersFlow) { _, _ -> global.getMcpServersFlow() }
    unary(G.setMcpServerEnabled) { _, b -> globalOutcome { global.setMcpServerEnabled(b.serverName, b.enabled) } }
    unary(G.reconnectMcpServer) { _, b -> globalOutcome { global.reconnectMcpServer(b.serverName) } }
    unary(G.logoutMcpServer) { _, b -> globalOutcome { global.logoutMcpServer(b.serverName) } }
    unary(G.listMcpTools) { _, _ -> global.listMcpTools() }
    unary(G.callMcpTool) { _, b -> globalOutcome { global.callMcpTool(b.serverName, b.toolName, b.arguments) } }

    unary(G.getSessionCatalog) { p, _ -> sessions.getSessionCatalog(p.includeArchived) }
    unary(G.getEnvironments) { _, _ -> global.getEnvironments() }
    stream(G.getEnvironmentsFlow) { _, _ -> global.getEnvironmentsFlow() }
    unary(G.revokeEnvironment) { _, b -> global.revokeEnvironment(b.environmentId) }
    unary(G.renameEnvironment) { _, b -> globalOutcome { global.renameEnvironment(b.environmentId, b.displayName) } }
    unary(G.createEnvironmentConnectCommand) { _, b -> globalOutcome { access.createEnvironmentConnectCommand(b) } }
    unary(G.isRootAgent) { p, _ -> sessions.isRootAgent(p.agentId) }
    unary(G.spawnSession) { _, b -> globalOutcome { sessions.spawnSession(b) } }

    unary(G.queryAgentSql) { _, b -> global.queryAgentSql(b.sql) }
    unary(G.getAgentSqlSchema) { _, _ -> global.getAgentSqlSchema() }
    unary(G.createSchedule) { p, b -> globalOutcome { global.createSchedule(p.agentId, b.trigger, b.description) } }
    unary(G.listSchedules) { p, _ -> globalOutcome { global.listSchedules(p.agentId) } }
    unary(G.deleteSchedule) { _, b -> global.deleteSchedule(b.scheduleId) }
    unary(G.listAllSchedules) { _, _ -> global.listAllSchedules() }
    stream(G.getSchedulesFlow) { _, _ -> global.getSchedulesFlow() }
    unary(G.updateSchedule) { _, b ->
        globalOutcome { global.updateSchedule(b.scheduleId, b.trigger, b.description) }
    }

    unary(G.archiveSession) { p, _ -> globalOutcome { sessions.archiveSession(p.rootAgentId) } }
    unary(G.unarchiveSession) { p, _ -> globalOutcome { sessions.unarchiveSession(p.rootAgentId) } }
    unary(G.forkAgent) { p, _ -> globalOutcome { sessions.forkAgent(p.agentId) } }
    unary(G.forkAgentHistory) { p, b -> globalOutcome { sessions.forkAgentHistory(p.agentId, b) } }
    unary(G.deleteSession) { p, _ -> globalOutcome { sessions.deleteSession(p.rootAgentId) } }
    registerGlobalProviderTools(services.providerTools)
}

private fun CloudBusinessCall.requireCatalogOperator() {
    if (identity.caller != BusinessCaller.OperatorBearer && identity.caller != BusinessCaller.OperatorCookie) {
        rejectBusiness(BusinessErrorCode.FORBIDDEN)
    }
}

internal fun CloudBusinessRoutes.registerGlobalProviderTools(providerTools: GlobalProviderTools) {
    providerTool(G.runGlobalWebSearch) { body -> providerTools.runGlobalWebSearch(body.commands) }
    providerTool(G.generateGlobalImage) { body -> providerTools.generateGlobalImage(body.arguments) }
}

private fun <B, R> CloudBusinessRoutes.providerTool(
    spec: BusinessHttpRoute<Unit, B, R>,
    invoke: suspend (B) -> R,
) = unary(spec) { _, body ->
    try {
        invoke(body)
    } catch (failure: Exception) {
        throw failure.toAgentBusinessFailure(spec.domainErrors)
    }
}

private suspend inline fun <T> globalOutcome(call: () -> T): T = try {
    call()
} catch (_: AgentNotFound) {
    rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
} catch (_: AgentNotActive) {
    rejectBusiness(BusinessErrorCode.AGENT_NOT_FOUND)
} catch (_: SessionNotFound) {
    rejectBusiness(BusinessErrorCode.SESSION_NOT_FOUND)
} catch (_: CacheNonceMismatch) {
    rejectBusiness(BusinessErrorCode.CACHE_NONCE_MISMATCH)
} catch (_: SessionHasRunningSubagents) {
    rejectBusiness(BusinessErrorCode.SESSION_HAS_RUNNING_SUBAGENTS)
} catch (_: NonRootScheduleTargetException) {
    rejectBusiness(BusinessErrorCode.INVALID_SCHEDULE)
} catch (failure: AgentOperationRejected) {
    throw BusinessRejected(failure.code, BusinessEffect.NotApplied)
} catch (failure: IllegalArgumentException) {
    val original = generateSequence(failure) { it.cause as? IllegalArgumentException }.last()
    when (val classified = original.cause) {
        is InvalidFrontendSettings -> rejectBusiness(BusinessErrorCode.INVALID_SETTINGS)
        is InvalidAccessDeviceTarget -> rejectBusiness(BusinessErrorCode.INVALID_ACCESS_TARGET)
        is InvalidEnvironmentConnectRequest -> rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        is InvalidSessionGroupQuery -> rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        is GlobalOperationRejected -> throw BusinessRejected(classified.code, classified.effect)
        is McpOperationRejected -> rejectBusiness(when (classified.reason) {
            McpOperationRejected.Reason.MissingServer -> BusinessErrorCode.MCP_SERVER_NOT_FOUND
            McpOperationRejected.Reason.DisabledServer -> BusinessErrorCode.MCP_SERVER_DISABLED
            McpOperationRejected.Reason.ClientUnavailable -> BusinessErrorCode.UNAVAILABLE
            McpOperationRejected.Reason.OAuthBusy -> BusinessErrorCode.OAUTH_BUSY
        })
        else -> throw failure
    }
}
