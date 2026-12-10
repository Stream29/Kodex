package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.rpc.RpcServices
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentCompleted
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.AskAnswerRejected
import io.github.stream29.kodex.utils.rpcexception.BackendLocalCredentialRequired
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionHasRunningSubagents
import io.github.stream29.kodex.utils.rpcexception.SessionNotActive
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import io.github.stream29.kodex.utils.rpcexception.SubagentCompletionNoticeFailed
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.serialization.json.JsonObject

internal fun RpcServices.asFrontendBusiness(): FrontendBusiness {
    val services = this
    return object : FrontendBusiness {
        override val global: GlobalBusiness = services.global.asGlobalBusiness()
        override val agent: AgentBusiness = services.runtime.asAgentBusiness()
    }
}

private fun GlobalRpc.asGlobalBusiness(): GlobalBusiness {
    val rpc = this
    return object : GlobalBusiness {
        override suspend fun runGlobalWebSearch(commands: SearchCommands): SearchResponse =
            error("Unexpected global search in legacy test adapter")
        override suspend fun generateGlobalImage(arguments: ImageGenToolArguments): GeneratedImagePayload =
            error("Unexpected global image generation in legacy test adapter")
        override suspend fun listDeviceTokens(): List<AccessDeviceToken> = mapLegacy { rpc.listDeviceTokens() }
        override suspend fun createDeviceToken(request: CreateAccessDeviceToken): IssuedAccessDeviceToken = mapLegacy { rpc.createDeviceToken(request) }
        override suspend fun revokeDeviceToken(id: String): Boolean = mapLegacy { rpc.revokeDeviceToken(id) }
        override suspend fun listPasskeys(): List<AccessPasskey> = mapLegacy { rpc.listPasskeys() }
        override suspend fun deletePasskey(id: String): Boolean = mapLegacy { rpc.deletePasskey(id) }
        override suspend fun changeAccessPassword(request: ChangeAccessPassword): AccessPasswordChangeResult = mapLegacy { rpc.changeAccessPassword(request) }
        override suspend fun logoutAllBrowserSessions(): Unit = mapLegacy { rpc.logoutAllBrowserSessions() }
        override suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult = mapLegacy { rpc.validateDirectory(query) }
        override suspend fun listDirectories(query: DirectoryQuery): DirectoryListResult = mapLegacy { rpc.listDirectories(query) }
        override suspend fun evaluateContextPaths(query: ContextPathQuery): ContextPathEvaluation = mapLegacy { rpc.evaluateContextPaths(query) }
        override suspend fun getFrontendSettings(): CliFrontendSettings = mapLegacy { rpc.getFrontendSettings() }
        override fun getFrontendSettingsFlow(): Flow<CliFrontendSettings> = rpc.getFrontendSettingsFlow().mapLegacyFlow()
        override suspend fun compareAndSetFrontendSettings(expect: CliFrontendSettings, update: CliFrontendSettings): Boolean =
            mapLegacy { rpc.compareAndSetFrontendSettings(expect, update) }
        override suspend fun getSettings(): BackendSettings = mapLegacy { rpc.getSettings() }
        override fun getSettingsFlow(): Flow<BackendSettings> = rpc.getSettingsFlow().mapLegacyFlow()
        override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean =
            mapLegacy { rpc.compareAndSetSettings(expect, update) }

        override suspend fun listProviders(): List<ProviderSummary> = mapLegacy { rpc.listProviders() }
        override fun getProvidersFlow(): Flow<List<ProviderSummary>> = rpc.getProvidersFlow().mapLegacyFlow()
        override suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest): ProviderSummary =
            mapLegacy { rpc.upsertCodexApiProvider(request) }
        override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary =
            mapLegacy { rpc.updateProvider(request) }
        override suspend fun deleteProvider(providerId: String): Boolean = mapLegacy { rpc.deleteProvider(providerId) }
        override suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult =
            mapLegacy { rpc.testProviderConnection(providerId) }
        override suspend fun getProviderCatalogs(): List<ProviderCatalogEntry> = mapLegacy { rpc.getProviderCatalogs() }
        override fun getProviderCatalogsFlow(): Flow<List<ProviderCatalogEntry>> = rpc.getProviderCatalogsFlow().mapLegacyFlow()
        override suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult =
            mapLegacy { rpc.refreshProviderModelCatalog(providerId) }
        override suspend fun getProviderAccountUsage(providerId: String): SettingsAccountUsageState =
            mapLegacy { rpc.getProviderAccountUsage(providerId) }
        override fun getProviderAccountUsageFlow(providerId: String): Flow<SettingsAccountUsageState> =
            rpc.getProviderAccountUsageFlow(providerId).mapLegacyFlow()
        override suspend fun refreshProviderAccountUsage(providerId: String): Unit =
            mapLegacy { rpc.refreshProviderAccountUsage(providerId) }
        override suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome =
            mapLegacy { rpc.consumeProviderUsageReset(providerId, creditId) }

        override suspend fun listAcpEnvironments(): List<AcpEnvironmentSummary> = mapLegacy { rpc.listAcpEnvironments() }
        override suspend fun listAcpClientConfigs(): List<AcpClientConfig> = mapLegacy { rpc.listAcpClientConfigs() }
        override suspend fun upsertAcpClientConfig(
            id: String?,
            name: String,
            environmentId: String,
            command: String,
            args: List<String>,
            defaults: Map<String, String>,
        ): AcpClientConfig = mapLegacy { rpc.upsertAcpClientConfig(id, name, environmentId, command, args, defaults) }
        override suspend fun deleteAcpClientConfig(id: String): Boolean = mapLegacy { rpc.deleteAcpClientConfig(id) }
        override suspend fun probeAcpClientConfigOptions(id: String, cwd: String?): AcpClientConfig =
            mapLegacy { rpc.probeAcpClientConfigOptions(id, cwd) }

        override suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted =
            error("OAuth attempts are not supported by legacy RpcServices test adapter.")
        override suspend fun getOAuthAttempt(ref: AttemptRef): OAuthAttemptState =
            error("OAuth attempts are not supported by legacy RpcServices test adapter.")
        override fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState> =
            error("OAuth attempts are not supported by legacy RpcServices test adapter.")
        override suspend fun releasePendingOAuthAttempt(ref: AttemptRef): Unit =
            error("OAuth attempts are not supported by legacy RpcServices test adapter.")
        override suspend fun cancelOAuthAttempt(ref: AttemptRef): Unit =
            error("OAuth attempts are not supported by legacy RpcServices test adapter.")
        override suspend fun reportFrontendError(message: String?): FrontendErrorAdmission = mapLegacy { rpc.reportFrontendError(message) }
        override suspend fun getMcpServers(): List<McpManagedServerState> = mapLegacy { rpc.getMcpServers() }
        override fun getMcpServersFlow(): Flow<List<McpManagedServerState>> = rpc.getMcpServersFlow().mapLegacyFlow()
        override suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean): McpManagedServerState =
            mapLegacy { rpc.setMcpServerEnabled(serverName, enabled) }
        override suspend fun reconnectMcpServer(serverName: String): Unit = mapLegacy { rpc.reconnectMcpServer(serverName) }
        override suspend fun logoutMcpServer(serverName: String): Unit = mapLegacy { rpc.logoutMcpServer(serverName) }
        override suspend fun getSessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry> =
            mapLegacy { rpc.getSessionCatalog(includeArchived) }
        override suspend fun getEnvironments(): List<EnvironmentDescriptor> = mapLegacy { rpc.getEnvironments() }
        override fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> = rpc.getEnvironmentsFlow().mapLegacyFlow()
        override suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean = mapLegacy { rpc.revokeEnvironment(environmentId) }
        override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor =
            mapLegacy { rpc.renameEnvironment(environmentId, displayName) }
        override suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest): io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand =
            mapLegacy { rpc.createEnvironmentConnectCommand(request) }
        override fun getSessionGroupsNonceFlow(): Flow<Long> = rpc.getSessionGroupsNonceFlow().mapLegacyFlow()
        override fun unifiedSessionCatalogNonce() = rpc.unifiedSessionCatalogNonce().mapLegacyFlow()
        override suspend fun listSessionGroupHeads() = mapLegacy { rpc.listSessionGroupHeads() }
        override suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery) = mapLegacy { rpc.listUnifiedSessionsInGroup(query) }
        override suspend fun listTaskSessions(query: UnifiedTasksQuery) = mapLegacy { rpc.listTaskSessions(query) }
        override suspend fun listSessionGroups(): List<SessionGroupSummary> = mapLegacy { rpc.listSessionGroups() }
        override fun getSessionGroupNonceFlow(cwd: String?, environmentId: String): Flow<Long> =
            rpc.getSessionGroupNonceFlow(cwd, environmentId).mapLegacyFlow()
        override suspend fun listSessionsInGroup(cwd: String?, includeArchived: Boolean, limit: Int?, environmentId: String): SessionGroupPage =
            mapLegacy { rpc.listSessionsInGroup(cwd, includeArchived, limit, environmentId) }
        override suspend fun isRootAgent(agentId: AgentId): Boolean = mapLegacy { rpc.isRootAgent(agentId) }
        override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult = mapLegacy { rpc.spawnSession(request) }
        override suspend fun queryAgentSql(sql: String): AgentSqlQueryResult = mapLegacy { rpc.queryAgentSql(sql) }
        override suspend fun getAgentSqlSchema(): AgentSqlSchemaResult = mapLegacy { rpc.getAgentSqlSchema() }
        override suspend fun createSchedule(agentId: AgentId, trigger: ScheduleTriggerSpec, description: String): ScheduleRecord =
            mapLegacy { rpc.createSchedule(agentId, trigger, description) }
        override suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord> = mapLegacy { rpc.listSchedules(agentId) }
        override suspend fun deleteSchedule(scheduleId: Long): Boolean = mapLegacy { rpc.deleteSchedule(scheduleId) }
        override suspend fun listAllSchedules() = mapLegacy { rpc.listAllSchedules() }
        override fun getSchedulesFlow() = rpc.getSchedulesFlow().mapLegacyFlow()
        override suspend fun updateSchedule(scheduleId: Long, trigger: ScheduleTriggerSpec?, description: String?) =
            mapLegacy { rpc.updateSchedule(scheduleId, trigger, description) }
        override suspend fun listMcpTools(): List<McpCatalogTool> = mapLegacy { rpc.listMcpTools() }
        override suspend fun callMcpTool(serverName: String, toolName: String, arguments: JsonObject): CallToolResult =
            mapLegacy { rpc.callMcpTool(serverName, toolName, arguments) }
        override suspend fun archiveSession(rootAgentId: AgentId): Unit = mapLegacy { rpc.archiveSession(rootAgentId) }
        override suspend fun unarchiveSession(rootAgentId: AgentId): Unit = mapLegacy { rpc.unarchiveSession(rootAgentId) }
        override suspend fun forkAgent(agentId: AgentId): AgentId = mapLegacy { rpc.forkAgent(agentId) }
        override suspend fun forkAgentHistory(agentId: AgentId, untilExclusive: Int, expectedCacheNonce: Long): AgentId =
            mapLegacy { rpc.forkAgentHistory(agentId, untilExclusive, expectedCacheNonce) }
        override suspend fun deleteSession(rootAgentId: AgentId): Boolean = mapLegacy { rpc.deleteSession(rootAgentId) }
        override suspend fun spawnEnvironmentTerminal(request: EnvironmentTerminalSpawnRequest): EnvironmentTerminalOutputResult =
            error("Environment terminals are not supported by legacy RpcServices test adapter.")
        override suspend fun listEnvironmentTerminals(environmentName: String?, agentId: AgentId?): List<EnvironmentTerminalSummary> =
            error("Environment terminals are not supported by legacy RpcServices test adapter.")
        override fun listEnvironmentTerminalsFlow(environmentName: String?, agentId: AgentId?): Flow<List<EnvironmentTerminalSummary>> =
            error("Environment terminals are not supported by legacy RpcServices test adapter.")
        override suspend fun getEnvironmentTerminalDetails(ref: EnvironmentTerminalRef): EnvironmentTerminalSummary =
            error("Environment terminals are not supported by legacy RpcServices test adapter.")
        override suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): StdoutSlice =
            error("Environment terminals are not supported by legacy RpcServices test adapter.")
        override fun followEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong): Flow<EnvironmentTerminalFollowChunk> =
            error("Environment terminals are not supported by legacy RpcServices test adapter.")
        override suspend fun writeEnvironmentTerminal(ref: EnvironmentTerminalRef, request: EnvironmentTerminalWriteRequest): EnvironmentTerminalOutputResult =
            error("Environment terminals are not supported by legacy RpcServices test adapter.")
        override fun awaitEvents(request: AwaitEventsRequest): Flow<AwaitEventsResult> =
            error("Event waits require the HTTP business service.")
        override suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef): Unit =
            error("Environment terminals are not supported by legacy RpcServices test adapter.")
    }
}

