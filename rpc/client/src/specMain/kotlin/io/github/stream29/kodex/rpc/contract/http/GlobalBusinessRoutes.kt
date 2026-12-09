package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpEnvironmentSummary
import io.github.stream29.kodex.agentcontext.contract.ContextPathEvaluation
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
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
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.mcp.contract.McpCatalogTool
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget.*
import io.github.stream29.kodex.rpc.contract.http.BusinessScope.*
import io.github.stream29.kodex.rpc.models.*
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlin.reflect.KFunction
import kotlin.time.Duration.Companion.seconds

/** Global HTTP registrations. Use the individual constants for typed handlers and [all] for coverage/allowlists. */
public object GlobalBusinessRoutes {
    public val listDeviceTokens: BusinessHttpRoute<Unit, Unit, List<AccessDeviceToken>> =
        g("G01", GlobalBusiness::listDeviceTokens, "/access/device-tokens", Access)
        .get(ListSerializer(AccessDeviceToken.serializer()), Q)
    public val createDeviceToken: BusinessHttpRoute<Unit, CreateAccessDeviceToken, IssuedAccessDeviceToken> =
        g("G02", GlobalBusiness::createDeviceToken, "/access/device-tokens", Access,
        errors = arrayOf(INVALID_ACCESS_TARGET))
        .post(CreateAccessDeviceToken.serializer(), IssuedAccessDeviceToken.serializer(), W)
    public val revokeDeviceToken: BusinessHttpRoute<Unit, BusinessRequests.AccessId, Boolean> =
        g("G03", GlobalBusiness::revokeDeviceToken, "/access/device-tokens/revoke", Access)
        .post(BusinessRequests.AccessId.serializer(), Boolean.serializer(), W)
    public val listPasskeys: BusinessHttpRoute<Unit, Unit, List<AccessPasskey>> =
        g("G04", GlobalBusiness::listPasskeys, "/access/passkeys", Access)
        .get(ListSerializer(AccessPasskey.serializer()), Q)
    public val deletePasskey: BusinessHttpRoute<Unit, BusinessRequests.AccessId, Boolean> =
        g("G05", GlobalBusiness::deletePasskey, "/access/passkeys/delete", Access)
        .post(BusinessRequests.AccessId.serializer(), Boolean.serializer(), W)
    public val changeAccessPassword: BusinessHttpRoute<Unit, ChangeAccessPassword, AccessPasswordChangeResult> =
        g("G06", GlobalBusiness::changeAccessPassword, "/access/password/change", Access)
        .post(ChangeAccessPassword.serializer(), AccessPasswordChangeResult.serializer(), W)
    public val logoutAllBrowserSessions: BusinessHttpRoute<Unit, Unit, Unit> =
        g("G07", GlobalBusiness::logoutAllBrowserSessions, "/access/browser-sessions/logout-all", Access)
        .command(noUrl, W)
    public val validateDirectory: BusinessHttpRoute<Unit, DirectoryQuery, DirectoryValidationResult> =
        g("G08", GlobalBusiness::validateDirectory, "/directories/validate", Directory)
        .post(DirectoryQuery.serializer(), DirectoryValidationResult.serializer(), QD)
    public val listDirectories: BusinessHttpRoute<Unit, DirectoryQuery, DirectoryListResult> =
        g("G09", GlobalBusiness::listDirectories, "/directories/list", Directory)
        .post(DirectoryQuery.serializer(), DirectoryListResult.serializer(), QD)
    public val evaluateContextPaths: BusinessHttpRoute<Unit, ContextPathQuery, ContextPathEvaluation> =
        g("G10", GlobalBusiness::evaluateContextPaths, "/context-paths/evaluate", Settings)
        .post(ContextPathQuery.serializer(), ContextPathEvaluation.serializer(), Q)
    public val getFrontendSettings: BusinessHttpRoute<Unit, Unit, CliFrontendSettings> =
        g("G11", GlobalBusiness::getFrontendSettings, "/settings/frontend", Settings)
        .get(CliFrontendSettings.serializer(), QX)
    public val getFrontendSettingsFlow: BusinessHttpRoute<Unit, Unit, CliFrontendSettings> =
        g("G12", GlobalBusiness::getFrontendSettingsFlow, "/settings/frontend/changes", Settings)
        .watch(noUrl, CliFrontendSettings.serializer())
    public val compareAndSetFrontendSettings: BusinessHttpRoute<Unit, BusinessRequests.CompareAndSet<CliFrontendSettings>, Boolean> =
        g("G13", GlobalBusiness::compareAndSetFrontendSettings,
        "/settings/frontend/compare-and-set", Settings, errors = arrayOf(INVALID_SETTINGS))
        .post(BusinessRequests.CompareAndSet.serializer(CliFrontendSettings.serializer()), Boolean.serializer(), WX)
    public val getSettings: BusinessHttpRoute<Unit, Unit, BackendSettings> =
        g("G14", GlobalBusiness::getSettings, "/settings/backend", Settings)
        .get(BackendSettings.serializer(), QX)
    public val getSettingsFlow: BusinessHttpRoute<Unit, Unit, BackendSettings> =
        g("G15", GlobalBusiness::getSettingsFlow, "/settings/backend/changes", Settings)
        .watch(noUrl, BackendSettings.serializer())
    public val compareAndSetSettings: BusinessHttpRoute<Unit, BusinessRequests.CompareAndSet<BackendSettings>, Boolean> =
        g("G16", GlobalBusiness::compareAndSetSettings, "/settings/backend/compare-and-set",
        Settings, errors = arrayOf(INVALID_SETTINGS))
        .post(BusinessRequests.CompareAndSet.serializer(BackendSettings.serializer()), Boolean.serializer(), WX)

