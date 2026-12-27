@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.server.core

import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleSummary
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentsession.AgentCommitPage
import io.github.stream29.kodex.agentsession.CreationConditions
import io.github.stream29.kodex.agentsession.CreationDefaults
import io.github.stream29.kodex.agentsession.CreationFacts
import io.github.stream29.kodex.agentsession.contract.AgentCatalogPage
import io.github.stream29.kodex.agentsession.contract.AgentCatalogQuery
import io.github.stream29.kodex.agentsession.contract.BackendAskReceipt
import io.github.stream29.kodex.agentsession.contract.SessionCatalogSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClient
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/** Snapshot of an Agent's current durable/live status used by `kodex agent status`. */
public data class CliAgentSnapshot(
    public val latestIndex: Long,
    public val settings: KodexAgentSettings,
    public val state: AgentStateValue,
    public val tokenMeta: LlmRequestMeta? = null,
    public val lifecycle: SessionLifecycle? = null,
    @SerialName("session_type") public val sessionType: String = AgentSessionType.fromLifecycle(lifecycle).wireName,
    public val revertClock: RevertClock = RevertClock(0L),
    public val turnClock: Long = 0L,
    public val currentStopEventId: String? = null,
    public val lastStopEventId: String? = null,
    public val nextStopEventId: String? = null,
    public val completionEventId: String? = null,
    /** Original parked wait snapshot, absent if any AskUser entry is pending. */
    public val pendingSnapshotIndex: Long? = null,
)

public data class CliCompactionStatus(public val receipt: IndexedAgentCommit? = null, public val queued: Boolean = false)

/**
 * Decoupled server-side port backing `POST /cli` core commands and dynamic MCP dispatch.
 *
 * Implementations (wired by T20) delegate directly to stateless Agent/Session/Turn services,
 * [TerminalStore], atomic [ScheduleService], provider/ACP/MCP services, and settings stores.
 * Account security mutations (password, passkeys, browser logout, device tokens) and plaintext
 * upstream provider credentials are deliberately absent from this contract.
 */
public interface CliCoreBackend : CliResourceBackend {
    /** Fixed backend semantics for an unbound Responses creation default: automatic selection vs unavailable. */
    public val unboundResponsesMeansAutomatic: Boolean get() = true

    /**
     * Returns the registered environment inventory for working-directory name display only,
     * without refreshing live online leases.
     */
    public suspend fun getEnvironmentsForCwdDisplay(): List<EnvironmentDescriptor>

    // --- Environment Shells ---
    public suspend fun listEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog
    public suspend fun upsertEnvironmentShell(
        environmentId: EnvironmentId,
        name: String,
        mode: UpsertEnvironmentShellMode,
        base: String? = null,
        script: String? = null,
        description: String? = null,
        scope: ResourceScope,
    ): EnvironmentShellCatalog
    public suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog
    public suspend fun refreshEnvironmentShells(environmentId: EnvironmentId, scope: ResourceScope): EnvironmentShellCatalog

    // --- Terminals (non-follow) ---
    public suspend fun spawnEnvironmentTerminal(
        host: AgentCliHostKey?,
        request: EnvironmentTerminalSpawnRequest,
    ): EnvironmentTerminalOutputResult
    public suspend fun listEnvironmentTerminals(environmentName: String?): List<EnvironmentTerminalSummary>
    public suspend fun getEnvironmentTerminalDetails(ref: EnvironmentTerminalRef): EnvironmentTerminalDetails
    public suspend fun readEnvironmentTerminalOutput(ref: EnvironmentTerminalRef, offset: ULong, limit: UInt): StdoutSlice
    public suspend fun writeEnvironmentTerminal(
        host: AgentCliHostKey?,
        ref: EnvironmentTerminalRef,
        request: EnvironmentTerminalWriteRequest,
    ): EnvironmentTerminalOutputResult
    public suspend fun killEnvironmentTerminal(host: AgentCliHostKey?, ref: EnvironmentTerminalRef): Unit

