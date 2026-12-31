package io.github.stream29.kodex.cli.contract

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.RecordedLlmConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.contract.AgentSqlQueryResult
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.backend.http.CliOperationOutcome
import io.github.stream29.kodex.cli.usage.contract.CliHookSection
import io.github.stream29.kodex.cli.usage.contract.CliScope
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentNameMatch
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.rpc.contract.http.ResourceRef
import io.github.stream29.kodex.rpc.models.AgentCommitsPage
import io.github.stream29.kodex.rpc.models.AgentListPage
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaWireOutcome
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AgentStatusSnapshotProjection
import io.github.stream29.kodex.rpc.models.AskUserReceipt
import io.github.stream29.kodex.rpc.models.AwaitEventWaitResult
import io.github.stream29.kodex.rpc.models.CompactResult
import io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand
import io.github.stream29.kodex.rpc.models.EnvironmentRevokeReceipt
import io.github.stream29.kodex.rpc.models.EnvironmentShellCatalog
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalDetails
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.models.GenerateImageResult
import io.github.stream29.kodex.rpc.models.OrchestratedSpawnResult
import io.github.stream29.kodex.rpc.models.ResourceScopeTransferReceipt
import io.github.stream29.kodex.rpc.models.RootSpawnOutcome
import io.github.stream29.kodex.rpc.models.SaveUserNotificationHookReceipt
import io.github.stream29.kodex.rpc.models.SessionArchiveReceipt
import io.github.stream29.kodex.rpc.models.SessionSpawnRejection
import io.github.stream29.kodex.rpc.models.SessionSummaryItem
import io.github.stream29.kodex.rpc.models.SettingChoice
import io.github.stream29.kodex.rpc.models.SharedSettingsSnapshot
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.UserNotificationHook
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlin.time.Duration

@Serializable
public data class CliEnvironmentListRow(
    @SerialName("env_name") public val envName: String?,
    public val owner: String,
    public val status: String,
    @SerialName("cwd_unusable_reason") public val cwdUnusableReason: String? = null,
)

@Serializable
public data class CliEnvironmentConnectOutput(
    @SerialName("unix_command") public val unixCommand: String,
    @SerialName("windows_command") public val windowsCommand: String,
    @SerialName("expires_at") public val expiresAt: String,
    @SerialName("display_name") public val displayName: String? = null,
    public val foreground: Boolean = false,
) {
    override fun toString(): String =
        "CliEnvironmentConnectOutput(unixCommand=<redacted>, windowsCommand=<redacted>, expiresAt=$expiresAt, displayName=$displayName, foreground=$foreground)"
}

@Serializable
public data class CliEnvironmentRenameOutput(
    @SerialName("env_name") public val envName: String,
    public val status: String,
)

@Serializable
public data class CliEnvironmentRemoveOutput(
    @SerialName("env_name") public val envName: String,
    public val removed: Boolean,
)

@Serializable
public data class CliEnvironmentTerminalKillOutput(
    public val ref: ScriptRunRef,
    public val terminated: Boolean,
)

/** Text projection for the existing CLI JSON-lines output (not the G67 wire model). */
@Serializable
public data class CliTerminalFollowLine(
    public val ref: ScriptRunRef,
    public val status: String,
    public val exitCode: Int? = null,
    public val offset: ULong,
    public val nextOffset: ULong,
    public val totalByteCount: ULong,
    public val text: String,
)

public data class RenderedTerminalSlice(
    public val offset: ULong,
    public val nextOffset: ULong,
    public val text: String,
    public val pending: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is RenderedTerminalSlice) return false
        return offset == other.offset &&
            nextOffset == other.nextOffset &&
            text == other.text &&
            pending.contentEquals(other.pending)
    }

    override fun hashCode(): Int {
        var result = offset.hashCode()
        result = 31 * result + nextOffset.hashCode()
        result = 31 * result + text.hashCode()
        result = 31 * result + (pending?.contentHashCode() ?: 0)
        return result
    }
}

@Serializable
public data class CliScheduleDeleteOutput(
    @SerialName("schedule_id") public val scheduleId: Long,
    public val deleted: Boolean,
)

