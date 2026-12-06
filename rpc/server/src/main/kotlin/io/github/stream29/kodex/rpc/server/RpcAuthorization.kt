@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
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
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.mcp.contract.McpAuthenticationState
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpClientState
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
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.OAuthLoginEvent
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.BackendLocalCredentialRequired
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.io.files.Path
import kotlinx.serialization.json.JsonObject
import io.github.stream29.kodex.rpc.models.AccessDeviceToken
import io.github.stream29.kodex.rpc.models.AccessPasskey
import io.github.stream29.kodex.rpc.models.AccessPasswordChangeResult
import io.github.stream29.kodex.rpc.models.ChangeAccessPassword
import io.github.stream29.kodex.rpc.models.CreateAccessDeviceToken
import io.github.stream29.kodex.rpc.models.IssuedAccessDeviceToken

/**
 * Authenticated caller identity for RPC service adapters.
 */
public sealed interface RpcCallerIdentity {
    /** Full operator (`FrontendClient`) authenticated via Bearer token or browser session cookie. */
    public data class Operator(
        public val allowAgentSql: Boolean,
    ) : RpcCallerIdentity

    /**
     * Scoped in-memory `AgentCli` credential bound to one live execution host
     * `(boundAgentId, boundInvocationId, boundEnvironmentId)`.
     */
    public data class AgentCli(
        public val boundAgentId: AgentId,
        public val boundInvocationId: String,
        public val boundEnvironmentId: String,
    ) : RpcCallerIdentity

    /** A scoped credential whose exact live ACP bridge was verified before dispatch. */
    public data class AcpCli(
        public val boundAcpSessionId: AcpSessionId,
        public val boundEnvironmentId: String,
    ) : RpcCallerIdentity
}

/** Thrown when a caller attempts an RPC operation outside its explicit authorization policy. */
public class RpcAuthorizationDeniedException(
    message: String,
) : IllegalStateException(message)

/** Explicit default-deny authorization classification for every kRPC method. */
public enum class RpcMethodPolicy {
    /** Permitted only for `Operator` (`FrontendClient`). Denied for `AgentCli`. */
    OperatorOnly,

    /** Permitted only for `Operator(allowAgentSql = true)` (Bearer `FrontendClient`). Denied for Cookie & `AgentCli`. */
    OperatorBearerSqlOnly,

    /** Permitted for `Operator` and `AgentCli` (read-only metadata, redacted when applicable). */
    AgentCliAllowedReadOnly,

    /** Permitted for `Operator` and `AgentCli` (MCP discovery/call, redacted for `AgentCli`). */
    AgentCliAllowedMcp,

    /** Permitted for `Operator` and `AgentCli` (issue one-time environment connect onboarding command). */
    AgentCliAllowedEnvironmentConnect,

    /** Permitted for `Operator`, and for `AgentCli` strictly scoped to `(boundAgentId, boundInvocationId)`. */
    AgentCliOwnAgentScoped,

    /** Permitted for `Operator` and for either CLI only when the stored schedule target matches its binding. */
    CliOwnScheduleTargetScoped,
}