    // --- AskUser ---
    public suspend fun createAskUserWithRevertClock(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SynchronousCli,
    ): Pair<AskUserEntry, RevertClock>
    public suspend fun readAskUserAtCurrentRevertClock(agentId: AgentId, askId: AskId): Pair<AskUserEntry, RevertClock>?
    public suspend fun listAskUsers(agentId: AgentId?): List<BackendAskReceipt>
    public suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        expectedRevertClock: RevertClock?,
        response: RequestUserInputResponse,
    ): AskUserEntry

    // --- Schedules ---
    public suspend fun createSchedule(agentId: AgentId, trigger: ScheduleTriggerSpec, description: String, message: String): ScheduleRecord
    public suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord>
    public suspend fun listAllSchedules(): List<ScheduleSummary>
    public suspend fun updateSchedule(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec?,
        description: String?,
        message: String?,
        enabled: Boolean?,
    ): ScheduleRecord
    public suspend fun deleteSchedule(scheduleId: Long): Boolean

    // --- Sessions ---
    public suspend fun listSessionSummaries(includeArchived: Boolean): List<SessionCatalogSummary>
    public suspend fun isRootAgent(agentId: AgentId): Boolean
    public suspend fun readCreationFacts(agentId: AgentId): CreationFacts
    public suspend fun spawnSession(request: SessionSpawnRequest, conditions: CreationConditions?): SessionSpawnResult
    public suspend fun renameSession(rootAgentId: AgentId, name: String): String
    public suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    public suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    public suspend fun deleteSession(rootAgentId: AgentId): Boolean

    // --- Agents (entity receipts + async 202 controls) ---
    public suspend fun listAgents(query: AgentCatalogQuery): AgentCatalogPage
    public suspend fun renameAgent(agentId: AgentId, name: String): String
    public suspend fun readAgentCommits(
        agentId: AgentId, types: Set<CommitType>, from: Long, to: Long?,
        first: Int?, last: Int?, expectedEpoch: RevertClock?,
    ): AgentCommitPage
    public suspend fun readAgentSnapshot(agentId: AgentId): CliAgentSnapshot

    /**
     * The state must reflect the durable position at lease sampling during this read, wrapped
     * in Running exactly once iff a lease was active. Override unless [readAgentSnapshot] already
     * provides this guarantee. Other fields need not be atomic with the state.
     */
    public suspend fun readAgentStatusSnapshot(agentId: AgentId): CliAgentSnapshot = readAgentSnapshot(agentId)

    /**
     * Checks the media target without reading its settings or binding its default environment.
     * @throws io.github.stream29.kodex.backend.http.BusinessRejected if the Agent is missing or invisible.
     */
    public suspend fun requireMediaAgent(agentId: AgentId): Unit
    public suspend fun readAgentCwd(agentId: AgentId): AgentCwd? = readAgentSnapshot(agentId).settings.cwd
    public suspend fun setAgentConfig(agentId: AgentId, commandId: String, change: CliAgentConfigChange, resume: Boolean): TurnControlAccepted
    public suspend fun commitProgress(agentId: AgentId, commandId: String, message: String): TurnControlAccepted
    public suspend fun spawnSubagent(request: SubagentSpawnRequest, conditions: CreationConditions?): SubagentSpawnResult
    public suspend fun submitAgentMessage(
        agentId: AgentId,
        commandId: String,
        content: List<ContentItem>,
        expectedInvocationId: String? = null,
    ): TurnControlAccepted
    public suspend fun resumeAgent(agentId: AgentId, commandId: String): TurnControlAccepted
    public suspend fun compactAgent(agentId: AgentId, commandId: String, resume: Boolean): TurnControlAccepted
    public suspend fun readCompactionStatus(agentId: AgentId, commandId: String): CliCompactionStatus
    public suspend fun revertAgent(agentId: AgentId, commandId: String, expectedEpoch: RevertClock, untilExclusive: Long, resume: Boolean): TurnControlAccepted
    public suspend fun getActiveTurnLeaseId(agentId: AgentId): TurnLeaseId?
    public suspend fun stopAgentTurn(agentId: AgentId, request: AgentControlStopRequest): StopResult
    public suspend fun throwAgentTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId, message: String): StopResult
    public suspend fun forkAgent(agentId: AgentId): AgentId

    // --- Search ---
    public suspend fun runWebSearch(agentId: AgentId?, commands: SearchCommands): SearchResponse
}

/** Management and discovery handlers have no Agent, session or terminal operations. */
public interface CliResourceBackend {
    public val clock: Clock get() = Clock.System
    public val publicBackendUrl: String? get() = null
    public val mcpConnectTimeout: Duration get() = 15.seconds