private fun AgentRuntimeRpc.asAgentBusiness(): AgentBusiness {
    val rpc = this
    return object : AgentBusiness {
        override suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult = mapLegacy { rpc.spawnSubagent(request) }
        override suspend fun completeAgent(agentId: AgentId, expectedInvocationId: String?): Unit =
            mapLegacy { rpc.completeAgent(agentId, expectedInvocationId) }
        override suspend fun keepAgentAlive(agentId: AgentId): Unit = mapLegacy { rpc.keepAgentAlive(agentId) }
        override suspend fun getCacheNonce(agentId: AgentId): Long = mapLegacy { rpc.getCacheNonce(agentId) }
        override fun getCacheNonceFlow(agentId: AgentId): Flow<Long> = rpc.getCacheNonceFlow(agentId).mapLegacyFlow()
        override suspend fun getLatestIndex(agentId: AgentId): Int = mapLegacy { rpc.getLatestIndex(agentId) }
        override fun getLatestIndexFlow(agentId: AgentId): Flow<Int> = rpc.getLatestIndexFlow(agentId).mapLegacyFlow()
        override suspend fun countCommitsIn(
            agentId: AgentId,
            cacheNonce: Long,
            fromInclusive: Int,
            toInclusive: Int,
            types: Set<AgentCommitType>,
        ): Int = mapLegacy { rpc.countCommitsIn(agentId, cacheNonce, fromInclusive, toInclusive, types) }
        override suspend fun getFirstCommitsIn(
            agentId: AgentId,
            cacheNonce: Long,
            fromInclusive: Int,
            toInclusive: Int,
            types: Set<AgentCommitType>,
            limit: Int,
        ): List<IndexedAgentCommit> = mapLegacy { rpc.getFirstCommitsIn(agentId, cacheNonce, fromInclusive, toInclusive, types, limit) }
        override suspend fun getLastCommitsIn(
            agentId: AgentId,
            cacheNonce: Long,
            fromInclusive: Int,
            toInclusive: Int,
            types: Set<AgentCommitType>,
            limit: Int,
        ): List<IndexedAgentCommit> = mapLegacy { rpc.getLastCommitsIn(agentId, cacheNonce, fromInclusive, toInclusive, types, limit) }
        override suspend fun summarizeWorkIntervals(
            agentId: AgentId,
            cacheNonce: Long,
            ranges: List<WorkIntervalRange>,
        ): List<WorkIntervalSummary> = mapLegacy { rpc.summarizeWorkIntervals(agentId, cacheNonce, ranges) }
        override suspend fun compareAndSetSettings(agentId: AgentId, expect: KodexAgentSettings, update: KodexAgentSettings): Boolean =
            mapLegacy { rpc.compareAndSetSettings(agentId, expect, update) }
        override suspend fun reconfigureAgentExecution(
            agentId: AgentId,
            request: ReconfigureAgentExecutionRequest,
        ): ReconfigureAgentExecutionResult = mapLegacy { rpc.reconfigureAgentExecution(agentId, request) }
        override suspend fun renameSession(agentId: AgentId, name: String): Unit =
            mapLegacy { rpc.renameSession(agentId, name) }
        override suspend fun getAcpConfigOptions(agentId: AgentId): List<AcpConfigOption> =
            mapLegacy { rpc.getAcpConfigOptions(agentId) }
        override fun getAcpConfigOptionsFlow(agentId: AgentId): Flow<List<AcpConfigOption>> =
            rpc.getAcpConfigOptionsFlow(agentId).mapLegacyFlow()
        override suspend fun setAcpConfigOption(agentId: AgentId, configId: String, value: String): List<AcpConfigOption> =
            mapLegacy { rpc.setAcpConfigOption(agentId, configId, value) }
        override suspend fun getState(agentId: AgentId): AgentStateSnapshot =
            error("AgentStateSnapshot is not supported by legacy RpcServices test adapter.")
        override fun getStateFlow(agentId: AgentId): Flow<AgentStateSnapshot> =
            error("AgentStateSnapshot flow is not supported by legacy RpcServices test adapter.")
        override fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt): Flow<String> =
            error("followText is not supported by legacy RpcServices test adapter.")
        override suspend fun submit(agentId: AgentId, content: List<ContentItem>, expectedInvocationId: String?): Unit =
            mapLegacy { rpc.submit(agentId, content, expectedInvocationId) }
        override suspend fun submitAskUserAnswer(agentId: AgentId, askId: AskId, response: RequestUserInputResponse): Unit =
            mapLegacy { rpc.submitAskUserAnswer(agentId, askId, response) }
        override suspend fun getPendingSteer(agentId: AgentId): List<AgentCommit.Steerable> = mapLegacy { rpc.getPendingSteer(agentId) }
        override fun getPendingSteerFlow(agentId: AgentId): Flow<List<AgentCommit.Steerable>> = rpc.getPendingSteerFlow(agentId).mapLegacyFlow()
        override suspend fun createAskUser(
            agentId: AgentId,
            arguments: RequestUserInputArgs,
            deliveryMode: AskUserDeliveryMode,
        ): AskUserEntry = mapLegacy { rpc.createAskUser(agentId, arguments, deliveryMode) }
        override suspend fun awaitAskUserAnswer(agentId: AgentId, askId: AskId): RequestUserInputResponse =
            mapLegacy { rpc.awaitAskUserAnswer(agentId, askId) }
        override suspend fun runWebSearch(agentId: AgentId, commands: SearchCommands): SearchResponse =
            mapLegacy { rpc.runWebSearch(agentId, commands) }
        override suspend fun generateImage(agentId: AgentId, arguments: ImageGenToolArguments): GeneratedImagePayload =
            mapLegacy { rpc.generateImage(agentId, arguments) }
        override suspend fun resume(agentId: AgentId): Unit = mapLegacy { rpc.resume(agentId) }
        override suspend fun requestResume(agentId: AgentId): Boolean = mapLegacy { rpc.requestResume(agentId) }
        override suspend fun forcedCompact(agentId: AgentId): Int = mapLegacy { rpc.forcedCompact(agentId) }
        override suspend fun clearPending(agentId: AgentId): Int = mapLegacy { rpc.clearPending(agentId) }
        override suspend fun revertHistory(agentId: AgentId, untilExclusive: Int, expectedCacheNonce: Long): Unit =
            mapLegacy { rpc.revertHistory(agentId, untilExclusive, expectedCacheNonce) }
        override suspend fun getRunningTurn(agentId: AgentId): Boolean = mapLegacy { rpc.getRunningTurn(agentId) }
        override fun getRunningTurnFlow(agentId: AgentId): Flow<Boolean> = rpc.getRunningTurnFlow(agentId).mapLegacyFlow()
        override suspend fun cancelRunningTurn(agentId: AgentId): Unit = mapLegacy { rpc.cancelRunningTurn(agentId) }
        override suspend fun submitControl(
            agentId: AgentId,
            command: io.github.stream29.kodex.agentturn.contract.TurnControl,
            expectedInvocationId: String?,
        ): io.github.stream29.kodex.agentturn.contract.ControlAdmission =
            mapLegacy { rpc.submitControl(agentId, command, expectedInvocationId) }
        override fun observeControls(agentId: AgentId): Flow<io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot> =
            rpc.observeControls(agentId).mapLegacyFlow()
        override suspend fun getControlResult(
            agentId: AgentId,
            commandId: String,
        ): io.github.stream29.kodex.agentturn.contract.ControlResult? =
            mapLegacy { rpc.getControlResult(agentId, commandId) }
        override suspend fun getControlLease(agentId: AgentId): io.github.stream29.kodex.rpc.models.AgentControlLease? =
            mapLegacy { rpc.getControlLease(agentId) }
        override fun observeControlLease(agentId: AgentId): Flow<io.github.stream29.kodex.rpc.models.AgentControlLease?> =
            rpc.observeControlLease(agentId).mapLegacyFlow()
        override suspend fun stopTurn(
            agentId: AgentId,
            expectedLeaseId: io.github.stream29.kodex.agentturn.contract.TurnLeaseId?,
        ): io.github.stream29.kodex.rpc.models.AgentControlStopResult =
            mapLegacy { rpc.stopTurn(agentId, expectedLeaseId) }
    }
}

