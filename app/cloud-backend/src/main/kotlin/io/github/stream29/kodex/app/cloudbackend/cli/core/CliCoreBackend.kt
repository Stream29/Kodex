@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend.cli.core

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.contract.AgentCatalogPage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.rpc.server.BackendAskReceipt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.app.cloudbackend.AgentCliHostKey
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.CliFrontendSettings
import io.github.stream29.kodex.rpc.models.DeleteEnvironmentShellRequest
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSpawnRequest
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalWriteRequest
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SetEnvironmentDefaultShellRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.UpsertEnvironmentShellRequest
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Snapshot of an Agent's current durable/live status used by `kodex agent status` and spawn inheritance. */
internal data class CliAgentSnapshot(
    val latestIndex: Int,
    val settings: KodexAgentSettings,
    val state: AgentStateValue,
    val tokenMeta: LlmRequestMeta? = null,
    val lifecycle: SessionLifecycle? = null,
    @SerialName("session_type") val sessionType: String = AgentSessionType.fromLifecycle(lifecycle).wireName,
    val revertClock: RevertClock = RevertClock(1L),
    val turnClock: Long = 0L,
    val currentStopEventId: String? = null,
    val lastStopEventId: String? = null,
    val nextStopEventId: String? = null,
    val completionEventId: String? = null,
)

internal data class CliCompactionStatus(val receipt: IndexedAgentCommit? = null, val queued: Boolean = false)

internal data class CliCommitPage(
    val head: TimelineHead,
    val range: IntRange,
    val groups: List<List<IndexedAgentCommit>>,
    val hasMore: Boolean,
)

/**
 * Decoupled server-side port backing `POST /cli` core commands and dynamic MCP dispatch.
 *
 * Implementations (wired by T20) delegate directly to stateless Agent/Session/Turn services,
 * [EnvironmentTerminalStore], atomic [ScheduleRepository], provider/ACP/MCP services, and settings stores.
 * Account security mutations (password, passkeys, browser logout, device tokens) and plaintext
 * upstream provider credentials are deliberately absent from this contract.
 */
internal interface CliCoreBackend {
    val clock: Clock get() = Clock.System
    val publicBackendUrl: String? get() = null
    val mcpConnectTimeout: Duration get() = 15.seconds