    // --- Environments ---
    public suspend fun getEnvironments(): List<EnvironmentDescriptor>
    public suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest): EnvironmentConnectCommand
    public suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String, scope: ResourceScope): EnvironmentDescriptor
    public suspend fun revokeEnvironment(environmentId: EnvironmentId, scope: ResourceScope): Boolean

    // --- ACP ---
    public suspend fun listAcpEnvironments(): List<AcpEnvironmentSummary>
    public suspend fun listAcpClientConfigs(): List<AcpClientConfig>
    public suspend fun getAcpClientAccountUsage(id: String): io.github.stream29.kodex.acp.contract.AcpAccountUsageState
    public suspend fun refreshAcpClientAccountUsage(id: String, maxAgeSeconds: Long?, scope: ResourceScope): io.github.stream29.kodex.acp.contract.AcpAccountUsageState
    public suspend fun upsertAcpClientConfig(
        id: String?,
        name: String,
        environmentId: String,
        command: String,
        args: List<String>,
        defaults: Map<String, String>,
        scope: ResourceScope,
    ): AcpClientConfig
    public suspend fun probeAcpClientConfigOptions(id: String, cwd: String? = null, scope: ResourceScope): AcpClientConfig
    public suspend fun deleteAcpClientConfig(id: String, scope: ResourceScope): Boolean

    // --- MCP (non-OAuth management + dynamic tools) ---
    /** Actively refreshes authorization progress before returning states sorted ascending by `serverName`. */
    public suspend fun getMcpServers(): List<McpManagedServerState>
    /** Emits the caller's visible servers sorted by name without refreshing authorization progress. */
    public fun observeMcpServers(): Flow<List<McpManagedServerState>>
    public suspend fun saveMcpServer(request: SaveMcpServerRequest)
    public suspend fun deleteMcpServer(serverName: String, scope: ResourceScope)
    public suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean, scope: ResourceScope): McpManagedServerState
    public suspend fun reconnectMcpServer(serverName: String, scope: ResourceScope): Unit
    public suspend fun logoutMcpServer(serverName: String, scope: ResourceScope): Unit
    public suspend fun mcpClient(serverName: String): McpClient?
    public suspend fun callMcpTool(
        client: McpClient,
        toolName: String,
        arguments: suspend () -> JsonObject,
    ): CallToolResult?

    // --- Providers (non-OAuth; masked summaries only) ---
    public suspend fun listProviders(): List<ProviderSummary>
    public suspend fun getProviderCatalogs(): List<ProviderCatalogEntry>
    public suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest): ProviderSummary
    public suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary
    public suspend fun deleteProvider(providerId: String, scope: ResourceScope): Boolean
    public suspend fun testProviderConnection(providerId: String, scope: ResourceScope): TestProviderConnectionResult
    public suspend fun refreshProviderModelCatalog(providerId: String, scope: ResourceScope): ModelCatalogRefreshResult
    public suspend fun transferResourceScope(resource: ResourceRef, targetScope: ResourceScope): ResourceOwner

    // --- Settings & Hooks ---
    public suspend fun getNewSessionSettings(): KodexNewSessionSettings
    public suspend fun getCreationDefaults(): CreationDefaults = CreationDefaults(getNewSessionSettings())
    public suspend fun getSharedSettings(): SharedSettingsSnapshot
    public suspend fun compareAndSetUserSettings(request: CompareAndSetUserSettingsRequest): SharedSettingsSnapshot?
    public suspend fun compareAndSetTenantSettings(request: CompareAndSetTenantSettingsRequest): SharedSettingsSnapshot?
    public suspend fun listUserNotificationHooks(kind: UserNotificationHookKind): List<UserNotificationHook>
    public suspend fun saveUserNotificationHook(request: SaveUserNotificationHookRequest): UserNotificationHook
    public suspend fun deleteUserNotificationHook(hookId: String): Boolean
}

public data class CliAgentConfigChange(
    public val cwd: String?,
    public val providerId: String?,
    public val model: OpenAiModelId?,
    public val reasoningEffort: io.github.stream29.kodex.agentturn.contract.GeminiReasoningEffortChange?,
    public val serviceTier: ServiceTier?,
    public val acpClientId: String?,
    public val acpOverrides: Map<String, String?>,
) {
    public val hasProviderOptions: Boolean get() = providerId != null || model != null || reasoningEffort != null || serviceTier != null
    public val hasAcpOptions: Boolean get() = acpClientId != null || acpOverrides.isNotEmpty()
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
    val owner: String,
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
public data class CliScheduleDeleteOutput(
    @SerialName("schedule_id") public val scheduleId: Long,
    public val deleted: Boolean,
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
    @SerialName("latest_index") val latestIndex: Long,
    @SerialName("revert_clock") val revertClock: Long,
    val lifecycle: SessionLifecycle? = null,
    val now: String,
    @SerialName("context_window") val contextWindow: CliContextWindowSummary? = null,
)

@Serializable
internal data class CliContextWindowSummary(
    @SerialName("effective_window_tokens") val effectiveWindowTokens: Long? = null,
    @SerialName("used_tokens") val usedTokens: Long? = null,
    @SerialName("remaining_tokens") val remainingTokens: Long? = null,
    @SerialName("remaining_percent") val remainingPercent: Int? = null,
)

@Serializable
internal data class CliMcpServerSummary(
    val state: McpManagedServerState,
    val owner: String = state.owner.cliOwner(),
    @SerialName("reserved_name_conflict") val reservedNameConflict: Boolean,
)

@Serializable
internal data class CliMcpServerDetail(
    val state: McpManagedServerState,
    val owner: String = state.owner.cliOwner(),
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
    val providers: List<JsonObject>,
)

@Serializable
internal data class CliProviderDeleteOutput(
    @SerialName("provider_id") val providerId: String,
    val deleted: Boolean,
)

@Serializable
internal data class CliResourceScopeTransferOutput(
    val resource: ResourceRef,
    val owner: ResourceOwner,
)

@Serializable
internal data class CliHookRow(
    val scope: String,
    val name: String,
    @SerialName("env_name") val envName: String?,
    @SerialName("env_status") val envStatus: String,
    val enabled: Boolean,
    val command: String,
)

@Serializable
internal data class CliHookMutationResult(
    val scope: String,
    val name: String,
    @SerialName("env_name") val envName: String? = null,
    val removed: Boolean = false,
)

public class CliOperationRejected(public val code: String, public val diagnostic: String) : Exception(diagnostic)
