package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpAskUserAnswer
import io.github.stream29.kodex.acp.contract.AcpAskUserArgs
import io.github.stream29.kodex.acp.contract.AcpAskUserEntry
import io.github.stream29.kodex.acp.contract.AcpCommitDirection
import io.github.stream29.kodex.acp.contract.AcpCommitPage
import io.github.stream29.kodex.acp.contract.AcpCommitType
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpEventPage
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.AcpProvider
import io.github.stream29.kodex.acp.contract.AcpReadView
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStreamEvent
import io.github.stream29.kodex.acp.contract.AcpSessionSummary
import io.github.stream29.kodex.acp.contract.AcpSourceConfig
import io.github.stream29.kodex.acp.contract.AcpSubmitReceipt
import io.github.stream29.kodex.acp.contract.AcpSubmitResult
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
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
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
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
    public val acp: AcpBusiness
        get() = error("ACP business is unavailable.")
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
    public suspend fun getModels(): List<ModelInfo>
    public fun getModelsFlow(): Flow<List<ModelInfo>>
    public suspend fun getModelCatalogStatus(): ModelCatalogStatus
    public suspend fun refreshModelCatalog(): ModelCatalogRefreshResult
    public suspend fun getAuthentication(): SettingsAuthenticationState
    public fun getAuthenticationFlow(): Flow<SettingsAuthenticationState>
    public suspend fun getAccountUsage(): SettingsAccountUsageState
    public fun getAccountUsageFlow(): Flow<SettingsAccountUsageState>
    public suspend fun refreshAccountUsage()
    public suspend fun consumeUsageReset(creditId: String): CodexRateLimitResetOutcome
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
    public suspend fun removeAuthentication(credentialId: String)
    public suspend fun listOpenAiCredentials(): List<CloudOpenAiCredentialSummary>
    public fun getOpenAiCredentialsFlow(): Flow<List<CloudOpenAiCredentialSummary>>
    public suspend fun renameOpenAiCredential(id: String, label: String): CloudOpenAiCredentialSummary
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
    public suspend fun getSessionEnvironmentId(rootAgentId: AgentId): String
    public fun getSessionGroupsNonceFlow(): Flow<Long>
    public suspend fun listSessionGroups(): List<SessionGroupSummary>
    public fun getSessionGroupNonceFlow(cwd: String?, environmentId: String = ""): Flow<Long>
    public suspend fun listSessionsInGroup(
        cwd: String?, includeArchived: Boolean, limit: Int? = null, environmentId: String = "",
    ): SessionGroupPage
    public suspend fun isRootAgent(agentId: AgentId): Boolean
    public suspend fun createSession(cwd: String, environmentId: String): AgentId
    public suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult
    public suspend fun queryAgentSql(sql: String): AgentSqlQueryResult
    public suspend fun getAgentSqlSchema(): AgentSqlSchemaResult
    public suspend fun createSchedule(agentId: AgentId, trigger: ScheduleTriggerSpec, description: String): ScheduleRecord
    public suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord>
    public suspend fun createAcpSessionSchedule(
        acpSessionId: AcpSessionId,
        trigger: ScheduleTriggerSpec,
        description: String,
    ): ScheduleRecord
    public suspend fun listAcpSessionSchedules(acpSessionId: AcpSessionId): List<ScheduleRecord>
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
    public suspend fun runGlobalWebSearch(commands: SearchCommands, model: String? = null): SearchResponse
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
    public suspend fun compareAndSetSettings(agentId: AgentId, expect: KodexAgentSettings, update: KodexAgentSettings): Boolean
    public suspend fun getWorkspace(agentId: AgentId): AgentWorkspaceSnapshot =
        error("Workspace read is unavailable.")
    public suspend fun compareAndSetWorkspace(
        agentId: AgentId, expect: AgentWorkspaceSnapshot, update: AgentWorkspaceSnapshot,
    ): AgentWorkspaceUpdateResult = error("Workspace update is unavailable.")
    public suspend fun getState(agentId: AgentId): AgentStateSnapshot
    public fun getStateFlow(agentId: AgentId): Flow<AgentStateSnapshot>
    /** Append-only text for this exact field from a UTF-8 byte offset; EOF is not business completion. */
    public fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt): Flow<String>
    public suspend fun submit(agentId: AgentId, content: List<ContentItem>, expectedInvocationId: String? = null)
    public suspend fun submitAskUserAnswer(agentId: AgentId, askId: AskId, response: RequestUserInputResponse)
    public suspend fun getPendingSteer(agentId: AgentId): List<AgentCommit.Steerable>
    public fun getPendingSteerFlow(agentId: AgentId): Flow<List<AgentCommit.Steerable>>
    public suspend fun createAskUser(agentId: AgentId, arguments: RequestUserInputArgs): AskUserEntry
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
}

/**
 * Parallel ACP Session Remote Control business capabilities (`P01`..`P23`).
 * Completely independent from built-in [AgentBusiness] and `agent_commits`.
 */
public interface AcpBusiness {
    /** Current catalog revision followed by invalidations. Re-read the catalog on each revision. */
    public fun streamCatalogNonce(): Flow<Long> =
        throw UnsupportedOperationException("ACP catalog streaming is not supported by this implementation.")

    /** Current accumulated text, then appended chunks until this key is finalized. */
    public fun followText(textKey: String): Flow<String> =
        throw UnsupportedOperationException("ACP text streaming is not supported by this implementation.")

