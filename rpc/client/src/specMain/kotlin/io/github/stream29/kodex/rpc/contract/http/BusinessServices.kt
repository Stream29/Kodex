package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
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
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.json.JsonObject

/** Service ports borrow backend capabilities. There is no shared connection or generic invocation in this API. */
public interface FrontendBusiness {
    public val global: GlobalBusiness
    public val agent: AgentBusiness
}

/**
 * Application-wide business capabilities. A Flow initially gives the current value, then source
 * updates, not a replayable log. Collection owns only its subscription. CAS false is a known
 * mismatch; acknowledgement loss is never a false return or automatic write retry.
 */
public interface GlobalBusiness {
    public suspend fun listDeviceTokens(): List<AccessDeviceToken>
    public suspend fun createDeviceToken(request: CreateAccessDeviceToken): IssuedAccessDeviceToken
    public suspend fun revokeDeviceToken(id: String): Boolean
    public suspend fun listPasskeys(): List<AccessPasskey>
    public suspend fun deletePasskey(id: String): Boolean
    public suspend fun changeAccessPassword(request: ChangeAccessPassword): AccessPasswordChangeResult
    public suspend fun logoutAllBrowserSessions()
    public suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult
    public suspend fun listDirectories(query: DirectoryQuery): DirectoryListResult
    public suspend fun evaluateContextPaths(query: ContextPathQuery): ContextPathEvaluation
    public suspend fun getFrontendSettings(): CliFrontendSettings
    public fun getFrontendSettingsFlow(): Flow<CliFrontendSettings>
    public suspend fun compareAndSetFrontendSettings(expect: CliFrontendSettings, update: CliFrontendSettings): Boolean
    public suspend fun getSettings(): BackendSettings
    public fun getSettingsFlow(): Flow<BackendSettings>
    public suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean

    // --- Providers Registry, Per-Provider Catalog & Per-Provider Account Usage ---
    public suspend fun listProviders(): List<ProviderSummary>
    public fun getProvidersFlow(): Flow<List<ProviderSummary>>
    public suspend fun upsertCodexApiProvider(request: UpsertCodexApiProviderRequest): ProviderSummary
    public suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary
    public suspend fun deleteProvider(providerId: String): Boolean
    public suspend fun testProviderConnection(providerId: String): TestProviderConnectionResult
    public suspend fun getProviderCatalogs(): List<ProviderCatalogEntry>
    public fun getProviderCatalogsFlow(): Flow<List<ProviderCatalogEntry>>
    public suspend fun refreshProviderModelCatalog(providerId: String): ModelCatalogRefreshResult
    public suspend fun getProviderAccountUsage(providerId: String): SettingsAccountUsageState
    public fun getProviderAccountUsageFlow(providerId: String): Flow<SettingsAccountUsageState>
    public suspend fun refreshProviderAccountUsage(providerId: String)
    public suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome

    // --- ACP Client Profiles ---
    public suspend fun listAcpEnvironments(): List<AcpEnvironmentSummary>
    public suspend fun listAcpClientConfigs(): List<AcpClientConfig>
    public suspend fun upsertAcpClientConfig(
        id: String? = null,
        name: String,
        environmentId: String,
        command: String,
        args: List<String> = emptyList(),
        defaults: Map<String, String> = emptyMap(),
    ): AcpClientConfig
    public suspend fun deleteAcpClientConfig(id: String): Boolean
    public suspend fun probeAcpClientConfigOptions(id: String, cwd: String? = null): AcpClientConfig