@Serializable
public data class CliManagedScheduleEntry(
    public val record: ScheduleRecord,
    @SerialName("root_agent_id") public val rootAgentId: AgentId? = null,
    @SerialName("session_name") public val sessionName: String? = null,
    public val cwd: String? = null,
    @SerialName("environment_id") public val environmentId: String = "",
)

@Serializable
public data class CliSessionCatalogOutput(public val items: List<CliSessionCatalogRow>)

@Serializable
public data class CliSessionCatalogRow(
    @SerialName("root_agent_id") public val rootAgentId: AgentId,
    public val name: String?,
    public val lifecycle: SessionLifecycle = SessionLifecycle.Active,
    @SerialName("has_error") public val hasError: Boolean = false,
    public val running: Boolean,
    @SerialName("is_active") public val isActive: Boolean,
    @SerialName("created_at") public val createdAt: String?,
    @SerialName("updated_at") public val updatedAt: String?,
)

@Serializable
public data class CliAgentStatusOutput(
    @SerialName("agent_id") public val agentId: AgentId,
    @SerialName("session_type") public val sessionType: String,
    public val name: String,
    public val cwd: String,
    @SerialName("runner_kind") public val runnerKind: String,
    @SerialName("llm_config") public val llmConfig: RecordedLlmConfig,
    public val state: AgentStateValue,
    @SerialName("turn_clock") public val turnClock: Long = 0L,
    @SerialName("current_stop_event_id") public val currentStopEventId: String? = null,
    @SerialName("last_stop_event_id") public val lastStopEventId: String? = null,
    @SerialName("next_stop_event_id") public val nextStopEventId: String? = null,
    @SerialName("completion_event_id") public val completionEventId: String? = null,
    @SerialName("latest_index") public val latestIndex: Long,
    @SerialName("revert_clock") public val revertClock: Long,
    public val lifecycle: SessionLifecycle? = null,
    public val now: String,
    @SerialName("context_window") public val contextWindow: CliContextWindowSummary? = null,
)

@Serializable
public data class CliContextWindowSummary(
    @SerialName("effective_window_tokens") public val effectiveWindowTokens: Long? = null,
    @SerialName("used_tokens") public val usedTokens: Long? = null,
    @SerialName("remaining_tokens") public val remainingTokens: Long? = null,
    @SerialName("remaining_percent") public val remainingPercent: Int? = null,
)

@Serializable
public data class CliMcpServerSummary(
    public val state: McpManagedServerState,
    public val owner: String,
    @SerialName("reserved_name_conflict") public val reservedNameConflict: Boolean,
)

@Serializable
public data class CliMcpServerDetail(
    public val state: McpManagedServerState,
    public val owner: String,
    @SerialName("reserved_name_conflict") public val reservedNameConflict: Boolean,
    public val tools: List<McpCatalogTool>,
)

@Serializable
public data class CliMcpAddOutput(
    public val name: String,
    public val transport: String,
    public val enabled: Boolean,
    @SerialName("env_name") public val envName: String? = null,
    @SerialName("oauth_enabled") public val oauthEnabled: Boolean? = null,
)

@Serializable
public data class CliMcpRemoveOutput(
    public val name: String,
    public val removed: Boolean,
)

@Serializable
public data class CliMcpLogoutOutput(
    public val name: String,
    @SerialName("logged_out") public val loggedOut: Boolean,
)

@Serializable
public data class CliMcpLoginOutput(
    public val name: String,
    public val status: String,
)

@Serializable
public data class CliProviderLoginOutput(
    public val status: String,
    @SerialName("relogin_provider_id") public val reloginProviderId: String? = null,
)

@Serializable
public data class CliProviderListOutput(
    @SerialName("tool_routing") public val toolRouting: ToolRoutingSettings,
    @SerialName("default_provider_id") public val defaultProviderId: String? = null,
    public val items: List<JsonObject>,
)

@Serializable
public data class CliProviderDeleteOutput(
    @SerialName("provider_id") public val providerId: String,
    public val deleted: Boolean,
)

@Serializable
public data class CliResourceScopeTransferOutput(
    public val resource: ResourceRef,
    public val owner: ResourceOwner,
)

@Serializable
public data class CliHookRow(
    public val scope: String,
    public val name: String,
    @SerialName("env_name") public val envName: String?,
    @SerialName("env_status") public val envStatus: String,
    public val enabled: Boolean,
    public val command: String,
)