    // --- Providers Registry, Catalogs & Usage ---
    public val listProviders: BusinessHttpRoute<Unit, Unit, List<ProviderSummary>> =
        g("G88", GlobalBusiness::listProviders, "/providers", Provider, legacy = null)
        .get(ListSerializer(ProviderSummary.serializer()), Q)
    public val getProvidersFlow: BusinessHttpRoute<Unit, Unit, List<ProviderSummary>> =
        g("G89", GlobalBusiness::getProvidersFlow, "/providers/changes", Provider, legacy = null)
        .watch(noUrl, ListSerializer(ProviderSummary.serializer()))
    public val upsertCodexApiProvider: BusinessHttpRoute<Unit, UpsertCodexApiProviderRequest, ProviderSummary> =
        g("G90", GlobalBusiness::upsertCodexApiProvider, "/providers/codex-api", Provider, legacy = null,
        errors = arrayOf(INVALID_REQUEST, CREDENTIAL_NOT_FOUND, CREDENTIAL_LABEL_CONFLICT))
        .post(UpsertCodexApiProviderRequest.serializer(), ProviderSummary.serializer(), W)
    public val updateProvider: BusinessHttpRoute<Unit, UpdateProviderRequest, ProviderSummary> =
        g("G91", GlobalBusiness::updateProvider, "/providers/update", Provider, legacy = null,
        errors = arrayOf(INVALID_REQUEST, CREDENTIAL_NOT_FOUND, CREDENTIAL_LABEL_CONFLICT))
        .post(UpdateProviderRequest.serializer(), ProviderSummary.serializer(), W)
    public val deleteProvider: BusinessHttpRoute<Unit, BusinessRequests.ProviderId, Boolean> =
        g("G92", GlobalBusiness::deleteProvider, "/providers/delete", Provider, legacy = null)
        .post(BusinessRequests.ProviderId.serializer(), Boolean.serializer(), W)
    public val testProviderConnection: BusinessHttpRoute<Unit, BusinessRequests.ProviderId, TestProviderConnectionResult> =
        g("G93", GlobalBusiness::testProviderConnection, "/providers/test", Provider, legacy = null,
        errors = arrayOf(CREDENTIAL_NOT_FOUND))
        .post(BusinessRequests.ProviderId.serializer(), TestProviderConnectionResult.serializer(), W)
    public val getProviderCatalogs: BusinessHttpRoute<Unit, Unit, List<ProviderCatalogEntry>> =
        g("G94", GlobalBusiness::getProviderCatalogs, "/providers/catalogs", Global, legacy = null)
        .get(ListSerializer(ProviderCatalogEntry.serializer()), QX)
    public val getProviderCatalogsFlow: BusinessHttpRoute<Unit, Unit, List<ProviderCatalogEntry>> =
        g("G95", GlobalBusiness::getProviderCatalogsFlow, "/providers/catalogs/changes", Global, legacy = null)
        .watch(noUrl, ListSerializer(ProviderCatalogEntry.serializer()))
    public val refreshProviderModelCatalog: BusinessHttpRoute<Unit, BusinessRequests.ProviderId, ModelCatalogRefreshResult> =
        g("G96", GlobalBusiness::refreshProviderModelCatalog, "/providers/models/refresh", Provider, legacy = null,
        errors = arrayOf(CREDENTIAL_NOT_FOUND))
        .post(BusinessRequests.ProviderId.serializer(), ModelCatalogRefreshResult.serializer(), W)
    public val getProviderAccountUsage: BusinessHttpRoute<BusinessParameters.Provider, Unit, SettingsAccountUsageState> =
        g("G97", GlobalBusiness::getProviderAccountUsage, "/providers/{providerId}/usage", Provider, legacy = null,
        errors = arrayOf(CREDENTIAL_NOT_FOUND))
        .get(providerUrl, SettingsAccountUsageState.serializer(), Q)
    public val getProviderAccountUsageFlow: BusinessHttpRoute<BusinessParameters.Provider, Unit, SettingsAccountUsageState> =
        g("G98", GlobalBusiness::getProviderAccountUsageFlow, "/providers/{providerId}/usage/changes", Provider, legacy = null,
        errors = arrayOf(CREDENTIAL_NOT_FOUND))
        .watch(providerUrl, SettingsAccountUsageState.serializer())
    public val refreshProviderAccountUsage: BusinessHttpRoute<BusinessParameters.Provider, Unit, Unit> =
        g("G99", GlobalBusiness::refreshProviderAccountUsage, "/providers/{providerId}/usage/refresh", Provider, legacy = null,
        errors = arrayOf(CREDENTIAL_NOT_FOUND))
        .command(providerUrl, W)
    public val consumeProviderUsageReset: BusinessHttpRoute<BusinessParameters.Provider, BusinessRequests.ConsumeReset, CodexRateLimitResetOutcome> =
        g("G100", GlobalBusiness::consumeProviderUsageReset, "/providers/{providerId}/usage/consume-reset", Provider, legacy = null,
        errors = arrayOf(CREDENTIAL_NOT_FOUND))
        .post(providerUrl, BusinessRequests.ConsumeReset.serializer(), CodexRateLimitResetOutcome.serializer(), W)