/** Exhaustive default-deny classification of every method on [GlobalRpc]. */
public val GlobalRpcAuthorizationMatrix: Map<String, RpcMethodPolicy> = mapOf(
    "listDeviceTokens" to RpcMethodPolicy.OperatorOnly,
    "createDeviceToken" to RpcMethodPolicy.OperatorOnly,
    "revokeDeviceToken" to RpcMethodPolicy.OperatorOnly,
    "listPasskeys" to RpcMethodPolicy.OperatorOnly,
    "deletePasskey" to RpcMethodPolicy.OperatorOnly,
    "changeAccessPassword" to RpcMethodPolicy.OperatorOnly,
    "logoutAllBrowserSessions" to RpcMethodPolicy.OperatorOnly,
    "validateDirectory" to RpcMethodPolicy.OperatorOnly,
    "listDirectories" to RpcMethodPolicy.OperatorOnly,
    "evaluateContextPaths" to RpcMethodPolicy.OperatorOnly,
    "getFrontendSettings" to RpcMethodPolicy.OperatorOnly,
    "getFrontendSettingsFlow" to RpcMethodPolicy.OperatorOnly,
    "compareAndSetFrontendSettings" to RpcMethodPolicy.OperatorOnly,
    "getSettings" to RpcMethodPolicy.OperatorOnly,
    "getSettingsFlow" to RpcMethodPolicy.OperatorOnly,
    "compareAndSetSettings" to RpcMethodPolicy.OperatorOnly,
    "getModels" to RpcMethodPolicy.AgentCliAllowedReadOnly,
    "getModelsFlow" to RpcMethodPolicy.AgentCliAllowedReadOnly,
    "getAuthentication" to RpcMethodPolicy.OperatorOnly,
    "getAuthenticationFlow" to RpcMethodPolicy.OperatorOnly,
    "getAccountUsage" to RpcMethodPolicy.OperatorOnly,
    "getAccountUsageFlow" to RpcMethodPolicy.OperatorOnly,
    "refreshAccountUsage" to RpcMethodPolicy.OperatorOnly,
    "consumeUsageReset" to RpcMethodPolicy.OperatorOnly,
    "startOAuthLogin" to RpcMethodPolicy.OperatorOnly,
    "reportFrontendError" to RpcMethodPolicy.OperatorOnly,
    "cancelOAuthLogin" to RpcMethodPolicy.OperatorOnly,
    "removeAuthentication" to RpcMethodPolicy.OperatorOnly,
    "listOpenAiCredentials" to RpcMethodPolicy.OperatorOnly,
    "getOpenAiCredentialsFlow" to RpcMethodPolicy.OperatorOnly,
    "renameOpenAiCredential" to RpcMethodPolicy.OperatorOnly,
    "getMcpServers" to RpcMethodPolicy.AgentCliAllowedMcp,
    "getMcpServersFlow" to RpcMethodPolicy.AgentCliAllowedMcp,
    "setMcpServerEnabled" to RpcMethodPolicy.OperatorOnly,
    "reconnectMcpServer" to RpcMethodPolicy.OperatorOnly,
    "logoutMcpServer" to RpcMethodPolicy.OperatorOnly,
    "getSessionCatalog" to RpcMethodPolicy.OperatorOnly,
    "getEnvironments" to RpcMethodPolicy.AgentCliAllowedReadOnly,
    "getEnvironmentsFlow" to RpcMethodPolicy.AgentCliAllowedReadOnly,
    "revokeEnvironment" to RpcMethodPolicy.OperatorOnly,
    "renameEnvironment" to RpcMethodPolicy.OperatorOnly,
    "createEnvironmentConnectCommand" to RpcMethodPolicy.AgentCliAllowedEnvironmentConnect,
    "getSessionEnvironmentId" to RpcMethodPolicy.OperatorOnly,
    "getSessionGroupsNonceFlow" to RpcMethodPolicy.OperatorOnly,
    "listSessionGroups" to RpcMethodPolicy.OperatorOnly,
    "getSessionGroupNonceFlow" to RpcMethodPolicy.OperatorOnly,
    "listSessionsInGroup" to RpcMethodPolicy.OperatorOnly,
    "isRootAgent" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "createSession" to RpcMethodPolicy.OperatorOnly,
    "spawnSession" to RpcMethodPolicy.OperatorOnly,
    "queryAgentSql" to RpcMethodPolicy.OperatorBearerSqlOnly,
    "getAgentSqlSchema" to RpcMethodPolicy.OperatorBearerSqlOnly,
    "createSchedule" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "listSchedules" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "deleteSchedule" to RpcMethodPolicy.CliOwnScheduleTargetScoped,
    "listAllSchedules" to RpcMethodPolicy.OperatorOnly,
    "getSchedulesFlow" to RpcMethodPolicy.OperatorOnly,
    "updateSchedule" to RpcMethodPolicy.CliOwnScheduleTargetScoped,
    "listMcpTools" to RpcMethodPolicy.AgentCliAllowedMcp,
    "callMcpTool" to RpcMethodPolicy.AgentCliAllowedMcp,
    "archiveSession" to RpcMethodPolicy.OperatorOnly,
    "unarchiveSession" to RpcMethodPolicy.OperatorOnly,
    "forkAgent" to RpcMethodPolicy.OperatorOnly,
    "forkAgentHistory" to RpcMethodPolicy.OperatorOnly,
    "deleteSession" to RpcMethodPolicy.OperatorOnly,
)