@Serializable
public data class CliHookMutationResult(
    public val scope: String,
    public val name: String,
    @SerialName("env_name") public val envName: String? = null,
    public val removed: Boolean = false,
)

public expect fun EnvironmentStatus.cliWireName(): String

public expect fun projectCliEnvironments(environments: List<EnvironmentDescriptor>): List<CliEnvironmentListRow>

public expect fun resolveCliEnvironmentByName(
    environments: List<EnvironmentDescriptor>,
    requestedName: String,
): EnvironmentDescriptor

public expect fun resolveCliEnvironmentMatch(
    match: EnvironmentNameMatch,
    requestedName: String,
): EnvironmentDescriptor

/** Projects G36 environment descriptors into the `acp envs` operation result object. */
public expect fun projectAcpEnvironmentsResult(environments: List<EnvironmentDescriptor>): JsonObject

/** Projects server-side ACP environment summaries paired with environment descriptors. */
public expect fun projectAcpEnvironmentsFromSummaries(
    summaries: List<AcpEnvironmentSummary>,
    environments: List<EnvironmentDescriptor>,
): JsonObject

public expect fun projectAcpClientListResult(configs: List<AcpClientConfig>): JsonObject

public expect fun projectAcpClientResult(config: AcpClientConfig): JsonObject

public expect fun projectAcpClientDeleteResult(id: String, deleted: Boolean): JsonObject

public expect fun projectAcpClientUsageOutput(
    id: String,
    owner: String,
    state: AcpAccountUsageState,
    cached: Boolean,
): CliRenderedOutput

public expect fun projectSessionArchiveResult(receipt: SessionArchiveReceipt): JsonObject

public expect fun projectSessionDeleteResult(rootAgentId: AgentId, deleted: Boolean): JsonObject

public expect fun projectSessionRenameResult(rootAgentId: AgentId, name: String): JsonObject

public expect fun projectAgentRenameResult(agentId: AgentId, name: String): JsonObject

public expect fun projectTurnControlAcceptedResult(agentId: AgentId, receipt: TurnControlAccepted): JsonObject

public expect fun projectCompactionStatusResult(agentId: AgentId, result: CompactResult): JsonObject

public expect fun projectAskUserEntryJson(
    agentId: AgentId,
    entry: AskUserEntry,
    currentRevertClock: RevertClock,
): JsonObject

public expect fun projectProviderDeleteResult(providerId: String, deleted: Boolean): JsonObject

public expect fun projectProviderTestOutput(result: TestProviderConnectionResult): CliRenderedOutput

public expect fun projectProviderModelsRefreshResult(result: ModelCatalogRefreshResult): JsonObject

public expect fun projectProviderCatalogEntryResult(entry: ProviderCatalogEntry): JsonObject

public expect fun projectResourceScopeTransferResult(
    resource: ResourceRef,
    owner: ResourceOwner,
): JsonObject

public expect fun projectScheduleDeleteResult(scheduleId: Long, deleted: Boolean = true): JsonObject

public expect fun projectScriptKillResult(ref: ScriptRunRef, terminated: Boolean = true): JsonObject

public expect fun projectScriptRunOutputResult(result: EnvironmentTerminalOutputResult): JsonObject

public expect fun projectScriptRunSummary(summary: EnvironmentTerminalSummary): JsonObject

public expect fun projectScriptRunDetails(details: EnvironmentTerminalDetails): JsonObject

public expect fun projectScriptRunsResult(runs: List<EnvironmentTerminalSummary>): JsonObject

public expect fun projectEnvironmentShellCatalogResult(
    catalog: EnvironmentShellCatalog,
    owner: String,
): JsonObject

/**
 * Renders an already-aligned [StdoutSlice] into valid UTF-8 text while preserving head/tail
 * omission gaps and holding back valid-so-far incomplete trailing UTF-8 code points while more
 * bytes can arrive.
 */
public expect fun renderUtf8SafeTerminalSlice(
    slice: StdoutSlice,
    terminalRunning: Boolean,
): RenderedTerminalSlice

public expect fun formatCliTerminalFollowLine(
    frame: EnvironmentTerminalOutputFrame,
    rendered: RenderedTerminalSlice,
): String