    // --- ACP Client Profiles ---
    public val listAcpEnvironments: BusinessHttpRoute<Unit, Unit, List<AcpEnvironmentSummary>> =
        g("G101", GlobalBusiness::listAcpEnvironments, "/acp/environments", Environment, legacy = null)
        .get(ListSerializer(AcpEnvironmentSummary.serializer()), Q)
    public val listAcpClientConfigs: BusinessHttpRoute<Unit, Unit, List<AcpClientConfig>> =
        g("G102", GlobalBusiness::listAcpClientConfigs, "/acp/clients", AcpConfig, legacy = null)
        .get(ListSerializer(AcpClientConfig.serializer()), QX)
    public val upsertAcpClientConfig: BusinessHttpRoute<Unit, BusinessRequests.UpsertAcpClientConfig, AcpClientConfig> =
        g("G103", GlobalBusiness::upsertAcpClientConfig, "/acp/clients", AcpConfig, legacy = null,
        errors = arrayOf(INVALID_REQUEST, ACP_CLIENT_CONFIG_CONFLICT))
        .post(BusinessRequests.UpsertAcpClientConfig.serializer(), AcpClientConfig.serializer(), W)
    public val deleteAcpClientConfig: BusinessHttpRoute<Unit, BusinessRequests.DeleteAcpClientConfig, Boolean> =
        g("G104", GlobalBusiness::deleteAcpClientConfig, "/acp/clients/delete", AcpConfig, legacy = null,
        errors = arrayOf(ACP_CLIENT_CONFIG_CONFLICT))
        .post(BusinessRequests.DeleteAcpClientConfig.serializer(), Boolean.serializer(), W)
    public val probeAcpClientConfigOptions: BusinessHttpRoute<Unit, BusinessRequests.ProbeAcpClientConfig, AcpClientConfig> =
        g("G105", GlobalBusiness::probeAcpClientConfigOptions, "/acp/clients/probe", AcpConfig, legacy = null,
        errors = arrayOf(INVALID_REQUEST, UNAVAILABLE))
        .post(BusinessRequests.ProbeAcpClientConfig.serializer(), AcpClientConfig.serializer(), W)

