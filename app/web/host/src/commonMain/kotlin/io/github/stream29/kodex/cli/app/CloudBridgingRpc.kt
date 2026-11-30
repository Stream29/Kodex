@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.cli.settings.KodexAuthSource
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpCodexImportCandidate
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.local.FrontendRpcConnection
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.ContextPathQuery
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.FrontendErrorAdmission
import io.github.stream29.kodex.rpc.models.GeneratedImageArtifact
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.OAuthLoginEvent
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.ShellSessionState
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.io.files.Path
import kotlinx.rpc.withService
import kotlinx.serialization.json.JsonObject
import kotlin.time.Instant

/**
 * Local loopback `GlobalRpc` proxy that delegates every call across the main-process
 * [FrontendRpcConnection] to the Cloud Backend.
 *
 * Reads, subscriptions, and CAS operations use `connection.withService<GlobalRpc>()` so streams
 * resubscribe seamlessly across upstream reconnections; one-shot and non-idempotent side-effecting
 * operations use `connection.bindOperation().withService<GlobalRpc>()` so disconnects fail cleanly
 * without blind replay.
 */
internal class CloudBridgingGlobalRpc(
    private val connection: FrontendRpcConnection,
) : GlobalRpc {
    private val service: GlobalRpc = connection.withService<GlobalRpc>()
    private fun oneShot(): GlobalRpc = connection.bindOperation().withService<GlobalRpc>()

    override suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult =
        service.validateDirectory(query)

    override suspend fun listDirectories(query: DirectoryQuery): DirectoryListResult =
        service.listDirectories(query)

    override suspend fun evaluateContextPaths(query: ContextPathQuery): ContextPathEvaluation =
        service.evaluateContextPaths(query)

    override suspend fun getFrontendSettings(): CliFrontendSettings =
        service.getFrontendSettings()

    override fun getFrontendSettingsFlow(): Flow<CliFrontendSettings> =
        service.getFrontendSettingsFlow()

    override suspend fun compareAndSetFrontendSettings(
        expect: CliFrontendSettings,
        update: CliFrontendSettings,
    ): Boolean = service.compareAndSetFrontendSettings(expect, update)

    override suspend fun getSettings(): BackendSettings =
        service.getSettings()

    override fun getSettingsFlow(): Flow<BackendSettings> =
        service.getSettingsFlow()

    override suspend fun compareAndSetSettings(
        expect: BackendSettings,
        update: BackendSettings,
    ): Boolean = service.compareAndSetSettings(expect, update)

    override suspend fun getModels(): List<ModelInfo> =
        service.getModels()

    override fun getModelsFlow(): Flow<List<ModelInfo>> =
        service.getModelsFlow()

    override suspend fun getAuthentication(): SettingsAuthenticationState =
        service.getAuthentication()

    override fun getAuthenticationFlow(): Flow<SettingsAuthenticationState> =
        service.getAuthenticationFlow()

    override suspend fun getAccountUsage(): SettingsAccountUsageState =
        service.getAccountUsage()

    override fun getAccountUsageFlow(): Flow<SettingsAccountUsageState> =
        service.getAccountUsageFlow()

    override suspend fun refreshAccountUsage() {
        service.refreshAccountUsage()
    }

    override suspend fun consumeUsageReset(creditId: String): CodexRateLimitResetOutcome =
        oneShot().consumeUsageReset(creditId)

    override fun startOAuthLogin(target: OAuthTarget): Flow<OAuthLoginEvent> = flow {
        emitAll(oneShot().startOAuthLogin(target))
    }

    override suspend fun reportFrontendError(message: String?): FrontendErrorAdmission =
        oneShot().reportFrontendError(message)

    override suspend fun cancelOAuthLogin(attemptId: Long) {
        service.cancelOAuthLogin(attemptId)
    }

    override suspend fun removeAuthentication(source: KodexAuthSource) {
        oneShot().removeAuthentication(source)
    }

    override suspend fun getMcpServers(): List<McpManagedServerState> =
        service.getMcpServers()

    override fun getMcpServersFlow(): Flow<List<McpManagedServerState>> =
        service.getMcpServersFlow()

    override suspend fun reconnectMcpServer(serverName: String) {
        oneShot().reconnectMcpServer(serverName)
    }

    override suspend fun logoutMcpServer(serverName: String) {
        oneShot().logoutMcpServer(serverName)
    }

    override suspend fun getCodexMcpSettings(): List<McpCodexImportCandidate> =
        service.getCodexMcpSettings()

    override suspend fun getEnvironments(): List<EnvironmentDescriptor> =
        service.getEnvironments()

    override fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> =
        service.getEnvironmentsFlow()

    override suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean =
        oneShot().revokeEnvironment(environmentId)

    override suspend fun getSessionEnvironmentId(rootAgentId: AgentId): String =
        service.getSessionEnvironmentId(rootAgentId)

    override suspend fun getSessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry> =
        service.getSessionCatalog(includeArchived)

    override fun getSessionGroupsNonceFlow(): Flow<Long> =
        service.getSessionGroupsNonceFlow()

    override suspend fun listSessionGroups(): List<SessionGroupSummary> =
        service.listSessionGroups()

    override fun getSessionGroupNonceFlow(cwd: String?, environmentId: String): Flow<Long> =
        service.getSessionGroupNonceFlow(cwd, environmentId)

    override suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String,
    ): SessionGroupPage = service.listSessionsInGroup(cwd, includeArchived, limit, environmentId)

    override suspend fun isRootAgent(agentId: AgentId): Boolean =
        service.isRootAgent(agentId)

    override suspend fun createSession(cwd: Path, environmentId: String): AgentId =
        oneShot().createSession(cwd, environmentId)

    override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult =
        oneShot().spawnSession(request)

    override suspend fun queryAgentSql(sql: String): AgentSqlQueryResult =
        service.queryAgentSql(sql)

    override suspend fun getAgentSqlSchema(): AgentSqlSchemaResult =
        service.getAgentSqlSchema()

    override suspend fun createSchedule(
        agentId: AgentId,
        triggerAt: Instant,
        cron: String?,
        description: String,
    ): ScheduleRecord = oneShot().createSchedule(agentId, triggerAt, cron, description)

    override suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord> =
        service.listSchedules(agentId)

    override suspend fun deleteSchedule(scheduleId: Long): Boolean =
        oneShot().deleteSchedule(scheduleId)

    override suspend fun listMcpTools(): List<McpCatalogTool> =
        service.listMcpTools()

    override suspend fun callMcpTool(
        serverName: String,
        toolName: String,
        arguments: JsonObject,
    ): CallToolResult = oneShot().callMcpTool(serverName, toolName, arguments)

    override suspend fun archiveSession(rootAgentId: AgentId) {
        service.archiveSession(rootAgentId)
    }

    override suspend fun unarchiveSession(rootAgentId: AgentId) {
        service.unarchiveSession(rootAgentId)
    }

    override suspend fun forkAgent(agentId: AgentId): AgentId =
        oneShot().forkAgent(agentId)

    override suspend fun forkAgentHistory(
        agentId: AgentId,
        untilExclusive: Int,
        expectedCacheNonce: Long,
    ): AgentId = oneShot().forkAgentHistory(agentId, untilExclusive, expectedCacheNonce)

    override suspend fun deleteSession(rootAgentId: AgentId): Boolean =
        oneShot().deleteSession(rootAgentId)
}

