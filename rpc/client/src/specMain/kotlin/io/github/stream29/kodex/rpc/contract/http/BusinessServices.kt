package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.rpc.models.AgentReopenReceipt
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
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
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.flow.Flow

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
    /**
     * Lists directory metadata on the requested environment.
     * @throws BusinessCallException if the target rejects the read or cannot be reached (UNAVAILABLE).
     */
    public suspend fun listWorkspaceEntries(query: WorkspaceEntriesQuery): WorkspaceEntriesResult
    /**
     * Reads a preview on the requested environment and reports the original content revision when available.
     * @throws BusinessCallException if the target rejects the read or cannot be reached (UNAVAILABLE).
     */
    public suspend fun readWorkspaceFile(query: WorkspaceFileQuery): WorkspaceFileReadResult
    /**
     * Opens the original file at the same environment path as a preview. A lost reply must not trigger replay.
     * @throws BusinessCallException if the target rejects the request or cannot be reached (UNAVAILABLE).
     */
    public suspend fun openWorkspaceFileLocally(query: WorkspaceFileQuery): WorkspaceFileOpenLocalResult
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
    public suspend fun getAcpClientAccountUsage(clientId: String): AcpAccountUsageState
    public fun getAcpClientAccountUsageFlow(clientId: String): Flow<AcpAccountUsageState>
    public suspend fun refreshAcpClientAccountUsage(clientId: String, maxAgeSeconds: Long?)
    public suspend fun consumeProviderUsageReset(providerId: String, creditId: String): CodexRateLimitResetOutcome

    // --- ACP Client Profiles ---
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
    public suspend fun getEnvironments(): List<EnvironmentDescriptor>
    public fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>>
    public suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean
    public suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor
    public suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest): EnvironmentConnectCommand
    public suspend fun listEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog
    public suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog
    public suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog
    public suspend fun setEnvironmentDefaultShell(request: SetEnvironmentDefaultShellRequest): EnvironmentShellCatalog
    public suspend fun refreshEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog
    public fun unifiedSessionCatalogNonce(): Flow<Long>
    public suspend fun listSessionGroupHeads(): List<UnifiedSessionGroupSummary>
    public suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage
    public suspend fun listTaskSessions(query: UnifiedTasksQuery = UnifiedTasksQuery()): UnifiedTasksSnapshot

    /** Reads direct children and the immediate parent without opening an Agent. Refresh on [unifiedSessionCatalogNonce]. */
    public suspend fun listSubagents(agentId: AgentId, query: SubagentsQuery = SubagentsQuery()): SubagentsSnapshot =
        throw UnsupportedOperationException("Subagent catalog is not available.")
    public suspend fun isRootAgent(agentId: AgentId): Boolean
    public suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult
    public suspend fun queryAgentSql(sql: String): AgentSqlQueryResult
    public suspend fun getAgentSqlSchema(): AgentSqlSchemaResult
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
    public suspend fun forkAgentHistory(agentId: AgentId, untilExclusive: Int, expectedCacheNonce: Long): AgentId
    public suspend fun deleteSession(rootAgentId: AgentId): Boolean
    public suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    public suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    public suspend fun spawnEnvironmentTerminal(request: EnvironmentTerminalSpawnRequest): EnvironmentTerminalOutputResult
    public suspend fun listEnvironmentTerminals(
        environmentName: String? = null,
        agentId: AgentId? = null,
    ): List<EnvironmentTerminalSummary>
    public fun listEnvironmentTerminalsFlow(
        environmentName: String? = null,
        agentId: AgentId? = null,
    ): Flow<List<EnvironmentTerminalSummary>>
    public suspend fun getEnvironmentTerminalDetails(ref: EnvironmentTerminalRef): EnvironmentTerminalDetails
    public suspend fun readEnvironmentTerminalOutput(
        ref: EnvironmentTerminalRef,
        offset: ULong = 0uL,
        limit: UInt = UInt.MAX_VALUE,
    ): StdoutSlice
    /**
     * One ordered stream attempt starting at [offset]. A clean EOF completes the flow.
     * On a transient transport interruption, reopen at the last applied slice's `nextOffset`.
     */
    public fun followEnvironmentTerminalOutput(
        ref: EnvironmentTerminalRef,
        offset: ULong = 0uL,
    ): Flow<EnvironmentTerminalOutputFrame>
    public suspend fun writeEnvironmentTerminal(
        ref: EnvironmentTerminalRef,
        request: EnvironmentTerminalWriteRequest,
    ): EnvironmentTerminalOutputResult
    public suspend fun killEnvironmentTerminal(ref: EnvironmentTerminalRef)
}

/**
 * Exact-Agent capabilities. Observation does not extend residency. Cancelling a wait does not
 * roll back work accepted by the Agent owner; Stop is explicit and targets the current turn.
 */
public interface AgentBusiness {
    /** Subagent-only completion; root Sessions are rejected with `INVALID_REQUEST`. */
    public suspend fun completeAgent(
        agentId: AgentId,
        outcome: AgentCompletionOutcome = AgentCompletionOutcome.Success,
        reason: String? = null,
        expectedInvocationId: String? = null,
    )
    /** Subagent-only reopen; root Sessions are rejected with `INVALID_REQUEST`. */
    public suspend fun reopenAgent(agentId: AgentId): AgentReopenReceipt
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
    public suspend fun renameSession(agentId: AgentId, name: String)
    /** Returns the root session's persisted name, or null when it has not been named. */
    public suspend fun getSessionName(agentId: AgentId): String?
    public suspend fun getAcpConfigOptions(agentId: AgentId): List<AcpConfigOption>
    public fun getAcpConfigOptionsFlow(agentId: AgentId): Flow<List<AcpConfigOption>>
    public suspend fun getState(agentId: AgentId): AgentStateSnapshot
    public fun getStateFlow(agentId: AgentId): Flow<AgentStateSnapshot>
    /** Append-only text for this exact field from a UTF-8 byte offset; EOF is not business completion. */
    public fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt): Flow<String>
    public suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        expectedEpoch: RevertClock,
        response: RequestUserInputResponse,
    ): AskUserEntry
    /** Requests cancellation of the current turn; does not wait for the slot to clear. */
    public suspend fun cancelRunningTurn(agentId: AgentId)
    public fun observeControls(agentId: AgentId): Flow<ControlsSnapshot>
}