    public val startOAuthAttempt: BusinessHttpRoute<Unit, BusinessRequests.StartOAuth, OAuthAttemptStarted> =
        g("G25", GlobalBusiness::startOAuthAttempt, "/oauth/attempts", BusinessScope.OAuthTarget,
        legacy = "startOAuthLogin", errors = arrayOf(OAUTH_BUSY, INVALID_OAUTH_TARGET, CREDENTIAL_NOT_FOUND, CREDENTIAL_LABEL_CONFLICT))
        .post(BusinessRequests.StartOAuth.serializer(), OAuthAttemptStarted.serializer(), W, wait = 45.seconds)
    public val reportFrontendError: BusinessHttpRoute<Unit, BusinessRequests.FrontendError, FrontendErrorAdmission> =
        g("G26", GlobalBusiness::reportFrontendError, "/frontend-errors", Global)
        .post(BusinessRequests.FrontendError.serializer(), FrontendErrorAdmission.serializer(), W)
    public val cancelOAuthAttempt: BusinessHttpRoute<BusinessParameters.Attempt, Unit, Unit> =
        g("G27", GlobalBusiness::cancelOAuthAttempt, "/oauth/attempts/{ref}/cancel",
        OAuthAttempt, legacy = "cancelOAuthLogin")
        .command(attemptUrl, W)
    public val getMcpServers: BusinessHttpRoute<Unit, Unit, List<McpManagedServerState>> =
        g("G29", GlobalBusiness::getMcpServers, "/mcp/servers", Global)
        .get(ListSerializer(McpManagedServerState.serializer()), QX)
    public val getMcpServersFlow: BusinessHttpRoute<Unit, Unit, List<McpManagedServerState>> =
        g("G30", GlobalBusiness::getMcpServersFlow, "/mcp/servers/changes", Global)
        .watch(noUrl, ListSerializer(McpManagedServerState.serializer()))
    public val setMcpServerEnabled: BusinessHttpRoute<Unit, BusinessRequests.McpEnabled, McpManagedServerState> =
        g("G31", GlobalBusiness::setMcpServerEnabled, "/mcp/servers/set-enabled", McpServer,
        errors = arrayOf(MCP_SERVER_NOT_FOUND, INVALID_ENVIRONMENT_OR_DIRECTORY))
        .post(BusinessRequests.McpEnabled.serializer(), McpManagedServerState.serializer(), W)
    public val reconnectMcpServer: BusinessHttpRoute<Unit, BusinessRequests.McpServer, Unit> =
        g("G32", GlobalBusiness::reconnectMcpServer, "/mcp/servers/reconnect", McpServer,
        errors = arrayOf(MCP_SERVER_NOT_FOUND, MCP_SERVER_DISABLED))
        .command(noUrl, BusinessRequests.McpServer.serializer(), W)
    public val logoutMcpServer: BusinessHttpRoute<Unit, BusinessRequests.McpServer, Unit> =
        g("G33", GlobalBusiness::logoutMcpServer, "/mcp/servers/logout", McpServer,
        errors = arrayOf(MCP_SERVER_NOT_FOUND, OAUTH_BUSY))
        .command(noUrl, BusinessRequests.McpServer.serializer(), W)
    public val getSessionCatalog: BusinessHttpRoute<BusinessParameters.Catalog, Unit, List<SessionCatalogEntry>> =
        g("G34", GlobalBusiness::getSessionCatalog, "/sessions/catalog", Global)
        .get(catalogUrl, ListSerializer(SessionCatalogEntry.serializer()), QX)
    public val getEnvironments: BusinessHttpRoute<Unit, Unit, List<EnvironmentDescriptor>> =
        g("G35", GlobalBusiness::getEnvironments, "/environments", Global)
        .get(ListSerializer(EnvironmentDescriptor.serializer()), Q)
    public val getEnvironmentsFlow: BusinessHttpRoute<Unit, Unit, List<EnvironmentDescriptor>> =
        g("G36", GlobalBusiness::getEnvironmentsFlow, "/environments/changes", Global)
        .watch(noUrl, ListSerializer(EnvironmentDescriptor.serializer()))
    public val revokeEnvironment: BusinessHttpRoute<Unit, BusinessRequests.RevokeEnvironment, Boolean> =
        g("G37", GlobalBusiness::revokeEnvironment, "/environments/revoke", Environment)
        .post(BusinessRequests.RevokeEnvironment.serializer(), Boolean.serializer(), W)
    public val renameEnvironment: BusinessHttpRoute<Unit, BusinessRequests.RenameEnvironment, EnvironmentDescriptor> =
        g("G61", GlobalBusiness::renameEnvironment, "/environments/rename", Environment,
        errors = arrayOf(INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY))
        .post(BusinessRequests.RenameEnvironment.serializer(), EnvironmentDescriptor.serializer(), W)
    public val createEnvironmentConnectCommand: BusinessHttpRoute<Unit, EnvironmentConnectRequest, EnvironmentConnectCommand> =
        g("G62", GlobalBusiness::createEnvironmentConnectCommand, "/environments/connect-command", Environment,
        errors = arrayOf(INVALID_REQUEST))
        .post(EnvironmentConnectRequest.serializer(), EnvironmentConnectCommand.serializer(), W)
    public val getSessionEnvironmentId: BusinessHttpRoute<BusinessParameters.Agent, Unit, String> =
        g("G38", GlobalBusiness::getSessionEnvironmentId, "/agents/{agentId}/environment",
        SessionBinding, errors = arrayOf(SESSION_NOT_FOUND))
        .get(agentUrl, String.serializer(), Q)
    public val getSessionGroupsNonceFlow: BusinessHttpRoute<Unit, Unit, Long> =
        g("G39", GlobalBusiness::getSessionGroupsNonceFlow, "/session-groups/changes", Global)
        .watch(noUrl, Long.serializer())
    public val listSessionGroups: BusinessHttpRoute<Unit, Unit, List<SessionGroupSummary>> =
        g("G40", GlobalBusiness::listSessionGroups, "/session-groups", Global)
        .get(ListSerializer(SessionGroupSummary.serializer()), QX)
    public val getSessionGroupNonceFlow: BusinessHttpRoute<Unit, BusinessRequests.SessionGroup, Long> =
        g("G41", GlobalBusiness::getSessionGroupNonceFlow, "/session-groups/entries/changes", SessionGroup)
        .post(BusinessRequests.SessionGroup.serializer(), Long.serializer(), S, response = BusinessHttpResponse.Snapshot)
    public val listSessionsInGroup: BusinessHttpRoute<Unit, BusinessRequests.SessionGroupQuery, SessionGroupPage> =
        g("G42", GlobalBusiness::listSessionsInGroup, "/session-groups/entries/query", SessionGroup)
        .post(BusinessRequests.SessionGroupQuery.serializer(), SessionGroupPage.serializer(), QX)
    public val isRootAgent: BusinessHttpRoute<BusinessParameters.Agent, Unit, Boolean> =
        g("G43", GlobalBusiness::isRootAgent, "/agents/{agentId}/is-root", PersistentAgent)
        .get(agentUrl, Boolean.serializer(), Q)
    public val createSession: BusinessHttpRoute<Unit, BusinessRequests.CreateSession, AgentId> =
        g("G44", GlobalBusiness::createSession, "/sessions", Directory,
        errors = arrayOf(INVALID_ENVIRONMENT_OR_DIRECTORY))
        .post(BusinessRequests.CreateSession.serializer(), AgentId.serializer(), W)
    public val spawnSession: BusinessHttpRoute<Unit, SessionSpawnRequest, SessionSpawnResult> =
        g("G45", GlobalBusiness::spawnSession, "/sessions/spawn", SpawnSource)
        .post(SessionSpawnRequest.serializer(), SessionSpawnResult.serializer(), W)
    public val queryAgentSql: BusinessHttpRoute<Unit, BusinessRequests.QuerySql, AgentSqlQueryResult> =
        g("G46", GlobalBusiness::queryAgentSql, "/agent-sql/query", Global, requiresBearer = true)
        .post(BusinessRequests.QuerySql.serializer(), AgentSqlQueryResult.serializer(), QS, response = BusinessHttpResponse.SqlJson)
    public val getAgentSqlSchema: BusinessHttpRoute<Unit, Unit, AgentSqlSchemaResult> =
        g("G47", GlobalBusiness::getAgentSqlSchema, "/agent-sql/schema", Global, requiresBearer = true)
        .get(AgentSqlSchemaResult.serializer(), Q)
    public val createSchedule: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.CreateSchedule, ScheduleRecord> =
        g("G48", GlobalBusiness::createSchedule, "/agents/{agentId}/schedules", PersistentAgent,
        errors = arrayOf(AGENT_NOT_FOUND, INVALID_SCHEDULE))
        .post(agentUrl, BusinessRequests.CreateSchedule.serializer(), ScheduleRecord.serializer(), W)
    public val listSchedules: BusinessHttpRoute<BusinessParameters.Agent, Unit, List<ScheduleRecord>> =
        g("G49", GlobalBusiness::listSchedules, "/agents/{agentId}/schedules", PersistentAgent,
        errors = arrayOf(INVALID_SCHEDULE))
        .get(agentUrl, ListSerializer(ScheduleRecord.serializer()), Q)
    public val deleteSchedule: BusinessHttpRoute<Unit, BusinessRequests.DeleteSchedule, Boolean> =
        g("G50", GlobalBusiness::deleteSchedule, "/schedules/delete", BusinessScope.ScheduleRecord)
        .post(BusinessRequests.DeleteSchedule.serializer(), Boolean.serializer(), W)
    public val listMcpTools: BusinessHttpRoute<Unit, Unit, List<McpCatalogTool>> =
        g("G51", GlobalBusiness::listMcpTools, "/mcp/tools", Global)
        .get(ListSerializer(McpCatalogTool.serializer()), QX)
    public val callMcpTool: BusinessHttpRoute<Unit, BusinessRequests.CallMcp, CallToolResult> =
        g("G52", GlobalBusiness::callMcpTool, "/mcp/tools/call", McpTool,
        errors = arrayOf(MCP_SERVER_NOT_FOUND, MCP_SERVER_DISABLED, MCP_TOOL_NOT_FOUND))
        .post(BusinessRequests.CallMcp.serializer(), CallToolResult.serializer(), WM)
    public val archiveSession: BusinessHttpRoute<BusinessParameters.Root, Unit, Unit> =
        g("G53", GlobalBusiness::archiveSession, "/sessions/{rootAgentId}/archive", SessionRoot,
        errors = arrayOf(SESSION_NOT_FOUND)).command(rootUrl, W)
    public val unarchiveSession: BusinessHttpRoute<BusinessParameters.Root, Unit, Unit> =
        g("G54", GlobalBusiness::unarchiveSession, "/sessions/{rootAgentId}/unarchive", SessionRoot,
        errors = arrayOf(SESSION_NOT_FOUND)).command(rootUrl, W)
    public val forkAgent: BusinessHttpRoute<BusinessParameters.Agent, Unit, AgentId> =
        g("G55", GlobalBusiness::forkAgent, "/agents/{agentId}/fork", PersistentAgent,
        errors = arrayOf(AGENT_NOT_FOUND, TURN_BUSY, FORK_NOT_ALLOWED))
        .post(agentUrl, AgentId.serializer(), W)
    public val forkAgentHistory: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.HistoryBoundary, AgentId> =
        g("G56", GlobalBusiness::forkAgentHistory, "/agents/{agentId}/history/fork", HistoryWindow,
        errors = arrayOf(AGENT_NOT_FOUND, AGENT_NOT_ACTIVE, CACHE_NONCE_MISMATCH, INVALID_HISTORY_BOUNDARY, TURN_BUSY, FORK_NOT_ALLOWED))
        .post(agentUrl, BusinessRequests.HistoryBoundary.serializer(), AgentId.serializer(), W)
    public val deleteSession: BusinessHttpRoute<BusinessParameters.Root, Unit, Boolean> =
        g("G57", GlobalBusiness::deleteSession, "/sessions/{rootAgentId}/delete", SessionRoot,
        errors = arrayOf(SESSION_NOT_FOUND, SESSION_HAS_RUNNING_SUBAGENTS))
        .post(rootUrl, Boolean.serializer(), W)