/**
 * Local loopback `AgentRuntimeRpc` proxy delegating reads/subscriptions/CAS over
 * `connection.withService<AgentRuntimeRpc>()` and one-shot/non-idempotent/peer-bound operations
 * over `connection.bindOperation().withService<AgentRuntimeRpc>()`.
 */
internal class CloudBridgingAgentRuntimeRpc(
    private val connection: FrontendRpcConnection,
) : AgentRuntimeRpc {
    private val service: AgentRuntimeRpc = connection.withService<AgentRuntimeRpc>()
    private fun oneShot(): AgentRuntimeRpc = connection.bindOperation().withService<AgentRuntimeRpc>()

    override suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult =
        oneShot().spawnSubagent(request)

    override suspend fun completeAgent(agentId: AgentId, expectedInvocationId: String?) {
        oneShot().completeAgent(agentId, expectedInvocationId)
    }

    override suspend fun keepAgentAlive(agentId: AgentId) {
        service.keepAgentAlive(agentId)
    }

    override suspend fun getCacheNonce(agentId: AgentId): Long =
        service.getCacheNonce(agentId)

    override fun getCacheNonceFlow(agentId: AgentId): Flow<Long> =
        service.getCacheNonceFlow(agentId)

    override suspend fun getLatestIndex(agentId: AgentId): Int =
        service.getLatestIndex(agentId)

    override fun getLatestIndexFlow(agentId: AgentId): Flow<Int> =
        service.getLatestIndexFlow(agentId)

    override suspend fun countCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
    ): Int = service.countCommitsIn(agentId, cacheNonce, fromInclusive, toInclusive, types)

    override suspend fun getFirstCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> = service.getFirstCommitsIn(agentId, cacheNonce, fromInclusive, toInclusive, types, limit)

    override suspend fun getLastCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> = service.getLastCommitsIn(agentId, cacheNonce, fromInclusive, toInclusive, types, limit)

    override suspend fun compareAndSetSettings(
        agentId: AgentId,
        expect: KodexAgentSettings,
        update: KodexAgentSettings,
    ): Boolean = service.compareAndSetSettings(agentId, expect, update)

    override suspend fun getState(agentId: AgentId): AgentStateValue =
        service.getState(agentId)

    override fun getStateFlow(agentId: AgentId): Flow<AgentStateValue> =
        service.getStateFlow(agentId)

    override fun currentFlow(agentId: AgentId, nonce: Long): Flow<ResponsesStreamEvent> = flow {
        emitAll(oneShot().currentFlow(agentId, nonce))
    }

    override suspend fun submit(
        agentId: AgentId,
        content: List<ContentItem>,
        expectedInvocationId: String?,
    ) {
        oneShot().submit(agentId, content, expectedInvocationId)
    }

    override suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
    ) {
        oneShot().submitAskUserAnswer(agentId, askId, response)
    }

    override suspend fun getPendingSteer(agentId: AgentId): List<AgentCommit.Steerable> =
        service.getPendingSteer(agentId)

    override fun getPendingSteerFlow(agentId: AgentId): Flow<List<AgentCommit.Steerable>> =
        service.getPendingSteerFlow(agentId)

    override suspend fun createAskUser(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
    ): AskUserEntry = oneShot().createAskUser(agentId, arguments)

    override suspend fun runWebSearch(
        agentId: AgentId,
        commands: SearchCommands,
    ): SearchResponse = oneShot().runWebSearch(agentId, commands)

    override suspend fun generateImage(
        agentId: AgentId,
        arguments: ImageGenToolArguments,
    ): GeneratedImageArtifact = oneShot().generateImage(agentId, arguments)

    override suspend fun resume(agentId: AgentId) {
        oneShot().resume(agentId)
    }

    override suspend fun requestResume(agentId: AgentId): Boolean =
        oneShot().requestResume(agentId)

    override suspend fun forcedCompact(agentId: AgentId): Int =
        oneShot().forcedCompact(agentId)

    override suspend fun clearPending(agentId: AgentId): Int =
        oneShot().clearPending(agentId)

    override suspend fun revertHistory(
        agentId: AgentId,
        untilExclusive: Int,
        expectedCacheNonce: Long,
    ) {
        oneShot().revertHistory(agentId, untilExclusive, expectedCacheNonce)
    }

    override suspend fun getShellSessions(agentId: AgentId): Map<Int, ShellSessionState> =
        service.getShellSessions(agentId)

    override fun getShellSessionsFlow(agentId: AgentId): Flow<Map<Int, ShellSessionState>> =
        service.getShellSessionsFlow(agentId)

    override suspend fun readShellSessionOutput(
        agentId: AgentId,
        shellSessionId: Int,
        offset: ULong,
        limit: UInt,
        expectedRegistrationNonce: String?,
    ): StdoutSlice = service.readShellSessionOutput(agentId, shellSessionId, offset, limit, expectedRegistrationNonce)

    override suspend fun writeShellSessionStdin(
        agentId: AgentId,
        shellSessionId: Int,
        chars: String,
        closeInput: Boolean,
    ) {
        oneShot().writeShellSessionStdin(agentId, shellSessionId, chars, closeInput)
    }

    override suspend fun closeShellSession(
        agentId: AgentId,
        shellSessionId: Int,
        expectedRegistrationNonce: String?,
    ) {
        oneShot().closeShellSession(agentId, shellSessionId, expectedRegistrationNonce)
    }

    override suspend fun getRunningTurn(agentId: AgentId): Boolean =
        service.getRunningTurn(agentId)

    override fun getRunningTurnFlow(agentId: AgentId): Flow<Boolean> =
        service.getRunningTurnFlow(agentId)

    override suspend fun cancelRunningTurn(agentId: AgentId) {
        oneShot().cancelRunningTurn(agentId)
    }
}
