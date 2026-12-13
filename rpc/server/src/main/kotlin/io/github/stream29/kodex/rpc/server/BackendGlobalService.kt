@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigConflict
import io.github.stream29.kodex.acp.backend.AcpClientNotFoundException
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.nextCronTriggerAt
import kotlinx.datetime.TimeZone
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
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
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import io.github.stream29.kodex.rpc.models.AttemptRef
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.ContextPathQuery
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.FrontendErrorAdmission
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.MaxMediaPayloadBytes
import io.github.stream29.kodex.rpc.models.OAuthAttemptStarted
import io.github.stream29.kodex.rpc.models.OAuthLoginEvent
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesQuery
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileOpenLocalResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileQuery
import io.github.stream29.kodex.rpc.models.WorkspaceFileReadResult
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.osenvironment.userHomeDirectory
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Stateless application service for global backend capabilities: settings, providers,
 * OAuth, MCP, ACP profiles, environments, directories, schedules, SQL, and session catalog.
 *
 * Transport-scoped access management ([CloudAccessOperations]) belongs to the authenticated
 * HTTP layer rather than this business service.
 */
public class BackendGlobalService internal constructor(
    private val scope: CoroutineScope,
    private val settings: BackendGlobalState,
    private val account: BackendAccountState,
    private val effects: BackendFrontendEffects,
    private val oauthAttempts: OAuthAttemptOwner,
    private val sessions: BackendSessionManagement,
    private val persistence: BackendPersistence,
    private val client: OpenAiClient,
    private val clock: Clock = Clock.System,
) : GlobalProviderTools {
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

    // --- Directories & Context Paths ---

    public suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult {
        ensureAdmission()
        val envId = query.environmentId?.trim()?.takeIf(String::isNotEmpty)
            ?: return DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentRequired)
        return persistence.validateEnvironmentDirectory(envId, query)
            ?: DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
    }

    public suspend fun listDirectories(query: DirectoryQuery): DirectoryListResult {
        ensureAdmission()
        val envId = query.environmentId?.trim()?.takeIf(String::isNotEmpty)
            ?: return DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentRequired)
        return persistence.listEnvironmentDirectories(envId, query)
            ?: DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
    }

    public suspend fun listWorkspaceEntries(query: WorkspaceEntriesQuery): WorkspaceEntriesResult {
        ensureAdmission()
        return workspaceFiles().listWorkspaceEntries(query)
    }

    public suspend fun readWorkspaceFile(query: WorkspaceFileQuery): WorkspaceFileReadResult {
        ensureAdmission()
        return workspaceFiles().readWorkspaceFile(query)
    }

    public suspend fun openWorkspaceFileLocally(query: WorkspaceFileQuery): WorkspaceFileOpenLocalResult =
        inBackend { workspaceFiles().openWorkspaceFileLocally(query) }

    private fun workspaceFiles(): BackendWorkspaceFiles = persistence.workspaceFiles
        ?: throw globalRejection(BusinessErrorCode.UNAVAILABLE, "Workspace environments are unavailable.")

    public suspend fun evaluateContextPaths(query: ContextPathQuery): ContextPathEvaluation {
        ensureAdmission()
        return contextPaths.evaluate(query)
    }

    // --- Settings ---

    public suspend fun getFrontendSettings(): CliFrontendSettings = observation { settings.unified.current.frontend }

    public fun getFrontendSettingsFlow(): Flow<CliFrontendSettings> = observation { settings.unified.frontendSettings }

    public suspend fun compareAndSetFrontendSettings(
        expect: CliFrontendSettings,
        update: CliFrontendSettings,
    ): Boolean = inBackend { settings.compareAndSetFrontendSettings(expect, update) }

    public suspend fun getSettings(): BackendSettings = observation { settings.settings.value }

    public fun getSettingsFlow(): Flow<BackendSettings> = observation { settings.settings }

    public suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean =
        inBackend {
            if (settings.settings.value != expect) return@inBackend false
            account.providerStore.validateNewSessionProvider(update, persistence.acpClientConfigService)
            settings.compareAndSetSettings(expect, update)
        }

    // --- Models, Authentication & Default Usage ---

    public suspend fun getModels(): List<ModelInfo> = observation { settings.models.value }
    public fun getModelsFlow(): Flow<List<ModelInfo>> = observation { settings.models }
    public suspend fun getModelCatalogStatus(): ModelCatalogStatus = observation { settings.modelCatalogStatus() }
    public suspend fun refreshModelCatalog(): ModelCatalogRefreshResult = inBackend { settings.refreshModelCatalog() }
    public suspend fun getAuthentication(): SettingsAuthenticationState = observation { account.authentication.value }
    public fun getAuthenticationFlow(): Flow<SettingsAuthenticationState> = observation { account.authentication }
    public suspend fun getAccountUsage(): SettingsAccountUsageState = observation { account.accountUsage.value }
    public fun getAccountUsageFlow(): Flow<SettingsAccountUsageState> = observation { account.accountUsage }
    public suspend fun refreshAccountUsage(): Unit = inBackend { account.refreshAccountUsage() }
    public suspend fun consumeUsageReset(creditId: String): CodexRateLimitResetOutcome =
        inBackend { account.consumeUsageReset(creditId) }

    public suspend fun removeAuthentication(credentialId: String): Unit =
        inBackend { effects.removeAuthentication(credentialId) }

    public suspend fun listOpenAiCredentials(): List<CloudOpenAiCredentialSummary> =
        observation { account.openAiCredentials.value }

    public fun getOpenAiCredentialsFlow(): Flow<List<CloudOpenAiCredentialSummary>> =
        observation { account.openAiCredentials }

    public suspend fun renameOpenAiCredential(id: String, label: String): CloudOpenAiCredentialSummary =
        inBackend { account.renameOpenAiCredential(id, label) }

    // --- Providers Registry, Per-Provider Catalogs & Usage ---

    public suspend fun listProviders(): List<ProviderSummary> = observation { account.providers.value }
    public fun getProvidersFlow(): Flow<List<ProviderSummary>> = observation { account.providers }
    public suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest): ProviderSummary =
        inBackend { account.upsertCodexApiProvider(request) }
    public suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary =
        inBackend { account.updateProvider(request) }
    public suspend fun deleteProvider(providerId: String): Boolean =
        inBackend { account.deleteProvider(providerId) }
    public suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult =
        inBackend { account.testProviderConnection(providerId) }
    public suspend fun getProviderCatalogs(): List<ProviderCatalogEntry> =
        observation { account.providerCatalogs.value }
    public fun getProviderCatalogsFlow(): Flow<List<ProviderCatalogEntry>> =
        observation { account.providerCatalogs }
    public suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult =
        inBackend { account.refreshProviderModelCatalog(providerId) }
    public suspend fun getProviderAccountUsage(providerId: String): SettingsAccountUsageState =
        inBackend { account.getProviderAccountUsage(providerId) }
    public fun getProviderAccountUsageFlow(providerId: String): Flow<SettingsAccountUsageState> =
        observation { account.getProviderAccountUsageFlow(providerId) }
    public suspend fun refreshProviderAccountUsage(providerId: String): Unit =
        inBackend { account.refreshProviderAccountUsage(providerId) }
    public suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome =
        inBackend {
            require(creditId.isNotBlank()) { "Reset credit ID must not be blank." }
            account.consumeProviderUsageReset(providerId, creditId)
        }

    // --- Global Provider Tools ---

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

    // --- OAuth & Frontend Errors ---

    public fun startOAuthLogin(target: OAuthTarget): Flow<OAuthLoginEvent> = flow {
        ensureAdmission()
        emitAll(effects.startOAuth(target))
    }

    public suspend fun cancelOAuthLogin(attemptId: Long): Unit =
        inBackend { effects.cancelOAuth(attemptId) }

    public suspend fun startOAuthAttempt(
        target: OAuthTarget,
        sink: OAuthAttemptProjectionSink,
    ): OAuthAttemptStarted = inBackend { oauthAttempts.start(target, sink) }

    public suspend fun releasePendingOAuthAttempt(
        ref: AttemptRef,
        sink: OAuthAttemptProjectionSink,
    ): Unit = inBackend { oauthAttempts.releasePending(ref, sink) }

    public suspend fun cancelOAuthAttempt(
        ref: AttemptRef,
        sink: OAuthAttemptProjectionSink,
    ): Unit = inBackend { oauthAttempts.cancel(ref, sink) }

    public suspend fun reportFrontendError(message: String?): FrontendErrorAdmission =
        inBackend { effects.reportFrontendError(message) }

    // --- ACP Client Profiles ---

    public suspend fun getAcpClientAccountUsage(clientId: String): AcpAccountUsageState =
        inBackend(cancelWithCaller = true) { withAcpUsage(clientId) { it.getUsage(clientId) } }

    public suspend fun getAcpClientAccountUsageFlow(clientId: String): Flow<AcpAccountUsageState> =
        inBackend(cancelWithCaller = true) { withAcpUsage(clientId) { it.getUsageFlow(clientId) } }

    public suspend fun refreshAcpClientAccountUsage(clientId: String, maxAgeSeconds: Long?): Unit =
        inBackend {
            if (maxAgeSeconds != null && maxAgeSeconds < 0) {
                throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "maxAgeSeconds must be non-negative.")
            }
            withAcpUsage<Unit>(clientId) { it.refreshUsage(clientId, maxAgeSeconds?.seconds) }
        }

    private suspend inline fun <T> withAcpUsage(
        clientId: String,
        operation: (AcpAccountUsageStore) -> T,
    ): T = try {
        operation(persistence.acpAccountUsageStore ?: throw AcpClientNotFoundException(clientId))
    } catch (failure: AcpClientNotFoundException) {
        throw globalRejection(BusinessErrorCode.ACP_CLIENT_NOT_FOUND, requireNotNull(failure.message))
    }

    public suspend fun listAcpEnvironments(): List<AcpEnvironmentSummary> = observation {
        persistence.acpClientConfigService?.listEnvironments().orEmpty()
    }

    public suspend fun listAcpClientConfigs(): List<AcpClientConfig> = inBackend {
        persistence.acpClientConfigService?.listClientConfigs().orEmpty()
    }

    public suspend fun upsertAcpClientConfig(
        id: String? = null,
        name: String,
        environmentId: String,
        command: String,
        args: List<String> = emptyList(),
        defaults: Map<String, String> = emptyMap(),
    ): AcpClientConfig = inBackend {
        val service = persistence.acpClientConfigService.requireAcpClientConfigService()
        try {
            service.upsertClientConfig(id, name, environmentId, command, args, defaults)
        } catch (failure: AcpClientConfigConflict) {
            throw globalRejection(
                BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT,
                failure.message?.takeIf(String::isNotBlank) ?: "ACP client configuration conflict.",
                BusinessEffect.NotApplied,
                cause = failure,
            )
        } catch (failure: IllegalArgumentException) {
            throw globalRejection(
                BusinessErrorCode.INVALID_REQUEST,
                failure.message?.takeIf(String::isNotBlank) ?: "Invalid ACP client profile.",
                BusinessEffect.NotApplied,
                cause = failure,
            )
        }
    }

    public suspend fun deleteAcpClientConfig(id: String): Boolean = inBackend {
        val service = persistence.acpClientConfigService.requireAcpClientConfigService()
        try {
            service.deleteClientConfig(id)
        } catch (failure: AcpClientConfigConflict) {
            throw globalRejection(
                BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT,
                failure.message?.takeIf(String::isNotBlank) ?: "ACP client profile cannot be deleted.",
                BusinessEffect.NotApplied,
                cause = failure,
            )
        }
    }

    public suspend fun probeAcpClientConfigOptions(id: String, cwd: String? = null): AcpClientConfig = inBackend {
        val service = persistence.acpClientConfigService.requireAcpClientConfigService()
        try {
            service.probeClientConfigOptions(id, cwd)
        } catch (failure: IllegalArgumentException) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, failure.message ?: "Invalid ACP probe request.")
        } catch (failure: IllegalStateException) {
            throw globalRejection(BusinessErrorCode.UNAVAILABLE, failure.message ?: "ACP client probe failed.")
        }
    }

    // --- MCP Servers & Tools ---

    public suspend fun getMcpServers(): List<McpManagedServerState> = observation { settings.projectedMcpServers() }
    public fun getMcpServersFlow(): Flow<List<McpManagedServerState>> = observation { settings.projectedMcpServersFlow }
    public suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean): McpManagedServerState =
        inBackend { settings.setMcpServerEnabled(serverName, enabled) }
    public suspend fun reconnectMcpServer(serverName: String): Unit =
        inBackend { settings.reconnectMcpServer(serverName) }
    public suspend fun logoutMcpServer(serverName: String): Unit =
        inBackend { effects.logoutMcp(serverName) }

    public suspend fun listMcpTools(): List<McpCatalogTool> = observation {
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

    public suspend fun callMcpTool(
        serverName: String,
        toolName: String,
        arguments: JsonObject = JsonObject(emptyMap()),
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

    // --- Environments ---

    public suspend fun getEnvironments(): List<EnvironmentDescriptor> {
        ensureAdmission()
        return persistence.getEnvironments()
    }

    public fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> = flow {
        ensureAdmission()
        emitAll(persistence.getEnvironmentsFlow())
    }

    public suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean = inBackend {
        persistence.revokeEnvironment(environmentId)
    }

    public suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor = inBackend {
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

    public suspend fun listEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog {
        ensureAdmission()
        return environmentShells().listEnvironmentShells(environmentId)
    }

    public suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog =
        inBackend { environmentShells().upsertEnvironmentShell(request) }

    public suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog =
        inBackend { environmentShells().deleteEnvironmentShell(request) }

    public suspend fun setEnvironmentDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog =
        inBackend { environmentShells().setEnvironmentDefaultShell(request) }

    public suspend fun refreshEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog =
        inBackend { environmentShells().refreshEnvironmentShells(environmentId) }

    private fun environmentShells(): BackendEnvironmentShells = persistence.environmentShells
        ?: throw globalRejection(BusinessErrorCode.UNAVAILABLE, "Environment shell management is unavailable.")

    // --- Session Catalog & Lifecycle ---

    public suspend fun getSessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry> =
        sessions.getSessionCatalog(includeArchived)

    public fun unifiedSessionCatalogNonce(): Flow<Long> = flow {
        ensureAdmission()
        emitAll(persistence.unifiedSessionCatalogNonce)
    }

    public suspend fun listSessionGroupHeads(): List<UnifiedSessionGroupSummary> =
        inBackend(cancelWithCaller = true) { persistence.listSessionGroupHeads() }

    public suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage = inBackend(cancelWithCaller = true) {
        if ((query.limit ?: 0) < 0 || query.cwd == "" || query.environmentId.isBlank()) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Invalid session group query.")
        }
        persistence.listUnifiedSessionsInGroup(query)
    }

    public suspend fun listTaskSessions(query: UnifiedTasksQuery = UnifiedTasksQuery()): UnifiedTasksSnapshot =
        inBackend(cancelWithCaller = true) {
            requireIdleLimit(query.idleLimit)
            persistence.listTaskSessions(query)
        }

    public suspend fun listSubagents(agentId: AgentId, query: io.github.stream29.kodex.rpc.models.SubagentsQuery =
        io.github.stream29.kodex.rpc.models.SubagentsQuery()): SubagentsSnapshot = inBackend(cancelWithCaller = true) {
        requireIdleLimit(query.idleLimit)
        persistence.listSubagents(agentId, query) ?: throw AgentNotFound()
    }

    private fun requireIdleLimit(limit: Int?) {
        if (limit != null && limit < 0) throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Idle limit must not be negative.")
    }

    public suspend fun listSessionGroups(): List<SessionGroupSummary> {
        ensureAdmission()
        return persistence.listSessionGroups().map {
            SessionGroupSummary(
                cwd = it.cwd,
                latestUpdatedAt = it.latestUpdatedAt,
                hasRunning = it.hasRunning,
                hasUnarchived = it.hasUnarchived,
            )
        }
    }

    public fun getSessionGroupNonceFlow(cwd: String?, environmentId: String = ""): Flow<Long> = flow {
        ensureAdmission()
        emitAll(persistence.sessionGroupNonce(sessionGroupCwd(cwd, environmentId)))
    }

    public suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int? = null,
        environmentId: String = "",
    ): SessionGroupPage {
        ensureAdmission()
        val group = sessionGroupCwd(cwd, environmentId)
        val page = persistence.listSessionsInGroup(group, includeArchived, limit)
        return SessionGroupPage(
            cwd = group,
            entries = page.entries.map { it.toCatalogEntry() },
            hiddenCount = page.hiddenCount,
        )
    }

    private fun sessionGroupCwd(cwd: String?, environmentId: String): AgentCwd {
        if (cwd.isNullOrBlank() || environmentId.isBlank()) {
            throw globalRejection(BusinessErrorCode.INVALID_REQUEST, "Invalid session group query.")
        }
        return AgentCwd(environmentId.trim(), cwd)
    }

    public suspend fun isRootAgent(agentId: AgentId): Boolean = sessions.isRootAgent(agentId)
    public suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult = sessions.spawnSession(request)
    public suspend fun forkAgent(agentId: AgentId): AgentId = sessions.forkAgent(agentId)
    public suspend fun forkAgentHistory(
        agentId: AgentId,
        untilExclusive: Int,
        expectedCacheNonce: Long,
    ): AgentId = sessions.forkAgentHistory(agentId, untilExclusive, expectedCacheNonce)
    public suspend fun deleteSession(rootAgentId: AgentId): Boolean = sessions.deleteSession(rootAgentId)
    public suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt = sessions.archiveSession(rootAgentId)
    public suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt = sessions.unarchiveSession(rootAgentId)

    // --- Agent SQL ---

    public suspend fun queryAgentSql(sql: String): AgentSqlQueryResult {
        ensureAdmission()
        return checkNotNull(persistence.agentSql) { "Agent SQL is not configured on BackendPersistence." }.query(sql)
    }

    public suspend fun getAgentSqlSchema(): AgentSqlSchemaResult {
        ensureAdmission()
        return checkNotNull(persistence.agentSql) { "Agent SQL is not configured on BackendPersistence." }.schema()
    }

    // --- Schedules ---

    public suspend fun createSchedule(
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

    public suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord> = inBackend {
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

    public suspend fun listAllSchedules(): List<ManagedScheduleEntry> {
        ensureAdmission()
        return persistence.listManagedSchedules()
    }

    public fun getSchedulesFlow(): Flow<List<ManagedScheduleEntry>> =
        unifiedSessionCatalogNonce().map { listAllSchedules() }.distinctUntilChanged()

    public suspend fun updateSchedule(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec? = null,
        description: String? = null,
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
                    nextCronTriggerAt(CronExpression(trigger.expression), now, TimeZone.currentSystemDefault())
                } catch (failure: IllegalArgumentException) {
                    throw globalRejection(
                        BusinessErrorCode.INVALID_SCHEDULE, failure.message ?: "Invalid schedule expression.",
                    ).also { it.addSuppressed(failure) }
                }
                next to trigger.expression
            }
        }

    public suspend fun deleteSchedule(scheduleId: Long): Boolean = inBackend {
        persistence.scheduleRepository.delete(scheduleId)
    }
}

internal fun KodexSessionEntry.toCatalogEntry(): SessionCatalogEntry = SessionCatalogEntry(
    rootAgentId = rootAgentId,
    name = name,
    createdAt = createdAt,
    updatedAt = lastActivityAt,
    lifecycle = lifecycle,
    hasError = hasError,
    running = running,
    cwd = cwd,
    providerConfig = providerConfig,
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