    public val spawnEnvironmentTerminal: BusinessHttpRoute<Unit, EnvironmentTerminalSpawnRequest, EnvironmentTerminalOutputResult> =
        g("G63", GlobalBusiness::spawnEnvironmentTerminal, "/environments/terminals/spawn", EnvironmentTerminal,
        legacy = null,
        errors = arrayOf(INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY, UNAVAILABLE))
        .post(EnvironmentTerminalSpawnRequest.serializer(), EnvironmentTerminalOutputResult.serializer(), WL)
    public val listEnvironmentTerminals: BusinessHttpRoute<Unit, BusinessRequests.EnvironmentTerminalList, List<EnvironmentTerminalSummary>> =
        g("G64", GlobalBusiness::listEnvironmentTerminals, "/environments/terminals/list", EnvironmentTerminal,
        legacy = null,
        errors = arrayOf(INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY))
        .post(BusinessRequests.EnvironmentTerminalList.serializer(), ListSerializer(EnvironmentTerminalSummary.serializer()), Q)
    public val getEnvironmentTerminalDetails: BusinessHttpRoute<BusinessParameters.Terminal, Unit, EnvironmentTerminalSummary> =
        g("G65", GlobalBusiness::getEnvironmentTerminalDetails, "/environments/terminals/{ref}", EnvironmentTerminal,
        legacy = null,
        errors = arrayOf(INVALID_REQUEST, SHELL_NOT_REGISTERED))
        .get(terminalUrl, EnvironmentTerminalSummary.serializer(), Q)
    public val readEnvironmentTerminalOutput: BusinessHttpRoute<BusinessParameters.Terminal, BusinessRequests.EnvironmentTerminalRead, StdoutSlice> =
        g("G66", GlobalBusiness::readEnvironmentTerminalOutput, "/environments/terminals/{ref}/output", EnvironmentTerminal,
        legacy = null,
        errors = arrayOf(INVALID_REQUEST, SHELL_NOT_REGISTERED, OUTPUT_NOT_RETAINED, OFFSET_OUT_OF_RANGE))
        .post(terminalUrl, BusinessRequests.EnvironmentTerminalRead.serializer(), StdoutSlice.serializer(), Q)
    public val followEnvironmentTerminalOutput: BusinessHttpRoute<BusinessParameters.TerminalFollow, Unit, EnvironmentTerminalFollowChunk> =
        g("G67", GlobalBusiness::followEnvironmentTerminalOutput, "/environments/terminals/{ref}/output/follow", EnvironmentTerminal,
        legacy = null,
        errors = arrayOf(INVALID_REQUEST, SHELL_NOT_REGISTERED, OUTPUT_NOT_RETAINED, OFFSET_OUT_OF_RANGE))
        .watch(terminalFollowUrl, EnvironmentTerminalFollowChunk.serializer())
    public val writeEnvironmentTerminal: BusinessHttpRoute<BusinessParameters.Terminal, EnvironmentTerminalWriteRequest, EnvironmentTerminalOutputResult> =
        g("G68", GlobalBusiness::writeEnvironmentTerminal, "/environments/terminals/{ref}/write", EnvironmentTerminal,
        legacy = null,
        errors = arrayOf(INVALID_REQUEST, SHELL_NOT_REGISTERED, SHELL_STDIN_CLOSED, UNAVAILABLE))
        .post(terminalUrl, EnvironmentTerminalWriteRequest.serializer(), EnvironmentTerminalOutputResult.serializer(), WL)
    public val killEnvironmentTerminal: BusinessHttpRoute<BusinessParameters.Terminal, Unit, Unit> =
        g("G70", GlobalBusiness::killEnvironmentTerminal, "/environments/terminals/{ref}/kill", EnvironmentTerminal,
        legacy = null,
        errors = arrayOf(INVALID_REQUEST, SHELL_NOT_REGISTERED, UNAVAILABLE))
        .command(terminalUrl, W)
    public val listEnvironmentTerminalsFlow: BusinessHttpRoute<Unit, BusinessRequests.EnvironmentTerminalList, List<EnvironmentTerminalSummary>> =
        g("G71", GlobalBusiness::listEnvironmentTerminalsFlow, "/environments/terminals/list/changes", EnvironmentTerminal,
        legacy = null,
        errors = arrayOf(INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY))
        .post(BusinessRequests.EnvironmentTerminalList.serializer(), ListSerializer(EnvironmentTerminalSummary.serializer()), S, response = BusinessHttpResponse.Snapshot)

