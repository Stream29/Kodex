package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.GlobalOperationRejected
import io.github.stream29.kodex.environment.host.InvalidEnvironmentConnectRequest
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.eventbus.contract.DynamicEventErrorCode
import io.github.stream29.kodex.eventbus.contract.DynamicEventException
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.settings.InvalidFrontendSettings
import io.github.stream29.kodex.mcp.contract.McpOperationRejected
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes as G
import io.github.stream29.kodex.rpc.server.AgentOperationRejected
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionHasRunningSubagents
import io.github.stream29.kodex.utils.rpcexception.SessionHasSchedules
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound

/**
 * Registers Global business HTTP/SSE routes onto [CloudBusinessRoutes].
 */
internal fun CloudBusinessRoutes.registerGlobalDomains(services: BackendServices) {
    val global = services.global
    val sessions = services.sessions

    // Selection never waits for the independently cancellable enumeration request.
    unary(G.validateEnvironmentDirectory) { p, query -> daemon { global.validateEnvironmentDirectory(p.environmentId.value, query) } }
    unary(G.listEnvironmentEntries) { p, query -> daemon { global.listEnvironmentEntries(p.environmentId.value, query) } }
    unary(G.openEnvironmentFileLocally) { p, query -> daemon { global.openEnvironmentFileLocally(p.environmentId.value, query) } }

    stream(G.turnErrors) { _, _ -> global.turnErrors() }
    stream(G.unifiedSessionCatalogNonce) { _, _ ->
        requireProjectionOperator()
        global.unifiedSessionCatalogNonce()
    }
    unary(G.readCatalog) { _, query ->
        requireProjectionOperator()
        globalOutcome { global.readCatalog(query) }
    }
    unary(G.readTabs) { _, query ->
        requireProjectionOperator()
        globalOutcome { global.readTabs(query) }
    }
    unary(G.listTaskSessions) { _, b ->
        requireProjectionOperator()
        globalOutcome { global.listTaskSessions(b) }
    }
    unary(G.listSubagents) { p, query ->
        requireProjectionOperator()
        globalOutcome { global.listSubagents(p.agentId, query) }
    }

    registerAccountAccessDomains()

    stream(G.getFrontendSettingsFlow) { _, _ -> global.getFrontendSettingsFlow() }
    unary(G.compareAndSetFrontendSettings) { _, b ->
        globalOutcome { global.compareAndSetFrontendSettings(b.expect, b.update) }
    }
    stream(G.getSettingsFlow) { _, _ -> global.getSettingsFlow() }
    unary(G.compareAndSetSettings) { _, b -> globalOutcome { global.compareAndSetSettings(b.expect, b.update) } }
    unary(G.reportFrontendError) { _, b -> global.reportFrontendError(b.message) }

    // G89–G100: Providers Registry, Per-Provider Catalogs & Per-Provider Usage
    stream(G.getProvidersFlow) { _, _ -> global.getProvidersFlow() }
    unary(G.upsertApiKeyProvider) { _, b -> globalOutcome { global.upsertApiKeyProvider(b) } }
    unary(G.updateProvider) { _, b -> globalOutcome { global.updateProvider(b) } }
    unary(G.deleteProvider) { _, b -> globalOutcome { global.deleteProvider(b.providerId) } }
    unary(G.testProviderConnection) { _, b -> globalOutcome { global.testProviderConnection(b.providerId) } }
    stream(G.getProviderCatalogsFlow) { _, _ -> global.getProviderCatalogsFlow() }
    unary(G.refreshProviderModelCatalog) { _, b ->
        if (b.providerId.isBlank()) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        globalOutcome { global.refreshProviderModelCatalog(b.providerId) }
    }
    unary(G.getProviderAccountUsage) { p, _ -> globalOutcome { global.getProviderAccountUsage(p.providerId) } }
    unary(G.refreshProviderAccountUsage) { p, _ -> globalOutcome { global.refreshProviderAccountUsage(p.providerId) } }
    unary(G.consumeProviderUsageReset) { p, b ->
        if (b.creditId.isBlank()) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        globalOutcome { global.consumeProviderUsageReset(p.providerId, b.creditId) }
    }

    // G102–G105: ACP Client Profiles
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
    unary(G.getAcpClientAccountUsage) { p, _ -> globalOutcome { global.getAcpClientAccountUsage(p.clientId) } }
    unary(G.refreshAcpClientAccountUsage) { p, b ->
        globalOutcome { global.refreshAcpClientAccountUsage(p.clientId, b.maxAgeSeconds) }
    }

    stream(G.getMcpServersFlow) { _, _ -> global.getMcpServersFlow() }
    unary(G.reconnectMcpServer) { _, b -> globalOutcome { global.reconnectMcpServer(b.serverName) } }
    unary(G.logoutMcpServer) { _, b -> globalOutcome { global.logoutMcpServer(b.serverName) } }

    stream(G.getEnvironmentsFlow) { _, _ -> global.getEnvironmentsFlow() }
    unary(G.revokeEnvironment) { _, b -> global.revokeEnvironment(b.environmentId) }
    unary(G.renameEnvironment) { _, b -> globalOutcome { global.renameEnvironment(b.environmentId, b.displayName) } }
    unary(G.createEnvironmentConnectCommand) { _, b -> globalOutcome { access.createEnvironmentConnectCommand(b) } }
    unary(G.listEnvironmentShells) { p, _ -> globalOutcome { global.listEnvironmentShells(p.environmentId) } }
    unary(G.upsertEnvironmentShell) { _, b -> globalOutcome { global.upsertEnvironmentShell(b) } }
    unary(G.deleteEnvironmentShell) { _, b -> globalOutcome { global.deleteEnvironmentShell(b) } }
    unary(G.refreshEnvironmentShells) { p, _ -> daemon { globalOutcome { global.refreshEnvironmentShells(p.environmentId) } } }
    unary(G.spawnSession) { _, b -> globalOutcome { sessions.spawnSession(b) } }

    unary(G.deleteSchedule) { _, b -> global.deleteSchedule(b.scheduleId) }
    unary(G.listAllSchedules) { _, _ -> global.listAllSchedules() }
    unary(G.updateSchedule) { _, b ->
        globalOutcome { global.updateSchedule(b.scheduleId, b.trigger, b.description, b.message, b.enabled) }
    }

    unary(G.forkAgentHistory) { p, b -> globalOutcome { sessions.forkAgentHistory(p.agentId, b) } }
    unary(G.deleteSession) { p, _ -> globalOutcome { sessions.deleteSession(p.rootAgentId) } }
    unary(G.archiveSession) { p, _ -> globalOutcome { sessions.archiveSession(p.rootAgentId) } }
    unary(G.unarchiveSession) { p, _ -> globalOutcome { sessions.unarchiveSession(p.rootAgentId) } }
}

internal fun CloudBusinessRoutes.registerAccountAccessDomains() {
    unary(G.listDeviceTokens) { _, _ -> requireBusinessOperator(); access.listDeviceTokens() }
    unary(G.createDeviceToken) { _, b -> requireBusinessOperator(); globalOutcome { access.createDeviceToken(b) } }
    unary(G.revokeDeviceToken) { _, b -> requireBusinessOperator(); access.revokeDeviceToken(b.id) }
    unary(G.listPasskeys) { _, _ -> requireBusinessOperator(); access.listPasskeys() }
    unary(G.deletePasskey) { _, b -> requireBusinessOperator(); access.deletePasskey(b.id) }
    unary(G.changeAccessPassword) { _, b -> requireBusinessOperator(); access.changeAccessPassword(b) }
    unary(G.logoutAllBrowserSessions) { _, _ -> requireBusinessOperator(); access.logoutAllBrowserSessions() }
}

internal fun CloudBusinessCall.requireProjectionOperator() = requireBusinessOperator()

private fun CloudBusinessCall.requireBusinessOperator() {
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