    // --- Environments ---
    suspend fun getEnvironments(): List<EnvironmentDescriptor>
    suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest): EnvironmentConnectCommand
    suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor
    suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean

    // --- Environment Shells ---
    suspend fun listEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog
    suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog
    suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog
    suspend fun setEnvironmentDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog
    suspend fun refreshEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog

    // --- Terminals (non-follow) ---
    suspend fun spawnEnvironmentTerminal(
        host: AgentCliHostKey?,
        request: EnvironmentTerminalSpawnRequest,
    ): EnvironmentTerminalOutputResult
    suspend fun listEnvironmentTerminals(environmentName: String?): List<EnvironmentTerminalSummary>
    suspend fun getEnvironmentTerminalDetails(ref: EnvironmentTerminalRef): EnvironmentTerminalDetails
    suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): StdoutSlice
    suspend fun writeEnvironmentTerminal(
        host: AgentCliHostKey?,
        ref: EnvironmentTerminalRef,
        request: EnvironmentTerminalWriteRequest,
    ): EnvironmentTerminalOutputResult
    suspend fun killEnvironmentTerminal(host: AgentCliHostKey?, ref: EnvironmentTerminalRef)

    // --- AskUser ---
    suspend fun createAskUserWithEpoch(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SynchronousCli,
    ): Pair<AskUserEntry, RevertClock>
    suspend fun readAskUserAtCurrentEpoch(agentId: AgentId, askId: AskId): Pair<AskUserEntry, RevertClock>?
    suspend fun listAskUsers(agentId: AgentId?): List<BackendAskReceipt>
    suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        expectedEpoch: RevertClock,
        response: RequestUserInputResponse,
    ): AskUserEntry

    // --- Schedules ---
    suspend fun createSchedule(agentId: AgentId, trigger: ScheduleTriggerSpec, description: String, message: String): ScheduleRecord
    suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord>
    suspend fun listAllSchedules(): List<ManagedScheduleEntry>
    suspend fun updateSchedule(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec?,
        description: String?,
        message: String?,
        enabled: Boolean?,
    ): ScheduleRecord
    suspend fun deleteSchedule(scheduleId: Long): Boolean

    // --- Sessions ---
    suspend fun getSessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry>
    suspend fun isRootAgent(agentId: AgentId): Boolean
    suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult
    suspend fun renameSession(rootAgentId: AgentId, name: String)
    suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    suspend fun deleteSession(rootAgentId: AgentId): Boolean

    // --- Agents (entity receipts + async 202 controls) ---
    suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage
    suspend fun renameAgent(agentId: AgentId, name: String)
    suspend fun readAgentCommits(
        agentId: AgentId, types: Set<AgentCommitType>, from: Int, to: Int?,
        first: Int?, last: Int?, expectedEpoch: RevertClock?,
    ): CliCommitPage
    suspend fun readAgentSnapshot(agentId: AgentId): CliAgentSnapshot
    suspend fun readAgentCwd(agentId: AgentId): AgentCwd? = readAgentSnapshot(agentId).settings.cwd
    suspend fun setAgentConfig(agentId: AgentId, commandId: String, change: CliAgentConfigChange, resume: Boolean): TurnControlAccepted
    suspend fun appendMessageCommit(agentId: AgentId, message: String): IndexedAgentCommit
    suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult
    suspend fun submitAgentMessage(
        agentId: AgentId,
        commandId: String,
        content: List<ContentItem>,
        expectedInvocationId: String? = null,
    ): TurnControlAccepted
    suspend fun resumeAgent(agentId: AgentId, commandId: String): TurnControlAccepted
    suspend fun compactAgent(agentId: AgentId, commandId: String, resume: Boolean): TurnControlAccepted
    suspend fun readCompactionStatus(agentId: AgentId, commandId: String): CliCompactionStatus
    suspend fun clearPendingTools(agentId: AgentId, commandId: String, includeAwaits: Boolean, resume: Boolean): TurnControlAccepted
    suspend fun revertAgent(agentId: AgentId, commandId: String, expectedEpoch: RevertClock, untilExclusive: Int, resume: Boolean): TurnControlAccepted
    suspend fun getActiveTurnLeaseId(agentId: AgentId): TurnLeaseId?
    suspend fun stopAgentTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId?): StopResult
    suspend fun throwAgentTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId, message: String): StopResult
    suspend fun forkAgent(agentId: AgentId): AgentId

    // --- ACP ---
    suspend fun listAcpEnvironments(): List<AcpEnvironmentSummary>
    suspend fun listAcpClientConfigs(): List<AcpClientConfig>
    suspend fun getAcpClientAccountUsage(id: String): io.github.stream29.kodex.acp.contract.AcpAccountUsageState
    suspend fun refreshAcpClientAccountUsage(id: String, maxAgeSeconds: Long?)
    suspend fun upsertAcpClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
    ): AcpClientConfig
    suspend fun probeAcpClientConfigOptions(id: String, cwd: String? = null): AcpClientConfig
    suspend fun deleteAcpClientConfig(id: String): Boolean

    // --- MCP (non-OAuth management + dynamic tools) ---
    suspend fun getMcpServers(): List<McpManagedServerState>
    fun observeMcpServers(): Flow<List<McpManagedServerState>>
    suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean): McpManagedServerState
    suspend fun reconnectMcpServer(serverName: String)
    suspend fun logoutMcpServer(serverName: String)
    suspend fun listMcpTools(): List<McpCatalogTool>
    suspend fun callMcpTool(serverName: String, toolName: String, arguments: JsonObject): CallToolResult

    // --- Providers (non-OAuth; masked summaries only) ---
    suspend fun listProviders(): List<ProviderSummary>
    suspend fun getProviderCatalogs(): List<ProviderCatalogEntry>
    suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest): ProviderSummary
    suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary
    suspend fun deleteProvider(providerId: String): Boolean
    suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult
    suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult

    // --- Settings & Hooks ---
    suspend fun getSettings(): BackendSettings
    suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean
    suspend fun getFrontendSettings(): CliFrontendSettings
    suspend fun compareAndSetFrontendSettings(expect: CliFrontendSettings, update: CliFrontendSettings): Boolean

    // --- Search ---
    suspend fun runWebSearch(agentId: AgentId?, commands: SearchCommands): SearchResponse
}