    public val listAllSchedules: BusinessHttpRoute<Unit, Unit, List<ManagedScheduleEntry>> =
        g("G72", GlobalBusiness::listAllSchedules, "/schedules", Global)
        .get(ListSerializer(ManagedScheduleEntry.serializer()), Q)
    /** Full catalog snapshots, rather than a lookup by schedule ID. */
    public val getSchedule: BusinessHttpRoute<Unit, Unit, List<ManagedScheduleEntry>> =
        g("G73", GlobalBusiness::getSchedulesFlow, "/schedules/changes", Global)
        .watch(noUrl, ListSerializer(ManagedScheduleEntry.serializer()))
    public val getSchedulesFlow: BusinessHttpRoute<Unit, Unit, List<ManagedScheduleEntry>> get() = getSchedule
    public val updateSchedule: BusinessHttpRoute<Unit, BusinessRequests.UpdateSchedule, ScheduleRecord> =
        g("G74", GlobalBusiness::updateSchedule, "/schedules/update", BusinessScope.ScheduleRecord,
        errors = arrayOf(SCHEDULE_NOT_FOUND, INVALID_SCHEDULE))
        .post(BusinessRequests.UpdateSchedule.serializer(), ScheduleRecord.serializer(), W)

    public val runGlobalWebSearch: BusinessHttpRoute<Unit, BusinessRequests.GlobalWebSearch, SearchResponse> =
        g("G75", GlobalBusiness::runGlobalWebSearch, "/tools/web-search", Global,
            legacy = null, errors = arrayOf(PROVIDER_UNAVAILABLE, PROVIDER_FAILED))
        .post(BusinessRequests.GlobalWebSearch.serializer(), SearchResponse.serializer(), WP)
    public val generateGlobalImage: BusinessHttpRoute<Unit, BusinessRequests.GenerateImage, GeneratedImagePayload> =
        g("G76", GlobalBusiness::generateGlobalImage, "/tools/generate-image", Global,
            legacy = null,
            errors = arrayOf(PROVIDER_UNAVAILABLE, PROVIDER_FAILED, UNSUPPORTED_IMAGE_INPUT))
        .post(BusinessRequests.GenerateImage.serializer(), GeneratedImagePayload.serializer(), WP)