/** Exhaustive default-deny classification of every method on [AgentRuntimeRpc]. */
public val AgentRuntimeRpcAuthorizationMatrix: Map<String, RpcMethodPolicy> = mapOf(
    "spawnSubagent" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "completeAgent" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "keepAgentAlive" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "getCacheNonce" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "getCacheNonceFlow" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "getLatestIndex" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "getLatestIndexFlow" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "countCommitsIn" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "getFirstCommitsIn" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "getLastCommitsIn" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "compareAndSetSettings" to RpcMethodPolicy.OperatorOnly,
    "getState" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "getStateFlow" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "currentFlow" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "submit" to RpcMethodPolicy.OperatorOnly,
    "submitAskUserAnswer" to RpcMethodPolicy.OperatorOnly,
    "getPendingSteer" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "getPendingSteerFlow" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "createAskUser" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "runWebSearch" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "generateImage" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "resume" to RpcMethodPolicy.OperatorOnly,
    "requestResume" to RpcMethodPolicy.OperatorOnly,
    "forcedCompact" to RpcMethodPolicy.OperatorOnly,
    "clearPending" to RpcMethodPolicy.OperatorOnly,
    "revertHistory" to RpcMethodPolicy.OperatorOnly,
    "getRunningTurn" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "getRunningTurnFlow" to RpcMethodPolicy.AgentCliOwnAgentScoped,
    "cancelRunningTurn" to RpcMethodPolicy.OperatorOnly,
)

/** Redacts sensitive URLs, launch arguments, env/header names, and diagnostics for `AgentCli`. */
internal fun McpManagedServerState.redactForAgentCli(): McpManagedServerState = copy(
    authentication = when (authentication) {
        is McpAuthenticationState.Failed -> McpAuthenticationState.Failed("Authentication failed")
        else -> authentication
    },
    headerNames = emptyList(),
    oauth = null,
    streamableHttpUrl = null,
)

private fun denyCli(method: String): Nothing =
    throw RpcAuthorizationDeniedException("CLI credentials are not authorized to call $method.")

private fun <T> deniedFlow(method: String): Flow<T> = flow { denyCli(method) }