internal data class CliAgentConfigChange(
    val cwd: String?,
    val providerId: String?,
    val model: OpenAiModelId?,
    val reasoningEffort: ReasoningEffort?,
    val serviceTier: ServiceTier?,
    val acpClientId: String?,
    val acpOverrides: Map<String, String?>,
) {
    val hasResponsesOptions get() = providerId != null || model != null || reasoningEffort != null || serviceTier != null
    val hasAcpOptions get() = acpClientId != null || acpOverrides.isNotEmpty()
}

@Serializable
internal data class CliOperationEnvelope(
    val ok: Boolean,
    val result: JsonElement? = null,
    val error: CliOperationFailure? = null,
)

@Serializable
internal data class CliOperationFailure(
    val code: String,
    val message: String,
    val phase: String,
    val outcome: CliOperationOutcome,
    @SerialName("root_agent_id") val rootAgentId: AgentId? = null,
    @SerialName("agent_id") val agentId: AgentId? = null,
    @SerialName("parent_agent_id") val parentAgentId: AgentId? = null,
)

@Serializable
internal enum class CliOperationOutcome {
    @SerialName("rejected") Rejected,
    @SerialName("failed") Failed,
    @SerialName("unknown") Unknown,
}

@Serializable
internal data class CliEnvironmentListRow(
    @SerialName("env_name") val envName: String?,
    val status: String,
    @SerialName("cwd_unusable_reason") val cwdUnusableReason: String? = null,
)

@Serializable
internal data class CliEnvironmentConnectOutput(
    @SerialName("unix_command") val unixCommand: String,
    @SerialName("windows_command") val windowsCommand: String,
    @SerialName("expires_at") val expiresAt: String,
    @SerialName("display_name") val displayName: String? = null,
    val foreground: Boolean = false,
) {
    override fun toString(): String =
        "CliEnvironmentConnectOutput(unixCommand=<redacted>, windowsCommand=<redacted>, expiresAt=$expiresAt, displayName=$displayName, foreground=$foreground)"
}

@Serializable
internal data class CliEnvironmentRenameOutput(
    @SerialName("env_name") val envName: String,
    val status: String,
)

@Serializable
internal data class CliEnvironmentRemoveOutput(
    @SerialName("env_name") val envName: String,
    val removed: Boolean,
)

@Serializable
internal data class CliEnvironmentTerminalKillOutput(
    val ref: EnvironmentTerminalRef,
    val terminated: Boolean,
)

@Serializable
internal data class CliScheduleDeleteOutput(
    @SerialName("schedule_id") val scheduleId: Long,
    val deleted: Boolean,
)

@Serializable
internal data class CliManagedScheduleEntry(
    val record: ScheduleRecord,
    @SerialName("root_agent_id") val rootAgentId: AgentId? = null,
    @SerialName("session_name") val sessionName: String? = null,
    val cwd: String? = null,
    @SerialName("environment_id") val environmentId: String = "",
)

@Serializable
internal data class CliSessionCatalogOutput(val sessions: List<CliSessionCatalogRow>)