    /** One start; a lost reply cannot be recovered by retrying start or looking up the target. */
    public suspend fun startOAuthAttempt(target: OAuthTarget): OAuthAttemptStarted
    /** Read the same ref; the terminal result is non-consuming. */
    public suspend fun getOAuthAttempt(ref: AttemptRef): OAuthAttemptState
    /** May end normally after a terminal value; on an incomplete read consult the same ref. */
    public fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState>
    /** Releases only preparation/pending callback; not accepted exchange or persistence. */
    public suspend fun releasePendingOAuthAttempt(ref: AttemptRef)
    /** Requests cancellation even after callback acceptance; never rolls back proven commits. */
    public suspend fun cancelOAuthAttempt(ref: AttemptRef)
    public suspend fun reportFrontendError(message: String?): FrontendErrorAdmission
    public suspend fun getMcpServers(): List<McpManagedServerState>
    public fun getMcpServersFlow(): Flow<List<McpManagedServerState>>
    public suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean): McpManagedServerState
    public suspend fun reconnectMcpServer(serverName: String)
    public suspend fun logoutMcpServer(serverName: String)
    public suspend fun getSessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry>
    public suspend fun getEnvironments(): List<EnvironmentDescriptor>
    public fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>>
    public suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean
    public suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor
    public suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest): EnvironmentConnectCommand
    public fun getSessionGroupsNonceFlow(): Flow<Long>
    public fun unifiedSessionCatalogNonce(): Flow<Long>
    public suspend fun listSessionGroupHeads(): List<UnifiedSessionGroupSummary>
    public suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage
    public suspend fun listTaskSessions(query: UnifiedTasksQuery = UnifiedTasksQuery()): UnifiedTasksSnapshot

    /** Reads direct children and the immediate parent without opening an Agent. Refresh on [unifiedSessionCatalogNonce]. */
    public suspend fun listSubagents(agentId: AgentId): SubagentsSnapshot =
        throw UnsupportedOperationException("Subagent catalog is not available.")
    public suspend fun listSessionGroups(): List<SessionGroupSummary>
    public fun getSessionGroupNonceFlow(cwd: String?, environmentId: String = ""): Flow<Long>
    public suspend fun listSessionsInGroup(
        cwd: String?, includeArchived: Boolean, limit: Int? = null, environmentId: String = "",
    ): SessionGroupPage
    public suspend fun isRootAgent(agentId: AgentId): Boolean
    public suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult
    public suspend fun queryAgentSql(sql: String): AgentSqlQueryResult
    public suspend fun getAgentSqlSchema(): AgentSqlSchemaResult
    public suspend fun createSchedule(agentId: AgentId, trigger: ScheduleTriggerSpec, description: String): ScheduleRecord
    public suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord>
    public suspend fun deleteSchedule(scheduleId: Long): Boolean
    /** Operator catalog of active schedules across all sessions. */
    public suspend fun listAllSchedules(): List<ManagedScheduleEntry>
    /** Emits the initial Operator catalog and subsequent distinct full snapshots. */
    public fun getSchedulesFlow(): Flow<List<ManagedScheduleEntry>>
    /** Updates the supplied fields without changing the target. */
    public suspend fun updateSchedule(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec? = null,
        description: String? = null,
    ): ScheduleRecord
    public suspend fun listMcpTools(): List<McpCatalogTool>
    /** Cancellation affects this invocation, not shared MCP clients or already effected work. */
    public suspend fun callMcpTool(
        serverName: String, toolName: String, arguments: JsonObject = JsonObject(emptyMap()),
    ): CallToolResult
    public suspend fun archiveSession(rootAgentId: AgentId)
    public suspend fun unarchiveSession(rootAgentId: AgentId)
    public suspend fun forkAgent(agentId: AgentId): AgentId
    public suspend fun forkAgentHistory(agentId: AgentId, untilExclusive: Int, expectedCacheNonce: Long): AgentId
    public suspend fun deleteSession(rootAgentId: AgentId): Boolean
    public suspend fun spawnEnvironmentTerminal(request: EnvironmentTerminalSpawnRequest): EnvironmentTerminalOutputResult
    public suspend fun listEnvironmentTerminals(
        environmentName: String? = null,
        agentId: AgentId? = null,
    ): List<EnvironmentTerminalSummary>
    public fun listEnvironmentTerminalsFlow(
        environmentName: String? = null,
        agentId: AgentId? = null,
    ): Flow<List<EnvironmentTerminalSummary>>
    public suspend fun getEnvironmentTerminalDetails(ref: EnvironmentTerminalRef): EnvironmentTerminalSummary
    public suspend fun readEnvironmentTerminalOutput(
        ref: EnvironmentTerminalRef,
        offset: ULong = 0uL,
        limit: UInt = UInt.MAX_VALUE,
    ): StdoutSlice
    public fun followEnvironmentTerminalOutput(
        ref: EnvironmentTerminalRef,
        offset: ULong = 0uL,
    ): Flow<EnvironmentTerminalFollowChunk>
    public suspend fun writeEnvironmentTerminal(
        ref: EnvironmentTerminalRef,
        request: EnvironmentTerminalWriteRequest,
    ): EnvironmentTerminalOutputResult
    /** One SSE attempt; callers own any retry and its remaining timeout. */
    public fun awaitEvents(request: AwaitEventsRequest): Flow<AwaitEventsResult>
    public suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef)
    public suspend fun runGlobalWebSearch(commands: SearchCommands): SearchResponse
    public suspend fun generateGlobalImage(arguments: ImageGenToolArguments): GeneratedImagePayload
}

/**
 * Exact-Agent capabilities. Observation does not extend residency. Cancelling a wait does not
 * roll back work accepted by the Agent owner; Stop is explicit and targets the current turn.
 */
