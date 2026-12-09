@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentschedule.contract.nextCronTriggerAt
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.io.files.Path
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
    private val client: OpenAiClient,
    private val home: Path? = null,
    private val clock: Clock = Clock.System,
) : GlobalRpc, GlobalProviderTools {
    // Cloud access operations belong to the authenticated transport, not the backend business graph.
    override suspend fun listDeviceTokens(): List<AccessDeviceToken> = cloudAccessUnavailable()
    override suspend fun createDeviceToken(request: CreateAccessDeviceToken): IssuedAccessDeviceToken = cloudAccessUnavailable()
    override suspend fun revokeDeviceToken(id: String): Boolean = cloudAccessUnavailable()
    override suspend fun createEnvironmentConnectCommand(
        request: EnvironmentConnectRequest,
    ): EnvironmentConnectCommand = cloudAccessUnavailable()
    override suspend fun listPasskeys(): List<AccessPasskey> = cloudAccessUnavailable()
    override suspend fun deletePasskey(id: String): Boolean = cloudAccessUnavailable()
    override suspend fun changeAccessPassword(request: ChangeAccessPassword): AccessPasswordChangeResult = cloudAccessUnavailable()
    override suspend fun logoutAllBrowserSessions(): Unit = cloudAccessUnavailable()

    private val operations: CoroutineScope = scope.supervisorChildScope()
    private val contextPaths by lazy {
        val roots = settings.contextSettings.value
        BackendContextPathEvaluator(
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

    private suspend fun <T> inBackend(cancelWithCaller: Boolean = false, block: suspend () -> T): T {
        currentCoroutineContext().ensureActive()
        ensureAdmission()
        val operation = operations.async {
            ensureAdmission()
            block()
        }
        try {
            return operation.await()
        } finally {
            if (cancelWithCaller) operation.cancel()
        }
    }

    override suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult {
        ensureAdmission()
        val envId = query.environmentId?.trim()?.takeIf(String::isNotEmpty)
            ?: return DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentRequired)
        return persistence.validateEnvironmentDirectory(envId, query)
            ?: DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
    }

    override suspend fun listDirectories(query: DirectoryQuery): DirectoryListResult {
        ensureAdmission()
        val envId = query.environmentId?.trim()?.takeIf(String::isNotEmpty)
            ?: return DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentRequired)
        return persistence.listEnvironmentDirectories(envId, query)
            ?: DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
    }

    override suspend fun evaluateContextPaths(query: ContextPathQuery): ContextPathEvaluation {
        ensureAdmission()
        return contextPaths.evaluate(query)
    }

    override suspend fun getSettings(): BackendSettings = observation { settings.settings.value }

    override suspend fun runGlobalWebSearch(commands: SearchCommands): SearchResponse = inBackend {
        val target = account.providerStore.resolveWebSearchTarget()
            ?: throw globalRejection(
                BusinessErrorCode.UNAVAILABLE,
                "No Web Search provider is configured in Settings > Providers > Tool routing.",
            )
        client.searchForCli(
            commands = commands,
            sessionId = "global",
            model = DefaultWebSearchModel,
            target = target,
        )
    }

    override suspend fun generateGlobalImage(arguments: ImageGenToolArguments): GeneratedImagePayload = inBackend {
        val (target, imageModel) = account.providerStore.resolveImageTarget()
            ?: throw globalRejection(
                BusinessErrorCode.UNAVAILABLE,
                "No Image Generation provider is configured in Settings > Providers > Tool routing.",
            )
        client.generateImageForCli(
            arguments = arguments,
            imageModel = imageModel,
            target = target,
        )
    }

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
    override suspend fun getModelCatalogStatus(): ModelCatalogStatus = observation { settings.modelCatalogStatus() }
    override suspend fun refreshModelCatalog(): ModelCatalogRefreshResult = inBackend { settings.refreshModelCatalog() }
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

    override suspend fun removeAuthentication(credentialId: String): Unit =
        inBackend { effects.removeAuthentication(credentialId) }

    override suspend fun listOpenAiCredentials(): List<CloudOpenAiCredentialSummary> =
        observation { account.openAiCredentials.value }

    override fun getOpenAiCredentialsFlow(): Flow<List<CloudOpenAiCredentialSummary>> =
        observation { account.openAiCredentials }

    override suspend fun renameOpenAiCredential(id: String, label: String): CloudOpenAiCredentialSummary =
        inBackend { account.renameOpenAiCredential(id, label) }

    // --- Providers Registry, Per-Provider Catalogs & Usage ---

    override suspend fun listProviders(): List<ProviderSummary> = observation { account.providers.value }
    override fun getProvidersFlow(): Flow<List<ProviderSummary>> = observation { account.providers }
    override suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest): ProviderSummary =
        inBackend { account.upsertCodexApiProvider(request) }
    override suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary =
        inBackend { account.updateProvider(request) }
    override suspend fun deleteProvider(providerId: String): Boolean =
        inBackend { account.deleteProvider(providerId) }
    override suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult =
        inBackend { account.testProviderConnection(providerId) }
    override suspend fun getProviderCatalogs(): List<ProviderCatalogEntry> =
        observation { account.providerCatalogs.value }
    override fun getProviderCatalogsFlow(): Flow<List<ProviderCatalogEntry>> =
        observation { account.providerCatalogs }
    override suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult =
        inBackend { account.refreshProviderModelCatalog(providerId) }
    override suspend fun getProviderAccountUsage(providerId: String): SettingsAccountUsageState =
        inBackend { account.getProviderAccountUsage(providerId) }
    override fun getProviderAccountUsageFlow(providerId: String): Flow<SettingsAccountUsageState> =
        observation { account.getProviderAccountUsageFlow(providerId) }
    override suspend fun refreshProviderAccountUsage(providerId: String) =
        inBackend { account.refreshProviderAccountUsage(providerId) }
    override suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome =
        inBackend {
            require(creditId.isNotBlank()) { "Reset credit ID must not be blank." }
            account.consumeProviderUsageReset(providerId, creditId)
        }

    // --- ACP Client Profiles ---

    override suspend fun listAcpEnvironments(): List<AcpEnvironmentSummary> = observation {
        persistence.acpClientConfigService?.listEnvironments().orEmpty()
    }

    override suspend fun listAcpClientConfigs(): List<AcpClientConfig> = inBackend {
        persistence.acpClientConfigService?.listClientConfigs().orEmpty()
    }

    override suspend fun upsertAcpClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig = inBackend {
        val service = persistence.acpClientConfigService
            ?: throw globalRejection(BusinessErrorCode.UNAVAILABLE, "ACP client profiles are not available.")
        try {
            service.upsertClientConfig(id, name, environmentId, command, args, defaults)
        } catch (failure: IllegalArgumentException) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, failure.message ?: "Invalid ACP client profile.")
        }
    }

    override suspend fun deleteAcpClientConfig(id: String): Boolean = inBackend {
        val service = persistence.acpClientConfigService
            ?: throw globalRejection(BusinessErrorCode.UNAVAILABLE, "ACP client profiles are not available.")
        try {
            service.deleteClientConfig(id)
        } catch (failure: IllegalStateException) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, failure.message ?: "ACP client profile cannot be deleted.")
        }
    }

    override suspend fun probeAcpClientConfigOptions(id: String, cwd: String?): AcpClientConfig = inBackend {
        val service = persistence.acpClientConfigService
            ?: throw globalRejection(BusinessErrorCode.UNAVAILABLE, "ACP client profiles are not available.")
        try {
            service.probeClientConfigOptions(id, cwd)
        } catch (failure: IllegalArgumentException) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, failure.message ?: "Invalid ACP probe request.")
        } catch (failure: IllegalStateException) {
            throw globalRejection(BusinessErrorCode.UNAVAILABLE, failure.message ?: "ACP client probe failed.")
        }
    }

    override suspend fun getMcpServers(): List<McpManagedServerState> = observation { settings.projectedMcpServers() }
    override fun getMcpServersFlow(): Flow<List<McpManagedServerState>> = observation { settings.projectedMcpServersFlow }
    override suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean): McpManagedServerState =
        inBackend { settings.setMcpServerEnabled(serverName, enabled) }
    override suspend fun reconnectMcpServer(serverName: String): Unit =
        inBackend { settings.reconnectMcpServer(serverName) }

    override suspend fun logoutMcpServer(serverName: String): Unit =
        inBackend { effects.logoutMcp(serverName) }

    override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
        ensureAdmission()
        return persistence.getEnvironments()
    }

    override fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> = flow {
        ensureAdmission()
        emitAll(persistence.getEnvironmentsFlow())
    }

    override suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean = inBackend {
        persistence.revokeEnvironment(environmentId)
    }

    override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor = inBackend {
        val trimmed = displayName.trim()
        if (trimmed.isEmpty() || trimmed.length > 128) {
            throw globalRejection(
                BusinessErrorCode.INVALID_REQUEST,
                "Environment displayName must be 1..128 characters.",
            )
        }
        persistence.renameEnvironment(environmentId, trimmed)
            ?: throw globalRejection(
                BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY,
                "Environment '${environmentId.value}' does not exist or has been revoked.",
            )
    }

    override suspend fun getSessionEnvironmentId(rootAgentId: AgentId): String =
        sessions.getSessionEnvironmentId(rootAgentId)

    override suspend fun getSessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry> =
        sessions.getSessionCatalog(includeArchived)

    override fun getSessionGroupsNonceFlow(): Flow<Long> = flow {
        ensureAdmission()
        emitAll(persistence.sessionGroupsNonce)
    }

    override fun unifiedSessionCatalogNonce(): Flow<Long> = flow {
        ensureAdmission()
        emitAll(persistence.unifiedSessionCatalogNonce)
    }

    override suspend fun listSessionGroupHeads() = inBackend { persistence.listSessionGroupHeads() }

    override suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery) = inBackend {
        if ((query.limit ?: 0) < 0 || query.cwd == "" || query.environmentId.isBlank()) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Invalid session group query.")
        }
        persistence.listUnifiedSessionsInGroup(query)
    }

    override suspend fun listTaskSessions(query: UnifiedTasksQuery) = inBackend { persistence.listTaskSessions(query) }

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
        val normalizedEnv = environmentId.trim()
        emitAll(persistence.sessionGroupNonce(cwd, normalizedEnv))
    }

    override suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String,
    ): SessionGroupPage {
        ensureAdmission()
        val normalizedEnv = environmentId.trim()
        val page = persistence.listSessionsInGroup(cwd, includeArchived, limit, normalizedEnv)
        return SessionGroupPage(
            cwd = cwd,
            entries = page.entries.map { it.toCatalogEntry() },
            hiddenCount = page.hiddenCount,
            environmentId = normalizedEnv,
        )
    }

    override suspend fun createSession(
        cwd: String,
        environmentId: String,
        providerId: String?,
        acpClientConfigId: String?,
        acpConfigOverrides: Map<String, String>,
    ): AgentId = sessions.createSession(
        cwd = cwd,
        environmentId = environmentId,
        providerId = providerId,
        acpClientConfigId = acpClientConfigId,
        acpConfigOverrides = acpConfigOverrides,
    )

    override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult =
        sessions.spawnSession(request) { providerId -> account.providerStore.modelsForProvider(providerId) }

    override suspend fun queryAgentSql(sql: String): AgentSqlQueryResult {
        ensureAdmission()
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
        sessions.withPersistedAgent(agentId) { agent ->
            rejectNonRootSchedule {
                if (agent.parentAgentId != null) throw NonRootScheduleTargetException(agentId)
                val now = clock.now()
                val (triggerAt, cron) = resolveScheduleTrigger(trigger, now)
                persistence.scheduleRepository.create(agentId, triggerAt, cron, description, now)
            }
        }
    }

    override suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord> = inBackend {
        rejectNonRootSchedule {
            if (persistence.sessionRepository.getAgentRecord(agentId)?.parentAgentId != null) {
                throw NonRootScheduleTargetException(agentId)
            }
            persistence.scheduleRepository.list(agentId)
        }
    }

    private suspend inline fun <T> rejectNonRootSchedule(call: () -> T): T = try {
        call()
    } catch (failure: NonRootScheduleTargetException) {
        throw globalRejection(BusinessErrorCode.INVALID_SCHEDULE, checkNotNull(failure.message))
    }

    override suspend fun listAllSchedules(): List<ManagedScheduleEntry> {
        ensureAdmission()
        return persistence.listManagedSchedules()
    }

    override fun getSchedulesFlow(): Flow<List<ManagedScheduleEntry>> =
        unifiedSessionCatalogNonce().map { listAllSchedules() }.distinctUntilChanged()

    override suspend fun updateSchedule(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec?,
        description: String?,
    ): ScheduleRecord = inBackend {
        if (trigger == null && description == null) {
            throw globalRejection(BusinessErrorCode.INVALID_SCHEDULE, "Specify a trigger or a description.")
        }
        persistence.scheduleRepository.update(scheduleId) { existing ->
            val resolved = trigger?.let { resolveScheduleTrigger(it, clock.now()) }
            existing.copy(
                triggerAt = resolved?.first ?: existing.triggerAt,
                cron = if (resolved != null) resolved.second else existing.cron,
                description = description ?: existing.description,
            )
        } ?: throw globalRejection(BusinessErrorCode.SCHEDULE_NOT_FOUND, "Schedule $scheduleId not found.")
    }

    private fun resolveScheduleTrigger(trigger: ScheduleTriggerSpec, now: Instant): Pair<Instant, String?> =
        when (trigger) {
            is ScheduleTriggerSpec.At -> trigger.triggerAt to null
            is ScheduleTriggerSpec.DelaySeconds -> (now + trigger.seconds.seconds) to null
            is ScheduleTriggerSpec.Cron -> {
                val next = try {
                    nextCronTriggerAt(trigger.expression, now)
                } catch (failure: IllegalArgumentException) {
                    throw globalRejection(
                        BusinessErrorCode.INVALID_SCHEDULE, failure.message ?: "Invalid schedule expression.",
                    )
                }
                next to trigger.expression
            }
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
    ): CallToolResult = inBackend(cancelWithCaller = true) {
        val client = settings.mcpService.clients.value[serverName]
            ?: run {
                val code = when (settings.settings.value.mcpServers[serverName]?.enabled) {
                    null -> BusinessErrorCode.MCP_SERVER_NOT_FOUND
                    false -> BusinessErrorCode.MCP_SERVER_DISABLED
                    true -> BusinessErrorCode.UNAVAILABLE
                }
                throw globalRejection(code, "MCP server '$serverName' is not enabled or does not exist.")
            }
        val tool = client.listTools().firstOrNull { it.toolName == toolName }
            ?: throw globalRejection(
                BusinessErrorCode.MCP_TOOL_NOT_FOUND, "MCP server '$serverName' has no tool named '$toolName'.",
            )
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

/** Enforces the encoded per-image payload budget before exposing MCP tool results. */
public fun CallToolResult.validateImagePayloadBudget() {
    for (block in content) {
        val obj = block as? JsonObject ?: continue
        val type = (obj["type"] as? JsonPrimitive)?.contentOrNull
        if (type != "image") continue
        val rawData = (obj["data"] as? JsonPrimitive)?.contentOrNull ?: continue
        if (rawData.length > MaxMediaPayloadBytes) throw globalRejection(
            BusinessErrorCode.RESPONSE_LIMIT,
            "MCP tool image encoded payload (${rawData.length} bytes) exceeds 10 MiB limit ($MaxMediaPayloadBytes bytes).",
            BusinessEffect.Accepted,
        )
    }
}