// --- Additional grounded business DTO projections shared by native CLI and server ---

public expect fun projectAcpAddProbeFailureOutput(
    savedClientId: String,
    code: String,
    detail: String? = null,
    outcome: CliOperationOutcome = CliOperationOutcome.Failed,
    statusCode: Int = 200,
): CliRenderedOutput

public expect fun projectEnvironmentConnectResult(command: EnvironmentConnectCommand): JsonObject

public expect fun projectEnvironmentRenameResult(updated: EnvironmentDescriptor): JsonObject

public expect fun projectEnvironmentRemoveResult(envName: String, removed: Boolean): JsonObject

public expect fun projectEnvironmentRemoveReceiptResult(receipt: EnvironmentRevokeReceipt): JsonObject

/**
 * Projects [ResourceScopeTransferReceipt] to the CLI transfer result object, emitting `env_name`
 * only when [ResourceScopeTransferReceipt.selectedEnvironmentName] is non-null.
 */
public expect fun projectResourceScopeTransferReceiptResult(receipt: ResourceScopeTransferReceipt): JsonObject

public expect fun projectSessionListResult(items: List<SessionSummaryItem>): JsonObject

public expect fun projectSessionSpawnRejection(reason: SessionSpawnRejection): CliOperationRejected

public expect fun projectSubagentSpawnRejection(reason: SubagentSpawnRejection): CliOperationRejected

public expect fun projectRootSpawnOutcomeOutput(outcome: RootSpawnOutcome): CliRenderedOutput

public expect fun projectSubagentSpawnResultOutput(result: SubagentSpawnResult): CliRenderedOutput

public expect fun projectOrchestratedSpawnOutput(result: OrchestratedSpawnResult): CliRenderedOutput

public expect fun projectAgentListResult(
    page: AgentListPage,
    environments: List<EnvironmentDescriptor> = emptyList(),
): JsonObject

public expect fun projectAgentReadResult(
    agentId: AgentId,
    page: AgentCommitsPage,
): JsonObject

/**
 * Projects [AgentStatusSnapshotProjection] (`A77`) to the CLI `agent status` payload, omitting
 * `lifecycle` when `snapshot.lifecycle == null` and computing `context_window` when catalogs match.
 */
public expect fun projectAgentStatusResult(
    snapshot: AgentStatusSnapshotProjection,
    catalogs: List<ProviderCatalogEntry> = emptyList(),
    environments: List<EnvironmentDescriptor> = emptyList(),
): JsonObject

/**
 * Projects [AgentStatusSnapshotProjection] (`A77`) to the CLI `agent config get` payload, omitting
 * ACP-only `frozen_default_model` and `config_options` when null or empty.
 */
public expect fun projectAgentConfigGetResult(
    snapshot: AgentStatusSnapshotProjection,
    environments: List<EnvironmentDescriptor> = emptyList(),
    frozenDefaultModel: String? = null,
    configOptions: List<AcpConfigOption> = emptyList(),
): JsonObject

public expect fun projectAgentStopOutput(
    agentId: AgentId,
    result: StopResult,
): CliRenderedOutput

public expect fun projectAgentThrowOutput(
    agentId: AgentId,
    result: StopResult,
): CliRenderedOutput

public expect fun projectAgentForkResult(forkedRootAgentId: AgentId): JsonObject

public expect fun projectAgentSqlSchemaOutput(outcome: AgentSqlSchemaWireOutcome): CliRenderedOutput

public expect fun projectAgentSqlQueryOutput(
    result: AgentSqlQueryResult,
    phase: String = "query",
    statusCode: Int? = null,
): CliRenderedOutput

public expect fun projectAskUserReceiptJson(receipt: AskUserReceipt): JsonObject

public expect fun projectAskListOutput(receipts: List<AskUserReceipt>): CliRenderedOutput

public expect fun projectAskAnswerResult(
    agentId: AgentId,
    answered: AskUserEntry,
): JsonObject

public expect fun projectAskWaitOutput(response: RequestUserInputResponse): CliRenderedOutput

public expect fun projectEventOutcomeOutput(outcome: EventOutcome): CliRenderedOutput

public expect fun projectEventAwaitOutput(result: AwaitEventWaitResult): CliRenderedOutput

