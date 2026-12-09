package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException
import io.github.stream29.kodex.agentsession.postgres.InvalidSessionGroupQuery
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.InvalidFrontendSettings
import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.GlobalOperationRejected
import io.github.stream29.kodex.rpc.server.GlobalProviderTools
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionHasRunningSubagents
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound

/**
 * Registers all Global business HTTP/SSE routes (G1–G105) onto [CloudBusinessRoutes].
 */
internal fun CloudBusinessRoutes.registerGlobalDomains(services: BackendServices) {
    // Selection never waits for the independently cancellable enumeration request.
    unary(G.validateDirectory) { _, query -> daemon { legacy.global.validateDirectory(query) } }
    unary(G.listDirectories) { _, query -> daemon { legacy.global.listDirectories(query) } }
    unary(G.evaluateContextPaths) { _, query -> legacy.global.evaluateContextPaths(query) }

    stream(G.getSessionGroupsNonceFlow) { _, _ -> legacy.global.getSessionGroupsNonceFlow() }
    unary(G.listSessionGroups) { _, _ -> legacy.global.listSessionGroups() }
    stream(G.getSessionGroupNonceFlow) { _, b -> legacy.global.getSessionGroupNonceFlow(b.cwd, b.environmentId) }
    unary(G.listSessionsInGroup) { _, b ->
        globalOutcome { legacy.global.listSessionsInGroup(b.cwd, b.includeArchived, b.limit, b.environmentId) }
    }
    stream(G.unifiedSessionCatalogNonce) { _, _ ->
        requireCatalogOperator()
        legacy.global.unifiedSessionCatalogNonce()
    }
    unary(G.listSessionGroupHeads) { _, _ ->
        requireCatalogOperator()
        legacy.global.listSessionGroupHeads()
    }
    unary(G.listUnifiedSessionsInGroup) { _, b ->
        requireCatalogOperator()
        globalOutcome { legacy.global.listUnifiedSessionsInGroup(b) }
    }
    unary(G.listTaskSessions) { _, b ->
        requireCatalogOperator()
        legacy.global.listTaskSessions(b)
    }

    unary(G.listDeviceTokens) { _, _ -> legacy.global.listDeviceTokens() }
    unary(G.createDeviceToken) { _, b -> globalOutcome { legacy.global.createDeviceToken(b) } }
    unary(G.revokeDeviceToken) { _, b -> legacy.global.revokeDeviceToken(b.id) }
    unary(G.listPasskeys) { _, _ -> legacy.global.listPasskeys() }
    unary(G.deletePasskey) { _, b -> legacy.global.deletePasskey(b.id) }
    unary(G.changeAccessPassword) { _, b -> legacy.global.changeAccessPassword(b) }
    unary(G.logoutAllBrowserSessions) { _, _ -> legacy.global.logoutAllBrowserSessions() }

    unary(G.getFrontendSettings) { _, _ -> legacy.global.getFrontendSettings() }
    stream(G.getFrontendSettingsFlow) { _, _ -> legacy.global.getFrontendSettingsFlow() }
    unary(G.compareAndSetFrontendSettings) { _, b ->
        globalOutcome { legacy.global.compareAndSetFrontendSettings(b.expect, b.update) }
    }
    unary(G.getSettings) { _, _ -> legacy.global.getSettings() }
    stream(G.getSettingsFlow) { _, _ -> legacy.global.getSettingsFlow() }
    unary(G.compareAndSetSettings) { _, b -> globalOutcome { legacy.global.compareAndSetSettings(b.expect, b.update) } }
    unary(G.reportFrontendError) { _, b -> legacy.global.reportFrontendError(b.message) }

    // G88–G100: Providers Registry, Per-Provider Catalogs & Per-Provider Usage
    unary(G.listProviders) { _, _ -> legacy.global.listProviders() }
    stream(G.getProvidersFlow) { _, _ -> legacy.global.getProvidersFlow() }
    unary(G.upsertCodexApiProvider) { _, b -> globalOutcome { legacy.global.upsertCodexApiProvider(b) } }
    unary(G.updateProvider) { _, b -> globalOutcome { legacy.global.updateProvider(b) } }
    unary(G.deleteProvider) { _, b -> globalOutcome { legacy.global.deleteProvider(b.providerId) } }
    unary(G.testProviderConnection) { _, b -> globalOutcome { legacy.global.testProviderConnection(b.providerId) } }
    unary(G.getProviderCatalogs) { _, _ -> legacy.global.getProviderCatalogs() }
    stream(G.getProviderCatalogsFlow) { _, _ -> legacy.global.getProviderCatalogsFlow() }
    unary(G.refreshProviderModelCatalog) { _, b ->
        if (b.providerId.isBlank()) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        globalOutcome { legacy.global.refreshProviderModelCatalog(b.providerId) }
    }
    unary(G.getProviderAccountUsage) { p, _ -> globalOutcome { legacy.global.getProviderAccountUsage(p.providerId) } }
    stream(G.getProviderAccountUsageFlow) { p, _ -> legacy.global.getProviderAccountUsageFlow(p.providerId) }
    unary(G.refreshProviderAccountUsage) { p, _ -> globalOutcome { legacy.global.refreshProviderAccountUsage(p.providerId) } }
    unary(G.consumeProviderUsageReset) { p, b ->
        if (b.creditId.isBlank()) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        globalOutcome { legacy.global.consumeProviderUsageReset(p.providerId, b.creditId) }
    }

    // G101–G105: ACP Client Profiles
    unary(G.listAcpEnvironments) { _, _ -> legacy.global.listAcpEnvironments() }
    unary(G.listAcpClientConfigs) { _, _ -> legacy.global.listAcpClientConfigs() }
    unary(G.upsertAcpClientConfig) { _, b ->
        globalOutcome {
            legacy.global.upsertAcpClientConfig(b.id, b.name, b.environmentId, b.command, b.args, b.defaults)
        }
    }
    unary(G.deleteAcpClientConfig) { _, b -> globalOutcome { legacy.global.deleteAcpClientConfig(b.id) } }
    unary(G.probeAcpClientConfigOptions) { _, b ->
        globalOutcome { legacy.global.probeAcpClientConfigOptions(b.id, b.cwd) }
    }

    unary(G.getMcpServers) { _, _ -> legacy.global.getMcpServers() }
    stream(G.getMcpServersFlow) { _, _ -> legacy.global.getMcpServersFlow() }
    unary(G.setMcpServerEnabled) { _, b -> globalOutcome { legacy.global.setMcpServerEnabled(b.serverName, b.enabled) } }
    unary(G.reconnectMcpServer) { _, b -> globalOutcome { legacy.global.reconnectMcpServer(b.serverName) } }
    unary(G.logoutMcpServer) { _, b -> globalOutcome { legacy.global.logoutMcpServer(b.serverName) } }
    unary(G.listMcpTools) { _, _ -> legacy.global.listMcpTools() }
    unary(G.callMcpTool) { _, b -> globalOutcome { legacy.global.callMcpTool(b.serverName, b.toolName, b.arguments) } }

    unary(G.getSessionCatalog) { p, _ -> legacy.global.getSessionCatalog(p.includeArchived) }
    unary(G.getEnvironments) { _, _ -> legacy.global.getEnvironments() }
    stream(G.getEnvironmentsFlow) { _, _ -> legacy.global.getEnvironmentsFlow() }
    unary(G.revokeEnvironment) { _, b -> legacy.global.revokeEnvironment(b.environmentId) }
    unary(G.renameEnvironment) { _, b -> globalOutcome { legacy.global.renameEnvironment(b.environmentId, b.displayName) } }
    unary(G.createEnvironmentConnectCommand) { _, b -> globalOutcome { legacy.global.createEnvironmentConnectCommand(b) } }
    unary(G.getSessionEnvironmentId) { p, _ -> globalOutcome { legacy.global.getSessionEnvironmentId(p.agentId) } }
    unary(G.isRootAgent) { p, _ -> legacy.global.isRootAgent(p.agentId) }
    unary(G.createSession) { _, b ->
        globalOutcome {
            legacy.global.createSession(b.cwd, b.environmentId, b.providerId, b.acpClientConfigId, b.acpConfigOverrides)
        }
    }
    unary(G.spawnSession) { _, b -> legacy.global.spawnSession(b) }

    unary(G.queryAgentSql) { _, b -> legacy.global.queryAgentSql(b.sql) }
    unary(G.getAgentSqlSchema) { _, _ -> legacy.global.getAgentSqlSchema() }
    unary(G.createSchedule) { p, b -> globalOutcome { legacy.global.createSchedule(p.agentId, b.trigger, b.description) } }
    unary(G.listSchedules) { p, _ -> globalOutcome { legacy.global.listSchedules(p.agentId) } }
    unary(G.deleteSchedule) { _, b -> legacy.global.deleteSchedule(b.scheduleId) }
    unary(G.listAllSchedules) { _, _ -> legacy.global.listAllSchedules() }
    stream(G.getSchedulesFlow) { _, _ -> legacy.global.getSchedulesFlow() }
    unary(G.updateSchedule) { _, b ->
        globalOutcome { legacy.global.updateSchedule(b.scheduleId, b.trigger, b.description) }
    }

    unary(G.archiveSession) { p, _ -> globalOutcome { legacy.global.archiveSession(p.rootAgentId) } }
    unary(G.unarchiveSession) { p, _ -> globalOutcome { legacy.global.unarchiveSession(p.rootAgentId) } }
    unary(G.forkAgent) { p, _ -> globalOutcome { legacy.global.forkAgent(p.agentId) } }
    unary(G.forkAgentHistory) { p, b ->
        globalOutcome { legacy.global.forkAgentHistory(p.agentId, b.untilExclusive, b.expectedCacheNonce) }
    }
    unary(G.deleteSession) { p, _ -> globalOutcome { legacy.global.deleteSession(p.rootAgentId) } }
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
    rejectBusiness(BusinessErrorCode.AGENT_NOT_ACTIVE)
} catch (_: SessionNotFound) {
    rejectBusiness(BusinessErrorCode.SESSION_NOT_FOUND)
} catch (_: CacheNonceMismatch) {
    rejectBusiness(BusinessErrorCode.CACHE_NONCE_MISMATCH)
} catch (_: SessionHasRunningSubagents) {
    rejectBusiness(BusinessErrorCode.SESSION_HAS_RUNNING_SUBAGENTS)
} catch (_: NonRootScheduleTargetException) {
    rejectBusiness(BusinessErrorCode.INVALID_SCHEDULE)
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