private suspend inline fun <T> mapLegacy(block: () -> T): T = try {
    block()
} catch (failure: Throwable) {
    throw failure.toTestBusinessCallExceptionOrSelf()
}

private fun <T> Flow<T>.mapLegacyFlow(): Flow<T> = catch { throw it.toTestBusinessCallExceptionOrSelf() }

private fun Throwable.toTestBusinessCallExceptionOrSelf(): Throwable {
    val (code, effect) = when (this) {
        is AgentNotFound -> BusinessErrorCode.AGENT_NOT_FOUND to BusinessEffect.NotApplied
        is AgentNotActive, is SessionNotActive -> BusinessErrorCode.AGENT_NOT_ACTIVE to BusinessEffect.NotApplied
        is SessionNotFound -> BusinessErrorCode.SESSION_NOT_FOUND to BusinessEffect.NotApplied
        is AgentCompleted -> BusinessErrorCode.AGENT_COMPLETED to BusinessEffect.NotApplied
        is SessionHasRunningSubagents -> BusinessErrorCode.SESSION_HAS_RUNNING_SUBAGENTS to BusinessEffect.NotApplied
        is AskAnswerRejected -> (if (alreadyAnswered) BusinessErrorCode.ASK_ALREADY_ANSWERED else BusinessErrorCode.ASK_NOT_FOUND) to BusinessEffect.NotApplied
        is CacheNonceMismatch -> BusinessErrorCode.CACHE_NONCE_MISMATCH to BusinessEffect.NotApplied
        is SubagentCompletionNoticeFailed -> BusinessErrorCode.SUBAGENT_NOTICE_FAILED to BusinessEffect.Partial
        is BackendLocalCredentialRequired -> BusinessErrorCode.SQL_REQUIRES_OPERATOR_BEARER to BusinessEffect.NotApplied
        else -> return this
    }
    return BusinessCallException(BusinessCallFailure.Reported(BusinessError(code, "test-request-id", effect)))
}