internal class AuthorizedGlobalRpc(
    private val delegate: GlobalRpc,
    private val caller: RpcCallerIdentity,
    private val schedules: ScheduleRepository,
    private val cloudAccess: CloudAccessOperations? = null,
) : GlobalRpc {
    private fun accessFor(method: String): CloudAccessOperations {
        requireOperator(method)
        return cloudAccess ?: cloudAccessUnavailable()
    }

    override suspend fun listDeviceTokens(): List<AccessDeviceToken> = accessFor("listDeviceTokens").listDeviceTokens()

    override suspend fun createDeviceToken(request: CreateAccessDeviceToken): IssuedAccessDeviceToken =
        accessFor("createDeviceToken").createDeviceToken(request)

    override suspend fun revokeDeviceToken(id: String): Boolean = accessFor("revokeDeviceToken").revokeDeviceToken(id)

    override suspend fun createEnvironmentConnectCommand(
        request: io.github.stream29.kodex.rpc.models.EnvironmentConnectRequest,
    ): io.github.stream29.kodex.rpc.models.EnvironmentConnectCommand {
        if (caller is RpcCallerIdentity.AcpCli) denyCli("GlobalRpc.createEnvironmentConnectCommand")
        return (cloudAccess ?: cloudAccessUnavailable()).createEnvironmentConnectCommand(request)
    }

    override suspend fun listPasskeys(): List<AccessPasskey> = accessFor("listPasskeys").listPasskeys()

    override suspend fun deletePasskey(id: String): Boolean = accessFor("deletePasskey").deletePasskey(id)

    override suspend fun changeAccessPassword(request: ChangeAccessPassword): AccessPasswordChangeResult =
        accessFor("changeAccessPassword").changeAccessPassword(request)

    override suspend fun logoutAllBrowserSessions() = accessFor("logoutAllBrowserSessions").logoutAllBrowserSessions()

    private fun requireOperator(method: String) {
        if (caller !is RpcCallerIdentity.Operator) denyCli("GlobalRpc.$method")
    }

    private fun requireOperatorSql(method: String) {
        when (caller) {
            is RpcCallerIdentity.Operator -> {
                if (!caller.allowAgentSql) throw BackendLocalCredentialRequired()
            }
            is RpcCallerIdentity.AgentCli, is RpcCallerIdentity.AcpCli -> denyCli("GlobalRpc.$method")
        }
    }

    private fun requireOwnAgent(method: String, targetAgentId: AgentId) {
        if (caller is RpcCallerIdentity.AcpCli) denyCli("GlobalRpc.$method")
        if (caller is RpcCallerIdentity.AgentCli && targetAgentId != caller.boundAgentId) {
            throw RpcAuthorizationDeniedException(
                "AgentCli credential bound to Agent ${caller.boundAgentId} is not authorized to call GlobalRpc.$method on Agent $targetAgentId.",
            )
        }
    }

    override suspend fun validateDirectory(query: DirectoryQuery): DirectoryValidationResult {
        requireOperator("validateDirectory")
        return delegate.validateDirectory(query)
    }

    override suspend fun listDirectories(query: DirectoryQuery): DirectoryListResult {
        requireOperator("listDirectories")
        return delegate.listDirectories(query)
    }

    override suspend fun evaluateContextPaths(query: ContextPathQuery): ContextPathEvaluation {
        requireOperator("evaluateContextPaths")
        return delegate.evaluateContextPaths(query)
    }

    override suspend fun getFrontendSettings(): CliFrontendSettings {
        requireOperator("getFrontendSettings")
        return delegate.getFrontendSettings()
    }

    override fun getFrontendSettingsFlow(): Flow<CliFrontendSettings> =
        if (caller is RpcCallerIdentity.Operator) delegate.getFrontendSettingsFlow() else deniedFlow("GlobalRpc.getFrontendSettingsFlow")

    override suspend fun compareAndSetFrontendSettings(expect: CliFrontendSettings, update: CliFrontendSettings): Boolean {
        requireOperator("compareAndSetFrontendSettings")
        return delegate.compareAndSetFrontendSettings(expect, update)
    }

    override suspend fun getSettings(): BackendSettings {
        requireOperator("getSettings")
        return delegate.getSettings()
    }

    override fun getSettingsFlow(): Flow<BackendSettings> =
        if (caller is RpcCallerIdentity.Operator) delegate.getSettingsFlow() else deniedFlow("GlobalRpc.getSettingsFlow")

    override suspend fun compareAndSetSettings(expect: BackendSettings, update: BackendSettings): Boolean {
        requireOperator("compareAndSetSettings")
        return delegate.compareAndSetSettings(expect, update)
    }

    override suspend fun getModels(): List<ModelInfo> {
        if (caller is RpcCallerIdentity.AcpCli) denyCli("GlobalRpc.getModels")
        return delegate.getModels()
    }

    override fun getModelsFlow(): Flow<List<ModelInfo>> =
        if (caller is RpcCallerIdentity.AcpCli) deniedFlow("GlobalRpc.getModelsFlow") else delegate.getModelsFlow()

    override suspend fun getAuthentication(): SettingsAuthenticationState {
        requireOperator("getAuthentication")
        return delegate.getAuthentication()
    }

    override fun getAuthenticationFlow(): Flow<SettingsAuthenticationState> =
        if (caller is RpcCallerIdentity.Operator) delegate.getAuthenticationFlow() else deniedFlow("GlobalRpc.getAuthenticationFlow")

    override suspend fun getAccountUsage(): SettingsAccountUsageState {
        requireOperator("getAccountUsage")
        return delegate.getAccountUsage()
    }

    override fun getAccountUsageFlow(): Flow<SettingsAccountUsageState> =
        if (caller is RpcCallerIdentity.Operator) delegate.getAccountUsageFlow() else deniedFlow("GlobalRpc.getAccountUsageFlow")

    override suspend fun refreshAccountUsage() {
        requireOperator("refreshAccountUsage")
        delegate.refreshAccountUsage()
    }

    override suspend fun consumeUsageReset(creditId: String): CodexRateLimitResetOutcome {
        requireOperator("consumeUsageReset")
        return delegate.consumeUsageReset(creditId)
    }

    override fun startOAuthLogin(target: OAuthTarget): Flow<OAuthLoginEvent> =
        if (caller is RpcCallerIdentity.Operator) delegate.startOAuthLogin(target) else deniedFlow("GlobalRpc.startOAuthLogin")

    override suspend fun reportFrontendError(message: String?): FrontendErrorAdmission {
        requireOperator("reportFrontendError")
        return delegate.reportFrontendError(message)
    }

    override suspend fun cancelOAuthLogin(attemptId: Long) {
        requireOperator("cancelOAuthLogin")
        delegate.cancelOAuthLogin(attemptId)
    }

    override suspend fun removeAuthentication(credentialId: String) {
        requireOperator("removeAuthentication")
        delegate.removeAuthentication(credentialId)
    }

    override suspend fun listOpenAiCredentials(): List<io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary> {
        requireOperator("listOpenAiCredentials")
        return delegate.listOpenAiCredentials()
    }

    override fun getOpenAiCredentialsFlow(): Flow<List<io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary>> =
        if (caller is RpcCallerIdentity.Operator) delegate.getOpenAiCredentialsFlow() else deniedFlow("GlobalRpc.getOpenAiCredentialsFlow")

    override suspend fun renameOpenAiCredential(
        id: String,
        label: String,
    ): io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary {
        requireOperator("renameOpenAiCredential")
        return delegate.renameOpenAiCredential(id, label)
    }

    override suspend fun getMcpServers(): List<McpManagedServerState> {
        val list = delegate.getMcpServers()
        return if (caller is RpcCallerIdentity.Operator) list else list.map(McpManagedServerState::redactForAgentCli)
    }

    override fun getMcpServersFlow(): Flow<List<McpManagedServerState>> {
        val upstream = delegate.getMcpServersFlow()
        return if (caller !is RpcCallerIdentity.Operator) {
            upstream.map { list -> list.map(McpManagedServerState::redactForAgentCli) }
        } else {
            upstream
        }
    }

    override suspend fun setMcpServerEnabled(serverName: String, enabled: Boolean): McpManagedServerState {
        requireOperator("setMcpServerEnabled")
        return delegate.setMcpServerEnabled(serverName, enabled)
    }

    override suspend fun reconnectMcpServer(serverName: String) {
        requireOperator("reconnectMcpServer")
        delegate.reconnectMcpServer(serverName)
    }

    override suspend fun logoutMcpServer(serverName: String) {
        requireOperator("logoutMcpServer")
        delegate.logoutMcpServer(serverName)
    }

    override suspend fun getSessionCatalog(includeArchived: Boolean): List<SessionCatalogEntry> {
        requireOperator("getSessionCatalog")
        return delegate.getSessionCatalog(includeArchived)
    }

    override suspend fun getEnvironments(): List<EnvironmentDescriptor> =
        delegate.getEnvironments()

    override fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> =
        delegate.getEnvironmentsFlow()

    override suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        requireOperator("revokeEnvironment")
        return delegate.revokeEnvironment(environmentId)
    }

    override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor {
        requireOperator("renameEnvironment")
        return delegate.renameEnvironment(environmentId, displayName)
    }

    override suspend fun getSessionEnvironmentId(rootAgentId: AgentId): String {
        requireOperator("getSessionEnvironmentId")
        return delegate.getSessionEnvironmentId(rootAgentId)
    }

    override fun getSessionGroupsNonceFlow(): Flow<Long> =
        if (caller is RpcCallerIdentity.Operator) delegate.getSessionGroupsNonceFlow() else deniedFlow("GlobalRpc.getSessionGroupsNonceFlow")

    override suspend fun listSessionGroups(): List<SessionGroupSummary> {
        requireOperator("listSessionGroups")
        return delegate.listSessionGroups()
    }

    override fun getSessionGroupNonceFlow(cwd: String?, environmentId: String): Flow<Long> =
        if (caller is RpcCallerIdentity.Operator) {
            delegate.getSessionGroupNonceFlow(cwd, environmentId)
        } else {
            deniedFlow("GlobalRpc.getSessionGroupNonceFlow")
        }

    override suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String,
    ): SessionGroupPage {
        requireOperator("listSessionsInGroup")
        return delegate.listSessionsInGroup(cwd, includeArchived, limit, environmentId)
    }

    override suspend fun isRootAgent(agentId: AgentId): Boolean {
        requireOwnAgent("isRootAgent", agentId)
        return delegate.isRootAgent(agentId)
    }

    override suspend fun createSession(cwd: String, environmentId: String): AgentId {
        requireOperator("createSession")
        return delegate.createSession(cwd, environmentId)
    }

    override suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult {
        requireOperator("spawnSession")
        return delegate.spawnSession(request)
    }

    override suspend fun queryAgentSql(sql: String): AgentSqlQueryResult {
        requireOperatorSql("queryAgentSql")
        return delegate.queryAgentSql(sql)
    }

    override suspend fun getAgentSqlSchema(): AgentSqlSchemaResult {
        requireOperatorSql("getAgentSqlSchema")
        return delegate.getAgentSqlSchema()
    }

    override suspend fun createSchedule(
        agentId: AgentId,
        trigger: ScheduleTriggerSpec,
        description: String,
    ): ScheduleRecord {
        requireOwnAgent("createSchedule", agentId)
        return delegate.createSchedule(agentId, trigger, description)
    }

    override suspend fun listSchedules(agentId: AgentId): List<ScheduleRecord> {
        requireOwnAgent("listSchedules", agentId)
        return delegate.listSchedules(agentId)
    }

    override suspend fun listAllSchedules(): List<ManagedScheduleEntry> {
        requireOperator("listAllSchedules")
        return delegate.listAllSchedules()
    }

    override fun getSchedulesFlow(): Flow<List<ManagedScheduleEntry>> =
        if (caller is RpcCallerIdentity.Operator) delegate.getSchedulesFlow() else deniedFlow("GlobalRpc.getSchedulesFlow")

    override suspend fun updateSchedule(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec?,
        description: String?,
    ): ScheduleRecord {
        requireOwnedSchedule(scheduleId, "updateSchedule")
        return delegate.updateSchedule(scheduleId, trigger, description)
    }

    override suspend fun deleteSchedule(scheduleId: Long): Boolean {
        requireOwnedSchedule(scheduleId, "deleteSchedule")
        return delegate.deleteSchedule(scheduleId)
    }

    private suspend fun requireOwnedSchedule(scheduleId: Long, method: String) {
        val target = when (caller) {
            is RpcCallerIdentity.AgentCli -> ScheduleTarget.BuiltInAgent(caller.boundAgentId)
            is RpcCallerIdentity.AcpCli -> ScheduleTarget.AcpSession(caller.boundAcpSessionId)
            is RpcCallerIdentity.Operator -> return
        }
        if (schedules.get(scheduleId)?.target != target) denyCli("GlobalRpc.$method")
    }

    override suspend fun listMcpTools(): List<McpCatalogTool> = delegate.listMcpTools()

    override suspend fun callMcpTool(
        serverName: String,
        toolName: String,
        arguments: JsonObject,
    ): CallToolResult = delegate.callMcpTool(serverName, toolName, arguments)

    override suspend fun archiveSession(rootAgentId: AgentId) {
        requireOperator("archiveSession")
        delegate.archiveSession(rootAgentId)
    }

    override suspend fun unarchiveSession(rootAgentId: AgentId) {
        requireOperator("unarchiveSession")
        delegate.unarchiveSession(rootAgentId)
    }

    override suspend fun forkAgent(agentId: AgentId): AgentId {
        requireOperator("forkAgent")
        return delegate.forkAgent(agentId)
    }

    override suspend fun forkAgentHistory(agentId: AgentId, untilExclusive: Int, expectedCacheNonce: Long): AgentId {
        requireOperator("forkAgentHistory")
        return delegate.forkAgentHistory(agentId, untilExclusive, expectedCacheNonce)
    }

    override suspend fun deleteSession(rootAgentId: AgentId): Boolean {
        requireOperator("deleteSession")
        return delegate.deleteSession(rootAgentId)
    }
}