    public val awaitEvents: BusinessHttpRoute<Unit, AwaitEventsRequest, AwaitEventsResult> =
        g("G79", GlobalBusiness::awaitEvents, "/events/await", Global, legacy = null,
        errors = arrayOf(SHELL_NOT_REGISTERED, SESSION_NOT_FOUND, AGENT_NOT_FOUND, ASK_NOT_FOUND))
        .post(noUrl, AwaitEventsRequest.serializer(), AwaitEventsResult.serializer(), S,
            recovery = BusinessRecovery.SingleSnapshot, response = BusinessHttpResponse.Snapshot)

    public val openSubscriptionStream: BusinessHttpRoute<Unit, OpenSubscriptionStreamRequest, SubscriptionStreamFrame> =
        BusinessOperation(BusinessFamily.Global, "G82", "openSubscriptionStream", "/subscriptions/streams", Global,
            setOf(INVALID_REQUEST, BUSY), legacy = null)
        .post(OpenSubscriptionStreamRequest.serializer(), SubscriptionStreamFrame.serializer(), S, response = BusinessHttpResponse.Snapshot)
    public val updateSubscriptionStream: BusinessHttpRoute<BusinessParameters.SubscriptionStream, UpdateSubscriptionStreamRequest, Unit> =
        BusinessOperation(BusinessFamily.Global, "G83", "updateSubscriptionStream", "/subscriptions/streams/{ref}/update", Global,
            setOf(INVALID_REQUEST, SUBSCRIPTION_STREAM_NOT_FOUND, BUSY), legacy = null)
        .command(subscriptionStreamUrl, UpdateSubscriptionStreamRequest.serializer(), Q)