    public suspend fun listEnvironments(): List<AcpEnvironmentSummary>
    public suspend fun listConfigs(): List<AcpSourceConfig>
    public suspend fun upsertConfig(provider: AcpProvider, defaults: Map<String, String>): AcpSourceConfig
    public suspend fun listClientConfigs(): List<AcpClientConfig> =
        throw UnsupportedOperationException("ACP client profiles are not supported by this implementation.")
    public suspend fun upsertClientConfig(
        id: String? = null,
        name: String,
        environmentId: String,
        command: String,
        args: List<String> = emptyList(),
        defaults: Map<String, String> = emptyMap(),
    ): AcpClientConfig = throw UnsupportedOperationException("ACP client profiles are not supported by this implementation.")
    public suspend fun deleteClientConfig(id: String): Boolean =
        throw UnsupportedOperationException("ACP client profiles are not supported by this implementation.")
    public suspend fun probeClientConfigOptions(id: String, cwd: String? = null): AcpClientConfig =
        throw UnsupportedOperationException("ACP client profiles are not supported by this implementation.")
    public suspend fun listSessions(
        environmentName: String? = null,
        includeArchived: Boolean = false,
    ): List<AcpSessionSummary>
    public suspend fun spawnSession(
        environmentName: String? = null,
        provider: AcpProvider = AcpProvider.Agy,
        cwd: String,
        configOverrides: Map<String, String> = emptyMap(),
        initialParts: List<AcpPromptPart>? = null,
    ): AcpSessionSummary
    /** The profile supplies the environment. If [environmentName] is given, it must match. */
    public suspend fun spawnSession(
        environmentName: String? = null,
        provider: AcpProvider = AcpProvider.Agy,
        cwd: String,
        configOverrides: Map<String, String> = emptyMap(),
        initialParts: List<AcpPromptPart>? = null,
        clientConfigId: String? = null,
    ): AcpSessionSummary {
        if (clientConfigId != null) throw UnsupportedOperationException("ACP client profiles are not supported by this implementation.")
        return spawnSession(environmentName, provider, cwd, configOverrides, initialParts)
    }
    public suspend fun getSession(sessionId: AcpSessionId): AcpSessionSummary
    public suspend fun readEvents(
        sessionId: AcpSessionId,
        afterSeq: Int? = null,
        beforeSeq: Int? = null,
        limit: Int = 100,
        view: AcpReadView = AcpReadView.Full,
    ): AcpEventPage
    /** Counts matching commits in a closed interval without reading their payloads. */
    public suspend fun countCommitsIn(
        sessionId: AcpSessionId,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AcpCommitType>,
    ): Int = throw UnsupportedOperationException("ACP commit counts are not supported by this implementation.")
    /** Reads from the selected end of a closed interval, returning ascending commit indices. */
    public suspend fun queryCommits(
        sessionId: AcpSessionId,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AcpCommitType>,
        direction: AcpCommitDirection,
        limit: Int,
    ): AcpCommitPage = throw UnsupportedOperationException("ACP commit queries are not supported by this implementation.")
    /** Declares synchronous delivery at creation so answering can race safely with starting the wait. */
    public suspend fun createAcpAskUser(
        sessionId: AcpSessionId,
        args: AcpAskUserArgs,
        waitForAnswer: Boolean = false,
    ): AcpAskUserEntry = throw UnsupportedOperationException("ACP questions are not supported by this implementation.")
    public suspend fun submitAcpAskUserAnswer(
        sessionId: AcpSessionId,
        askId: Int,
        answers: AcpAskUserAnswer,
    ): AcpAskUserEntry = throw UnsupportedOperationException("ACP questions are not supported by this implementation.")
    /** Watches a single question for its durable answer; may also be called after it was answered. */
    public suspend fun awaitAcpAskUserAnswer(
        sessionId: AcpSessionId,
        askId: Int,
    ): AcpAskUserAnswer = throw UnsupportedOperationException("ACP questions are not supported by this implementation.")
    public fun streamSession(sessionId: AcpSessionId, afterSeq: Int? = null): Flow<AcpSessionStreamEvent>
    /** Legacy submit: a running session queues the prompt. */
    public suspend fun submitPrompt(sessionId: AcpSessionId, parts: List<AcpPromptPart>): AcpSubmitResult
    public suspend fun submitPrompt(
        sessionId: AcpSessionId,
        parts: List<AcpPromptPart>,
        commandId: String,
    ): AcpSubmitReceipt = throw UnsupportedOperationException("ACP prompt commands are not supported by this implementation.")
    public suspend fun getSubmitReceipt(sessionId: AcpSessionId, commandId: String): AcpSubmitReceipt? = null
    public suspend fun getLatestHandoff(sessionId: AcpSessionId): AcpSubmitReceipt? = null
    public suspend fun stopSession(sessionId: AcpSessionId)
    /** Renews an ACP session's residency TTL and asynchronously prewarms attachment when online. */
    public suspend fun keepSessionAlive(sessionId: AcpSessionId) {}
    public suspend fun setSessionConfig(
        sessionId: AcpSessionId,
        configId: String,
        value: String,
    ): AcpSessionSummary
    public suspend fun renameSession(sessionId: AcpSessionId, title: String): AcpSessionSummary
    public suspend fun setArchived(sessionId: AcpSessionId, archived: Boolean): AcpSessionSummary
    public suspend fun deleteSession(sessionId: AcpSessionId): Boolean
    public suspend fun queryAcpSql(sql: String): AgentSqlQueryResult
    public suspend fun getAcpSqlSchema(): AgentSqlSchemaResult
}
