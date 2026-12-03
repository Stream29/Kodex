@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentschedule.contract.nextCronTriggerAt
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.cli.settings.KodexAuthSource
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentId
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpCodexImportCandidate
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Complete frozen GlobalRpc, delegating to the same owned backend graph. */
internal class BackendGlobalRpc(
    private val scope: CoroutineScope,
    private val settings: BackendGlobalState,
    private val account: BackendAccountState,
    private val effects: BackendFrontendEffects,
    private val sessions: BackendSessionManagement,
    private val persistence: BackendPersistence,
    private val home: Path? = null,
    private val clock: Clock = Clock.System,
) : GlobalRpc {
    private val operations: CoroutineScope = scope.supervisorChildScope()
    private val paths by lazy {
        val roots = settings.contextSettings.value
        BackendPathProvider(
            SystemCoroutineFileSystem,
            userHomeDirectory(),
            roots.agentsHome,
            roots.kodexHome,
            roots.codexHome,
        )
    }

    private fun ensureAdmission() {
        scope.ensureActive()
        persistence.ensureAdmission()
    }

    private inline fun <T> observation(read: () -> T): T {
        ensureAdmission()
        return read()
    }

    private suspend fun <T> inBackend(block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        ensureAdmission()
        return operations.async {
            ensureAdmission()
            block()
        }.await()
    }

    override suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult {
        ensureAdmission()
        val envId = query.environmentId?.trim()?.takeIf(String::isNotEmpty)
        if (envId != null) {
            persistence.validateEnvironmentDirectory(envId, query)?.let { return it }
        }
        return paths.validateDirectory(query)
    }

    override suspend fun listDirectories(query: DirectoryQuery): DirectoryListResult {
        ensureAdmission()
        val envId = query.environmentId?.trim()?.takeIf(String::isNotEmpty)
        if (envId != null) {
            persistence.listEnvironmentDirectories(envId, query)?.let { return it }
        }
        return paths.listDirectories(query)
    }

    override suspend fun evaluateContextPaths(query: ContextPathQuery): ContextPathEvaluation {
        ensureAdmission()
        return paths.evaluateContextPaths(query)
    }

    override suspend fun getSettings(): BackendSettings = observation { settings.settings.value }
    override suspend fun getFrontendSettings(): CliFrontendSettings = observation { settings.unified.current.frontend }
    override fun getFrontendSettingsFlow(): Flow<CliFrontendSettings> = observation { settings.unified.frontendSettings }
    override suspend fun compareAndSetFrontendSettings(
        expect: CliFrontendSettings,
        update: CliFrontendSettings,
    ): Boolean = inBackend { settings.compareAndSetFrontendSettings(expect, update) }

    override fun getSettingsFlow(): Flow<BackendSettings> = observation { settings.settings }
    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean =
        inBackend { settings.compareAndSetSettings(expect, update) }

    override suspend fun getModels(): List<ModelInfo> = observation { settings.models.value }
    override fun getModelsFlow(): Flow<List<ModelInfo>> = observation { settings.models }
    override suspend fun getAuthentication(): SettingsAuthenticationState = observation { account.authentication.value }
    override fun getAuthenticationFlow(): Flow<SettingsAuthenticationState> = observation { account.authentication }
    override suspend fun getAccountUsage(): SettingsAccountUsageState = observation { account.accountUsage.value }
    override fun getAccountUsageFlow(): Flow<SettingsAccountUsageState> = observation { account.accountUsage }
    override suspend fun refreshAccountUsage(): Unit = inBackend { account.refreshAccountUsage() }
    override suspend fun consumeUsageReset(creditId: String): CodexRateLimitResetOutcome =
        inBackend { account.consumeUsageReset(creditId) }

    override fun startOAuthLogin(target: OAuthTarget): Flow<OAuthLoginEvent> = flow {
        ensureAdmission()
        emitAll(effects.startOAuth(target))
    }

    override suspend fun reportFrontendError(message: String?): FrontendErrorAdmission =
        inBackend { effects.reportFrontendError(message) }

    override suspend fun cancelOAuthLogin(attemptId: Long): Unit =
        inBackend { effects.cancelOAuth(attemptId) }

    override suspend fun removeAuthentication(source: KodexAuthSource): Unit =
        inBackend { effects.removeAuthentication(source) }

    override suspend fun getMcpServers(): List<McpManagedServerState> = observation { settings.projectedMcpServers() }
    override fun getMcpServersFlow(): Flow<List<McpManagedServerState>> = observation { settings.projectedMcpServersFlow }
    override suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean): McpManagedServerState =
        inBackend { settings.setMcpServerEnabled(serverName, enabled) }
    override suspend fun reconnectMcpServer(serverName: String): Unit =
        inBackend { settings.reconnectMcpServer(serverName) }

    override suspend fun logoutMcpServer(serverName: String): Unit =
        inBackend { effects.logoutMcp(serverName) }

    override suspend fun getCodexMcpSettings(): List<McpCodexImportCandidate> =
        inBackend { settings.getCodexMcpSettings() }

    override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
        ensureAdmission()
        return persistence.getEnvironments()
    }

    override fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> = flow {
        ensureAdmission()
        emitAll(persistence.getEnvironmentsFlow())
    }

    override suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean = inBackend {
        if (environmentId == BuiltInLocalEnvironmentId || environmentId.value.trim() == BuiltInLocalEnvironmentIdValue) {
            false
        } else {
            persistence.revokeEnvironment(environmentId)
        }
    }

    override suspend fun getSessionEnvironmentId(rootAgentId: AgentId): String =
        sessions.getSessionEnvironmentId(rootAgentId)

    override suspend fun getSessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry> =
        sessions.getSessionCatalog(includeArchived)

    override fun getSessionGroupsNonceFlow(): Flow<Long> = flow {
        ensureAdmission()
        emitAll(persistence.sessionGroupsNonce)
    }

    override suspend fun listSessionGroups(): List<SessionGroupSummary> {
        ensureAdmission()
        return persistence.listSessionGroups().map {
            SessionGroupSummary(
                cwd = it.cwd,
                latestUpdatedAt = it.latestUpdatedAt,
                hasRunning = it.hasRunning,
                hasUnarchived = it.hasUnarchived,
                environmentId = it.environmentId,
            )
        }
    }

    override fun getSessionGroupNonceFlow(cwd: String?, environmentId: String): Flow<Long> = flow {
        ensureAdmission()
        val normalizedEnv = environmentId.trim().ifEmpty { BuiltInLocalEnvironmentIdValue }
        emitAll(persistence.sessionGroupNonce(cwd, normalizedEnv))
    }

    override suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String,
    ): SessionGroupPage {
        ensureAdmission()
        val normalizedEnv = environmentId.trim().ifEmpty { BuiltInLocalEnvironmentIdValue }
        val page = persistence.listSessionsInGroup(cwd, includeArchived, limit, normalizedEnv)
        return SessionGroupPage(
            cwd = cwd,
            entries = page.entries.map { it.toCatalogEntry() },
            hiddenCount = page.hiddenCount,
            environmentId = normalizedEnv,
        )
    }

    override suspend fun createSession(cwd: String, environmentId: String): AgentId =
        sessions.createSession(cwd, environmentId)

    override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult =
        sessions.spawnSession(request) { settings.models.value }

    override suspend fun queryAgentSql(sql: String): AgentSqlQueryResult {
        ensureAdmission()
        // Unlike accepted writes, this read is owned by the calling RPC job.
        return checkNotNull(persistence.agentSql) { "Agent SQL is not configured on BackendPersistence." }.query(sql)
    }

    override suspend fun getAgentSqlSchema(): AgentSqlSchemaResult {
        ensureAdmission()
        return checkNotNull(persistence.agentSql) { "Agent SQL is not configured on BackendPersistence." }.schema()
    }

    override suspend fun createSchedule(
        agentId: AgentId,
        trigger: ScheduleTriggerSpec,
        description: String,
    ): ScheduleRecord = inBackend {
        sessions.withPersistedAgent(agentId) {
            val now = clock.now()
            val (triggerAt, cron) = when (trigger) {
                is ScheduleTriggerSpec.At -> trigger.triggerAt to null
                is ScheduleTriggerSpec.DelaySeconds -> (now + trigger.seconds.seconds) to null
                is ScheduleTriggerSpec.Cron -> nextCronTriggerAt(trigger.expression, now) to trigger.expression
            }
            persistence.scheduleRepository.create(
                agentId = agentId,
                triggerAt = triggerAt,
                cron = cron,
                description = description,
                createdAt = now,
            )
        }
    }

    override suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord> = inBackend {
        persistence.scheduleRepository.list(agentId)
    }

    override suspend fun deleteSchedule(scheduleId: Long): Boolean = inBackend {
        persistence.scheduleRepository.delete(scheduleId)
    }

    override suspend fun listMcpTools(): List<McpCatalogTool> = observation {
        settings.mcpService.clients.value
            .entries
            .sortedBy { it.key }
            .flatMap { (_, client) ->
                client.listTools().map { tool ->
                    McpCatalogTool(
                        serverName = tool.serverName,
                        serverInstructions = tool.serverInstructions,
                        toolName = tool.toolName,
                        description = tool.description,
                        inputSchema = tool.inputSchema,
                        outputSchema = tool.outputSchema,
                    )
                }
            }
    }

    override suspend fun callMcpTool(
        serverName: String,
        toolName: String,
        arguments: JsonObject,
    ): CallToolResult = inBackend {
        val client = settings.mcpService.clients.value[serverName]
            ?: throw IllegalArgumentException("MCP server '$serverName' is not enabled or does not exist.")
        val tool = client.listTools().firstOrNull { it.toolName == toolName }
            ?: throw IllegalArgumentException("MCP server '$serverName' has no tool named '$toolName'.")
        val raw = tool.call(arguments)
        raw.validateImagePayloadBudget()
        raw
    }

    override suspend fun isRootAgent(agentId: AgentId): Boolean = sessions.isRootAgent(agentId)
    override suspend fun archiveSession(rootAgentId: AgentId): Unit = sessions.archiveSession(rootAgentId)
    override suspend fun unarchiveSession(rootAgentId: AgentId): Unit = sessions.unarchiveSession(rootAgentId)
    override suspend fun forkAgent(agentId: AgentId): AgentId = sessions.forkAgent(agentId)
    override suspend fun forkAgentHistory(
        agentId: AgentId,
        untilExclusive: Int,
        expectedCacheNonce: Long,
    ): AgentId = sessions.forkAgentHistory(agentId, untilExclusive, expectedCacheNonce)

    override suspend fun deleteSession(rootAgentId: AgentId): Boolean = sessions.deleteSession(rootAgentId)
}

internal fun KodexSessionEntry.toCatalogEntry(): SessionCatalogEntry = SessionCatalogEntry(
    rootAgentId = rootAgentId,
    name = name,
    createdAt = createdAt,
    updatedAt = lastActivityAt,
    archived = archived,
    running = running,
    isActive = isActive,
    environmentId = environmentId,
)

private fun CallToolResult.validateImagePayloadBudget() {
    for (block in content) {
        val obj = block as? JsonObject ?: continue
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
        if (type != "image") continue
        val rawData = (obj["data"] as? JsonPrimitive)?.contentOrNull ?: continue
        require(rawData.length <= MaxMediaPayloadBytes) {
            "MCP tool image encoded payload (${rawData.length} bytes) exceeds 10 MiB limit ($MaxMediaPayloadBytes bytes)."
        }
    }
}