    public val listSessionGroupHeads: BusinessHttpRoute<Unit, Unit, List<UnifiedSessionGroupSummary>> =
        g("G84", GlobalBusiness::listSessionGroupHeads, "/session-catalog/groups", Global, legacy = null)
        .get(ListSerializer(UnifiedSessionGroupSummary.serializer()), QX)
    public val listUnifiedSessionsInGroup: BusinessHttpRoute<Unit, UnifiedSessionGroupQuery, UnifiedSessionGroupPage> =
        g("G85", GlobalBusiness::listUnifiedSessionsInGroup, "/session-catalog/groups/query", Global,
            legacy = null, errors = arrayOf(INVALID_REQUEST))
        .post(UnifiedSessionGroupQuery.serializer(), UnifiedSessionGroupPage.serializer(), QX)
    public val listTaskSessions: BusinessHttpRoute<Unit, UnifiedTasksQuery, UnifiedTasksSnapshot> =
        g("G86", GlobalBusiness::listTaskSessions, "/session-catalog/tasks/query", Global, legacy = null)
        .post(UnifiedTasksQuery.serializer(), UnifiedTasksSnapshot.serializer(), QX)
    public val unifiedSessionCatalogNonce: BusinessHttpRoute<Unit, Unit, Long> =
        g("G87", GlobalBusiness::unifiedSessionCatalogNonce, "/session-catalog/changes", Global, legacy = null)
        .watch(noUrl, Long.serializer())

    public val getOAuthAttempt: BusinessHttpRoute<BusinessParameters.Attempt, Unit, OAuthAttemptState> =
        g("OA-GET", GlobalBusiness::getOAuthAttempt, "/oauth/attempts/{ref}", OAuthAttempt,
        legacy = null, errors = arrayOf(OAUTH_RESULT_UNAVAILABLE)).get(attemptUrl, OAuthAttemptState.serializer(), Q)
    public val observeOAuthAttempt: BusinessHttpRoute<BusinessParameters.Attempt, Unit, OAuthAttemptState> =
        g("OA-SSE", GlobalBusiness::observeOAuthAttempt, "/oauth/attempts/{ref}/changes", OAuthAttempt,
        legacy = null, errors = arrayOf(OAUTH_RESULT_UNAVAILABLE))
        .watch(attemptUrl, OAuthAttemptState.serializer(), BusinessRecovery.ReadOAuthAttempt)
    public val releasePendingOAuthAttempt: BusinessHttpRoute<BusinessParameters.Attempt, Unit, Unit> =
        g("OA-REL", GlobalBusiness::releasePendingOAuthAttempt,
        "/oauth/attempts/{ref}/release-pending", OAuthAttempt, legacy = null).command(attemptUrl, W)

    public val all: List<BusinessHttpRoute<*, *, *>> = listOf(
        listDeviceTokens, createDeviceToken, revokeDeviceToken, listPasskeys, deletePasskey, changeAccessPassword,
        logoutAllBrowserSessions, validateDirectory, listDirectories, evaluateContextPaths, getFrontendSettings,
        getFrontendSettingsFlow, compareAndSetFrontendSettings, getSettings, getSettingsFlow, compareAndSetSettings,
        listProviders, getProvidersFlow, upsertCodexApiProvider, updateProvider, deleteProvider, testProviderConnection,
        getProviderCatalogs, getProviderCatalogsFlow, refreshProviderModelCatalog,
        getProviderAccountUsage, getProviderAccountUsageFlow, refreshProviderAccountUsage, consumeProviderUsageReset,
        listAcpEnvironments, listAcpClientConfigs, upsertAcpClientConfig, deleteAcpClientConfig, probeAcpClientConfigOptions,
        startOAuthAttempt, reportFrontendError, cancelOAuthAttempt,
        getMcpServers, getMcpServersFlow, setMcpServerEnabled, reconnectMcpServer, logoutMcpServer,
        getSessionCatalog, getEnvironments, getEnvironmentsFlow, revokeEnvironment, renameEnvironment,
        createEnvironmentConnectCommand, getSessionEnvironmentId,
        getSessionGroupsNonceFlow, listSessionGroups, getSessionGroupNonceFlow, listSessionsInGroup, isRootAgent,
        createSession, spawnSession, queryAgentSql, getAgentSqlSchema, createSchedule, listSchedules, deleteSchedule,
        listMcpTools, callMcpTool, archiveSession, unarchiveSession, forkAgent, forkAgentHistory, deleteSession,
        spawnEnvironmentTerminal, listEnvironmentTerminals, getEnvironmentTerminalDetails,
        readEnvironmentTerminalOutput, followEnvironmentTerminalOutput, writeEnvironmentTerminal,
        killEnvironmentTerminal, listEnvironmentTerminalsFlow,
        listAllSchedules, getSchedule, updateSchedule,
        runGlobalWebSearch, generateGlobalImage, awaitEvents,
        openSubscriptionStream, updateSubscriptionStream,
        listSessionGroupHeads, listUnifiedSessionsInGroup, listTaskSessions, unifiedSessionCatalogNonce,
        getOAuthAttempt, observeOAuthAttempt, releasePendingOAuthAttempt,
    )
}

private fun g(
    id: String,
    function: KFunction<*>,
    path: String,
    scope: BusinessScope,
    requiresBearer: Boolean = false,
    legacy: String? = function.name,
    vararg errors: BusinessErrorCode,
): BusinessOperation = BusinessOperation(BusinessFamily.Global, id, function.name, path, scope, errors.toSet(), legacy, requiresBearer)