@Serializable
internal data class CliSessionCatalogRow(
    @SerialName("root_agent_id") val rootAgentId: AgentId,
    val name: String?,
    val lifecycle: SessionLifecycle = SessionLifecycle.Active,
    @SerialName("has_error") val hasError: Boolean = false,
    val running: Boolean,
    @SerialName("is_active") val isActive: Boolean,
    @SerialName("created_at") val createdAt: String?,
    @SerialName("updated_at") val updatedAt: String?,
)

@Serializable
internal data class CliAgentStatusOutput(
    @SerialName("agent_id") val agentId: AgentId,
    @SerialName("session_type") val sessionType: String,
    val name: String,
    val cwd: String,
    @SerialName("runner_kind") val runnerKind: String = "responses",
    @SerialName("provider_id") val providerId: String? = null,
    @SerialName("client_config_id") val clientConfigId: String? = null,
    val model: OpenAiModelId? = null,
    @SerialName("reasoning_effort") val reasoningEffort: ReasoningEffort? = null,
    @SerialName("service_tier") val serviceTier: ServiceTier? = null,
    val state: AgentStateValue,
    @SerialName("turn_clock") val turnClock: Long = 0L,
    @SerialName("current_stop_event_id") val currentStopEventId: String? = null,
    @SerialName("last_stop_event_id") val lastStopEventId: String? = null,
    @SerialName("next_stop_event_id") val nextStopEventId: String? = null,
    @SerialName("completion_event_id") val completionEventId: String? = null,
    @SerialName("latest_index") val latestIndex: Int,
    @SerialName("revert_clock") val revertClock: Long,
    val lifecycle: SessionLifecycle? = null,
    val now: String,
    @SerialName("context_window") val contextWindow: CliContextWindowSummary? = null,
)

@Serializable
internal data class CliContextWindowSummary(
    @SerialName("effective_window_tokens") val effectiveWindowTokens: Long,
    @SerialName("used_tokens") val usedTokens: Long? = null,
    @SerialName("remaining_tokens") val remainingTokens: Long? = null,
    @SerialName("remaining_percent") val remainingPercent: Int? = null,
)

@Serializable
internal data class CliMcpServerSummary(
    val state: McpManagedServerState,
    @SerialName("reserved_name_conflict") val reservedNameConflict: Boolean,
)

@Serializable
internal data class CliMcpServerDetail(
    val state: McpManagedServerState,
    @SerialName("reserved_name_conflict") val reservedNameConflict: Boolean,
    val tools: List<McpCatalogTool>,
)

@Serializable
internal data class CliMcpAddOutput(
    val name: String,
    val transport: String,
    val enabled: Boolean,
    @SerialName("env_name") val envName: String? = null,
    @SerialName("oauth_enabled") val oauthEnabled: Boolean? = null,
)

@Serializable
internal data class CliMcpRemoveOutput(
    val name: String,
    val removed: Boolean,
)

@Serializable
internal data class CliMcpLogoutOutput(
    val name: String,
    @SerialName("logged_out") val loggedOut: Boolean,
)

@Serializable
internal data class CliProviderListOutput(
    @SerialName("tool_routing") val toolRouting: ToolRoutingSettings,
    @SerialName("default_provider_id") val defaultProviderId: String? = null,
    val providers: List<ProviderSummary>,
)

@Serializable
internal data class CliProviderDeleteOutput(
    @SerialName("provider_id") val providerId: String,
    val deleted: Boolean,
)

@Serializable
internal data class CliHookRow(
    val scope: String,
    val name: String,
    @SerialName("env_name") val envName: String?,
    @SerialName("env_status") val envStatus: String,
    val types: List<NotificationHookType>,
    val command: String,
)

@Serializable
internal data class CliHookMutationResult(
    val scope: String,
    val name: String,
    @SerialName("env_name") val envName: String? = null,
    val removed: Boolean = false,
)

internal class CliOperationRejected(val code: String, val diagnostic: String) : Exception(diagnostic)