public expect fun projectHookListOutput(
    sectionHooks: List<Pair<CliHookSection, List<UserNotificationHook>>>,
    environments: List<EnvironmentDescriptor>,
): CliRenderedOutput

public expect fun projectHookAddResult(
    section: CliHookSection,
    name: String,
    envName: String?,
): JsonObject

public expect fun projectHookAddReceiptResult(
    section: CliHookSection,
    receipt: SaveUserNotificationHookReceipt,
): JsonObject

public expect fun projectHookRemoveOutput(
    section: CliHookSection,
    name: String,
    removed: Boolean,
): CliRenderedOutput

public expect fun projectGenerateImageOutput(result: GenerateImageResult): CliRenderedOutput

public expect fun projectProviderSummaryResult(provider: ProviderSummary): JsonObject

public expect fun projectProviderListResult(
    settings: SharedSettingsSnapshot,
    providers: List<ProviderSummary>,
): JsonObject

public expect fun projectToolRoutingSettingsResult(settings: SharedSettingsSnapshot): JsonObject

public expect fun projectProviderRoutingPatchResult(
    webSearchProvider: SettingChoice<String>,
    imageProvider: SettingChoice<String>,
): JsonObject

public expect fun projectProviderLoginResult(
    reloginProviderId: String? = null,
    status: String = "committed",
): JsonObject

public expect fun projectMcpListOutput(servers: List<McpManagedServerState>): CliRenderedOutput

public expect fun projectMcpStatusResult(
    state: McpManagedServerState,
    tools: List<McpCatalogTool>,
): JsonObject

public expect fun projectMcpAddResult(
    name: String,
    transport: String,
    enabled: Boolean,
    envName: String? = null,
    oauthEnabled: Boolean? = null,
): JsonObject

public expect fun projectMcpRemoveResult(
    name: String,
    removed: Boolean = true,
): JsonObject

public expect fun projectMcpManagedServerStateResult(state: McpManagedServerState): JsonObject

public expect fun projectMcpLogoutResult(
    name: String,
    loggedOut: Boolean = true,
): JsonObject

public expect fun projectMcpLoginResult(
    name: String,
    status: String = "committed",
): JsonObject

public expect fun projectMcpAddOAuthFailureOutput(
    serverName: String,
    code: String,
    message: String,
    phase: String,
    outcome: CliOperationOutcome,
    statusCode: Int = 200,
): CliRenderedOutput

public expect fun projectDynamicMcpServerHelpOutput(
    server: String,
    tools: List<McpCatalogTool>,
): CliRenderedOutput

public expect fun projectDynamicMcpToolHelpOutput(
    server: String,
    tool: McpCatalogTool,
    options: CliParseOptions = CliParseOptions(allowStdin = true),
): CliRenderedOutput

public expect fun projectDynamicMcpCallOutput(result: CallToolResult): CliRenderedOutput

public expect fun formatUnavailableMcpServerDiagnostic(
    serverName: String,
    state: McpManagedServerState?,
    allServers: List<McpManagedServerState>,
    connectTimeout: Duration,
): String

public expect fun projectScheduleRecordResult(record: ScheduleRecord): JsonObject

public expect fun projectAgentSchedulesOutput(records: List<ScheduleRecord>): CliRenderedOutput

public expect fun projectAllSchedulesOutput(entries: List<ManagedScheduleEntry>): CliRenderedOutput

public expect fun projectScheduleDeleteOutput(
    scheduleId: Long,
    deleted: Boolean,
): CliRenderedOutput

public expect fun projectScriptReadOutput(slice: StdoutSlice): CliRenderedOutput

public expect fun projectSearchOutput(response: SearchResponse): CliRenderedOutput

public expect fun projectSettingsGetOutput(
    scope: CliScope,
    snapshot: SharedSettingsSnapshot,
    environments: List<EnvironmentDescriptor>,
): CliRenderedOutput

public expect fun projectSettingsSetOutput(saved: SharedSettingsSnapshot?): CliRenderedOutput

public expect fun projectSettingsEditRejectedOutput(rejected: CliSettingsEditRejected): CliRenderedOutput

public expect fun projectToolListOutput(dynamicCommands: List<DynamicMcpCommand>): CliRenderedOutput