internal class AuthorizedAgentRuntimeRpc(
    private val delegate: AgentRuntimeRpc,
    private val caller: RpcCallerIdentity,
) : AgentRuntimeRpc {
    private fun requireOperator(method: String) {
        if (caller !is RpcCallerIdentity.Operator) denyCli("AgentRuntimeRpc.$method")
    }

    private fun requireOwnAgent(method: String, targetAgentId: AgentId) {
        if (caller is RpcCallerIdentity.AcpCli) denyCli("AgentRuntimeRpc.$method")
        if (caller is RpcCallerIdentity.AgentCli && targetAgentId != caller.boundAgentId) {
            throw RpcAuthorizationDeniedException(
                "AgentCli credential bound to Agent ${caller.boundAgentId} is not authorized to call AgentRuntimeRpc.$method on Agent $targetAgentId.",
            )
        }
    }

    private fun <T> ownAgentFlow(method: String, targetAgentId: AgentId, upstream: () -> Flow<T>): Flow<T> {
        if (caller is RpcCallerIdentity.AcpCli) return deniedFlow("AgentRuntimeRpc.$method")
        if (caller is RpcCallerIdentity.AgentCli && targetAgentId != caller.boundAgentId) {
            return flow {
                throw RpcAuthorizationDeniedException(
                    "AgentCli credential bound to Agent ${caller.boundAgentId} is not authorized to call AgentRuntimeRpc.$method on Agent $targetAgentId.",
                )
            }
        }
        return upstream()
    }

    override suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult {
        requireOwnAgent("spawnSubagent", request.source.agentId)
        if (caller is RpcCallerIdentity.AgentCli) {
            val providedInv = request.source.invocationId
            if (providedInv.isNotBlank() && providedInv != caller.boundInvocationId) {
                throw RpcAuthorizationDeniedException(
                    "AgentCli credential bound to invocation '${caller.boundInvocationId}' cannot impersonate invocation '$providedInv'.",
                )
            }
            val boundRequest = request.copy(
                source = request.source.copy(
                    agentId = caller.boundAgentId,
                    invocationId = caller.boundInvocationId,
                ),
            )
            return delegate.spawnSubagent(boundRequest)
        }
        return delegate.spawnSubagent(request)
    }

    override suspend fun completeAgent(agentId: AgentId, expectedInvocationId: String?) {
        requireOwnAgent("completeAgent", agentId)
        if (caller is RpcCallerIdentity.AgentCli) {
            if (expectedInvocationId != null && expectedInvocationId != caller.boundInvocationId) {
                throw RpcAuthorizationDeniedException(
                    "AgentCli credential bound to invocation '${caller.boundInvocationId}' cannot impersonate invocation '$expectedInvocationId'.",
                )
            }
            delegate.completeAgent(caller.boundAgentId, caller.boundInvocationId)
            return
        }
        delegate.completeAgent(agentId, expectedInvocationId)
    }

    override suspend fun keepAgentAlive(agentId: AgentId) {
        requireOwnAgent("keepAgentAlive", agentId)
        delegate.keepAgentAlive(agentId)
    }

    override suspend fun getCacheNonce(agentId: AgentId): Long {
        requireOwnAgent("getCacheNonce", agentId)
        return delegate.getCacheNonce(agentId)
    }

    override fun getCacheNonceFlow(agentId: AgentId): Flow<Long> =
        ownAgentFlow("getCacheNonceFlow", agentId) { delegate.getCacheNonceFlow(agentId) }

    override suspend fun getLatestIndex(agentId: AgentId): Int {
        requireOwnAgent("getLatestIndex", agentId)
        return delegate.getLatestIndex(agentId)
    }

    override fun getLatestIndexFlow(agentId: AgentId): Flow<Int> =
        ownAgentFlow("getLatestIndexFlow", agentId) { delegate.getLatestIndexFlow(agentId) }

    override suspend fun countCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
    ): Int {
        requireOwnAgent("countCommitsIn", agentId)
        return delegate.countCommitsIn(agentId, cacheNonce, fromInclusive, toInclusive, types)
    }

    override suspend fun getFirstCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> {
        requireOwnAgent("getFirstCommitsIn", agentId)
        return delegate.getFirstCommitsIn(agentId, cacheNonce, fromInclusive, toInclusive, types, limit)
    }

    override suspend fun getLastCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> {
        requireOwnAgent("getLastCommitsIn", agentId)
        return delegate.getLastCommitsIn(agentId, cacheNonce, fromInclusive, toInclusive, types, limit)
    }

    override suspend fun compareAndSetSettings(
        agentId: AgentId,
        expect: KodexAgentSettings,
        update: KodexAgentSettings,
    ): Boolean {
        requireOperator("compareAndSetSettings")
        return delegate.compareAndSetSettings(agentId, expect, update)
    }

    override suspend fun getState(agentId: AgentId): AgentStateValue {
        requireOwnAgent("getState", agentId)
        return delegate.getState(agentId)
    }

    override fun getStateFlow(agentId: AgentId): Flow<AgentStateValue> =
        ownAgentFlow("getStateFlow", agentId) { delegate.getStateFlow(agentId) }

    override fun currentFlow(agentId: AgentId, nonce: Long): Flow<ResponsesStreamEvent> =
        ownAgentFlow("currentFlow", agentId) { delegate.currentFlow(agentId, nonce) }

    override suspend fun submit(agentId: AgentId, content: List<ContentItem>, expectedInvocationId: String?) {
        requireOperator("submit")
        delegate.submit(agentId, content, expectedInvocationId)
    }

    override suspend fun submitAskUserAnswer(agentId: AgentId, askId: AskId, response: RequestUserInputResponse) {
        requireOperator("submitAskUserAnswer")
        delegate.submitAskUserAnswer(agentId, askId, response)
    }

    override suspend fun getPendingSteer(agentId: AgentId): List<AgentCommit.Steerable> {
        requireOwnAgent("getPendingSteer", agentId)
        return delegate.getPendingSteer(agentId)
    }

    override fun getPendingSteerFlow(agentId: AgentId): Flow<List<AgentCommit.Steerable>> =
        ownAgentFlow("getPendingSteerFlow", agentId) { delegate.getPendingSteerFlow(agentId) }

    override suspend fun createAskUser(agentId: AgentId, arguments: RequestUserInputArgs): AskUserEntry {
        requireOwnAgent("createAskUser", agentId)
        return delegate.createAskUser(agentId, arguments)
    }

    override suspend fun runWebSearch(agentId: AgentId, commands: SearchCommands): SearchResponse {
        requireOwnAgent("runWebSearch", agentId)
        return delegate.runWebSearch(agentId, commands)
    }

    override suspend fun generateImage(agentId: AgentId, arguments: ImageGenToolArguments): GeneratedImagePayload {
        requireOwnAgent("generateImage", agentId)
        return delegate.generateImage(agentId, arguments)
    }

    override suspend fun resume(agentId: AgentId) {
        requireOperator("resume")
        delegate.resume(agentId)
    }

    override suspend fun requestResume(agentId: AgentId): Boolean {
        requireOperator("requestResume")
        return delegate.requestResume(agentId)
    }

    override suspend fun forcedCompact(agentId: AgentId): Int {
        requireOperator("forcedCompact")
        return delegate.forcedCompact(agentId)
    }

    override suspend fun clearPending(agentId: AgentId): Int {
        requireOperator("clearPending")
        return delegate.clearPending(agentId)
    }

    override suspend fun revertHistory(agentId: AgentId, untilExclusive: Int, expectedCacheNonce: Long) {
        requireOperator("revertHistory")
        delegate.revertHistory(agentId, untilExclusive, expectedCacheNonce)
    }

    override suspend fun getRunningTurn(agentId: AgentId): Boolean {
        requireOwnAgent("getRunningTurn", agentId)
        return delegate.getRunningTurn(agentId)
    }

    override fun getRunningTurnFlow(agentId: AgentId): Flow<Boolean> =
        ownAgentFlow("getRunningTurnFlow", agentId) { delegate.getRunningTurnFlow(agentId) }

    override suspend fun cancelRunningTurn(agentId: AgentId) {
        requireOperator("cancelRunningTurn")
        delegate.cancelRunningTurn(agentId)
    }
}