public interface AgentBusiness {
    public suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult
    public suspend fun completeAgent(agentId: AgentId, expectedInvocationId: String? = null)
    public suspend fun keepAgentAlive(agentId: AgentId)
    public suspend fun getCacheNonce(agentId: AgentId): Long
    public fun getCacheNonceFlow(agentId: AgentId): Flow<Long>
    public suspend fun getLatestIndex(agentId: AgentId): Int
    public fun getLatestIndexFlow(agentId: AgentId): Flow<Int>
    public suspend fun countCommitsIn(
        agentId: AgentId, cacheNonce: Long, fromInclusive: Int, toInclusive: Int,
        types: Set<AgentCommitType> = AgentCommitType.All,
    ): Int
    public suspend fun getFirstCommitsIn(
        agentId: AgentId, cacheNonce: Long, fromInclusive: Int, toInclusive: Int,
        types: Set<AgentCommitType> = AgentCommitType.All, limit: Int = Int.MAX_VALUE,
    ): List<IndexedAgentCommit>
    public suspend fun getLastCommitsIn(
        agentId: AgentId, cacheNonce: Long, fromInclusive: Int, toInclusive: Int,
        types: Set<AgentCommitType> = AgentCommitType.All, limit: Int = Int.MAX_VALUE,
    ): List<IndexedAgentCommit>
    public suspend fun summarizeWorkIntervals(
        agentId: AgentId, cacheNonce: Long, ranges: List<WorkIntervalRange>,
    ): List<WorkIntervalSummary>
    public suspend fun compareAndSetSettings(agentId: AgentId, expect: KodexAgentSettings, update: KodexAgentSettings): Boolean
    public suspend fun getWorkspace(agentId: AgentId): AgentCwd =
        error("Workspace read is unavailable.")
    public suspend fun compareAndSetWorkspace(
        agentId: AgentId, expect: AgentCwd, update: AgentCwd,
    ): AgentWorkspaceUpdateResult = error("Workspace update is unavailable.")
    public suspend fun reconfigureAgentExecution(
        agentId: AgentId,
        request: ReconfigureAgentExecutionRequest,
    ): ReconfigureAgentExecutionResult
    public suspend fun renameSession(agentId: AgentId, name: String)
    public suspend fun getAcpConfigOptions(agentId: AgentId): List<AcpConfigOption>
    public fun getAcpConfigOptionsFlow(agentId: AgentId): Flow<List<AcpConfigOption>>
    public suspend fun setAcpConfigOption(agentId: AgentId, configId: String, value: String): List<AcpConfigOption>
    public suspend fun getState(agentId: AgentId): AgentStateSnapshot
    public fun getStateFlow(agentId: AgentId): Flow<AgentStateSnapshot>
    /** Append-only text for this exact field from a UTF-8 byte offset; EOF is not business completion. */
    public fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt): Flow<String>
    public suspend fun submit(agentId: AgentId, content: List<ContentItem>, expectedInvocationId: String? = null)
    public suspend fun submitAskUserAnswer(agentId: AgentId, askId: AskId, response: RequestUserInputResponse)
    public suspend fun getPendingSteer(agentId: AgentId): List<AgentCommit.Steerable>
    public fun getPendingSteerFlow(agentId: AgentId): Flow<List<AgentCommit.Steerable>>
    public suspend fun createAskUser(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode = AskUserDeliveryMode.SteerTurn,
    ): AskUserEntry
    public suspend fun awaitAskUserAnswer(agentId: AgentId, askId: AskId): RequestUserInputResponse
    public suspend fun runWebSearch(agentId: AgentId, commands: SearchCommands): SearchResponse
    public suspend fun generateImage(agentId: AgentId, arguments: ImageGenToolArguments): GeneratedImagePayload
    /** Waits for completion. Cancelling this wait does not request Stop. */
    public suspend fun resume(agentId: AgentId)
    /** A true return denotes acceptance, not completion. */
    public suspend fun requestResume(agentId: AgentId): Boolean
    public suspend fun forcedCompact(agentId: AgentId): Int
    public suspend fun clearPending(agentId: AgentId): Int
    public suspend fun revertHistory(agentId: AgentId, untilExclusive: Int, expectedCacheNonce: Long)
    public suspend fun getRunningTurn(agentId: AgentId): Boolean
    public fun getRunningTurnFlow(agentId: AgentId): Flow<Boolean>
    /** Requests cancellation of the current turn; does not wait for the slot to clear. */
    public suspend fun cancelRunningTurn(agentId: AgentId)
    public suspend fun submitControl(
        agentId: AgentId,
        command: TurnControl,
        expectedInvocationId: String? = null,
    ): ControlAdmission
    public fun observeControls(agentId: AgentId): Flow<ControlQueueSnapshot>
    public suspend fun getControlResult(agentId: AgentId, commandId: String): ControlResult?
    public suspend fun getControlLease(agentId: AgentId): AgentControlLease?
    public fun observeControlLease(agentId: AgentId): Flow<AgentControlLease?>
    public suspend fun stopTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId?): AgentControlStopResult
}
