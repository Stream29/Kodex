package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsSnapshot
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
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.contract.http.BusinessBudget.*
import io.github.stream29.kodex.rpc.contract.http.BusinessScope.*
import io.github.stream29.kodex.rpc.models.*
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
    public val getFrontendSettingsFlow: BusinessHttpRoute<Unit, Unit, CliFrontendSettings> =
        g("G12", GlobalBusiness::getFrontendSettingsFlow, "/settings/frontend/changes", Settings)
        .watch(noUrl, CliFrontendSettings.serializer())
    public val compareAndSetFrontendSettings: BusinessHttpRoute<Unit, BusinessRequests.CompareAndSet<CliFrontendSettings>, Boolean> =
        g("G13", GlobalBusiness::compareAndSetFrontendSettings,
        "/settings/frontend/compare-and-set", Settings, errors = arrayOf(INVALID_SETTINGS))
        .post(BusinessRequests.CompareAndSet.serializer(CliFrontendSettings.serializer()), Boolean.serializer(), WX)
    public val getSettingsFlow: BusinessHttpRoute<Unit, Unit, BackendSettings> =
        g("G15", GlobalBusiness::getSettingsFlow, "/settings/backend/changes", Settings)
        .watch(noUrl, BackendSettings.serializer())
    public val compareAndSetSettings: BusinessHttpRoute<Unit, BusinessRequests.CompareAndSet<BackendSettings>, Boolean> =
        g("G16", GlobalBusiness::compareAndSetSettings, "/settings/backend/compare-and-set",
        Settings, errors = arrayOf(INVALID_SETTINGS))
        .post(BusinessRequests.CompareAndSet.serializer(BackendSettings.serializer()), Boolean.serializer(), WX)

    // --- Providers Registry, Catalogs & Usage ---
    public val listProviders: BusinessHttpRoute<Unit, Unit, List<ProviderSummary>> =
        g("G88", GlobalBusiness::listProviders, "/providers", Provider)
        .get(ListSerializer(ProviderSummary.serializer()), Q)
    public val getProvidersFlow: BusinessHttpRoute<Unit, Unit, List<ProviderSummary>> =
        g("G89", GlobalBusiness::getProvidersFlow, "/providers/changes", Provider)
        .watch(noUrl, ListSerializer(ProviderSummary.serializer()))
    public val upsertApiKeyProvider: BusinessHttpRoute<Unit, UpsertApiKeyProviderRequest, ProviderSummary> =
        g("G90", GlobalBusiness::upsertApiKeyProvider, "/providers/codex-api", Provider,
        errors = arrayOf(INVALID_REQUEST, CREDENTIAL_NOT_FOUND, CREDENTIAL_LABEL_CONFLICT, PROVIDER_GENERATION_CONFLICT))
        .post(UpsertApiKeyProviderRequest.serializer(), ProviderSummary.serializer(), W)
    public val updateProvider: BusinessHttpRoute<Unit, UpdateProviderRequest, ProviderSummary> =
        g("G91", GlobalBusiness::updateProvider, "/providers/update", Provider,
        errors = arrayOf(INVALID_REQUEST, CREDENTIAL_NOT_FOUND, CREDENTIAL_LABEL_CONFLICT, PROVIDER_GENERATION_CONFLICT))
        .post(UpdateProviderRequest.serializer(), ProviderSummary.serializer(), W)
    public val deleteProvider: BusinessHttpRoute<Unit, BusinessRequests.ProviderId, Boolean> =
        g("G92", GlobalBusiness::deleteProvider, "/providers/delete", Provider)
        .post(BusinessRequests.ProviderId.serializer(), Boolean.serializer(), W)
    public val testProviderConnection: BusinessHttpRoute<Unit, BusinessRequests.ProviderId, TestProviderConnectionResult> =
        g("G93", GlobalBusiness::testProviderConnection, "/providers/test", Provider,
        errors = arrayOf(CREDENTIAL_NOT_FOUND))
        .post(BusinessRequests.ProviderId.serializer(), TestProviderConnectionResult.serializer(), W)
    public val getProviderCatalogsFlow: BusinessHttpRoute<Unit, Unit, List<ProviderCatalogEntry>> =
        g("G95", GlobalBusiness::getProviderCatalogsFlow, "/providers/catalogs/changes", Global)
        .watch(noUrl, ListSerializer(ProviderCatalogEntry.serializer()))
    public val refreshProviderModelCatalog: BusinessHttpRoute<Unit, BusinessRequests.ProviderId, ModelCatalogRefreshResult> =
        g("G96", GlobalBusiness::refreshProviderModelCatalog, "/providers/models/refresh", Provider,
        errors = arrayOf(CREDENTIAL_NOT_FOUND))
        .post(BusinessRequests.ProviderId.serializer(), ModelCatalogRefreshResult.serializer(), W)
    public val getProviderAccountUsageFlow: BusinessHttpRoute<BusinessParameters.Provider, Unit, SettingsAccountUsageState> =
        g("G98", GlobalBusiness::getProviderAccountUsageFlow, "/providers/{providerId}/usage/changes", Provider,
        errors = arrayOf(CREDENTIAL_NOT_FOUND))
        .watch(providerUrl, SettingsAccountUsageState.serializer())
    public val refreshProviderAccountUsage: BusinessHttpRoute<BusinessParameters.Provider, Unit, Unit> =
        g("G99", GlobalBusiness::refreshProviderAccountUsage, "/providers/{providerId}/usage/refresh", Provider,
        errors = arrayOf(CREDENTIAL_NOT_FOUND))
        .command(providerUrl, W)
    public val consumeProviderUsageReset: BusinessHttpRoute<BusinessParameters.Provider, BusinessRequests.ConsumeReset, CodexRateLimitResetOutcome> =
        g("G100", GlobalBusiness::consumeProviderUsageReset, "/providers/{providerId}/usage/consume-reset", Provider,
        errors = arrayOf(CREDENTIAL_NOT_FOUND))
        .post(providerUrl, BusinessRequests.ConsumeReset.serializer(), CodexRateLimitResetOutcome.serializer(), W)

    // --- ACP Client Profiles ---
    public val listAcpClientConfigs: BusinessHttpRoute<Unit, Unit, List<AcpClientConfig>> =
        g("G102", GlobalBusiness::listAcpClientConfigs, "/acp/clients", AcpConfig)
        .get(ListSerializer(AcpClientConfig.serializer()), QX)
    public val upsertAcpClientConfig: BusinessHttpRoute<Unit, BusinessRequests.UpsertAcpClientConfig, AcpClientConfig> =
        g("G103", GlobalBusiness::upsertAcpClientConfig, "/acp/clients", AcpConfig,
        errors = arrayOf(INVALID_REQUEST, ACP_CLIENT_CONFIG_CONFLICT))
        .post(BusinessRequests.UpsertAcpClientConfig.serializer(), AcpClientConfig.serializer(), W)
    public val deleteAcpClientConfig: BusinessHttpRoute<Unit, BusinessRequests.DeleteAcpClientConfig, Boolean> =
        g("G104", GlobalBusiness::deleteAcpClientConfig, "/acp/clients/delete", AcpConfig,
        errors = arrayOf(ACP_CLIENT_CONFIG_CONFLICT))
        .post(BusinessRequests.DeleteAcpClientConfig.serializer(), Boolean.serializer(), W)
    public val probeAcpClientConfigOptions: BusinessHttpRoute<Unit, BusinessRequests.ProbeAcpClientConfig, AcpClientConfig> =
        g("G105", GlobalBusiness::probeAcpClientConfigOptions, "/acp/clients/probe", AcpConfig,
        errors = arrayOf(INVALID_REQUEST, UNAVAILABLE))
        .post(BusinessRequests.ProbeAcpClientConfig.serializer(), AcpClientConfig.serializer(), W)

    public val startOAuthAttempt: BusinessHttpRoute<Unit, BusinessRequests.StartOAuth, OAuthAttemptStarted> =
        g("G25", GlobalBusiness::startOAuthAttempt, "/oauth/attempts", BusinessScope.OAuthTarget,
        errors = arrayOf(OAUTH_BUSY, INVALID_OAUTH_TARGET, CREDENTIAL_NOT_FOUND, CREDENTIAL_LABEL_CONFLICT))
        .post(BusinessRequests.StartOAuth.serializer(), OAuthAttemptStarted.serializer(), W, wait = 45.seconds)
    public val reportFrontendError: BusinessHttpRoute<Unit, BusinessRequests.FrontendError, Unit> =
        g("G26", GlobalBusiness::reportFrontendError, "/frontend-errors", Global)
        .command(noUrl, BusinessRequests.FrontendError.serializer(), W)
    public val cancelOAuthAttempt: BusinessHttpRoute<BusinessParameters.Attempt, Unit, Unit> =
        g("G27", GlobalBusiness::cancelOAuthAttempt, "/oauth/attempts/{ref}/cancel",
        OAuthAttempt)
        .command(attemptUrl, W)
    public val getMcpServersFlow: BusinessHttpRoute<Unit, Unit, List<McpManagedServerState>> =
        g("G30", GlobalBusiness::getMcpServersFlow, "/mcp/servers/changes", Global)
        .watch(noUrl, ListSerializer(McpManagedServerState.serializer()))
    public val reconnectMcpServer: BusinessHttpRoute<Unit, BusinessRequests.McpServer, Unit> =
        g("G32", GlobalBusiness::reconnectMcpServer, "/mcp/servers/reconnect", McpServer,
        errors = arrayOf(MCP_SERVER_NOT_FOUND, MCP_SERVER_DISABLED))
        .command(noUrl, BusinessRequests.McpServer.serializer(), W)
    public val logoutMcpServer: BusinessHttpRoute<Unit, BusinessRequests.McpServer, Unit> =
        g("G33", GlobalBusiness::logoutMcpServer, "/mcp/servers/logout", McpServer,
        errors = arrayOf(MCP_SERVER_NOT_FOUND, OAUTH_BUSY))
        .command(noUrl, BusinessRequests.McpServer.serializer(), W)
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
    // Root-session workspace refresh still uses this signal, separately from the unified catalog.
    public val isRootAgent: BusinessHttpRoute<BusinessParameters.Agent, Unit, Boolean> =
        g("G43", GlobalBusiness::isRootAgent, "/agents/{agentId}/is-root", PersistentAgent)
        .get(agentUrl, Boolean.serializer(), Q)
    public val spawnSession: BusinessHttpRoute<Unit, SessionSpawnRequest, SessionSpawnResult> =
        g("G45", GlobalBusiness::spawnSession, "/sessions/spawn", SpawnSource)
        .post(SessionSpawnRequest.serializer(), SessionSpawnResult.serializer(), W)
    public val deleteSchedule: BusinessHttpRoute<Unit, BusinessRequests.DeleteSchedule, Boolean> =
        g("G50", GlobalBusiness::deleteSchedule, "/schedules/delete", BusinessScope.ScheduleRecord)
        .post(BusinessRequests.DeleteSchedule.serializer(), Boolean.serializer(), W)
    public val forkAgentHistory: BusinessHttpRoute<BusinessParameters.Agent, BusinessRequests.HistoryBoundary, AgentId> =
        g("G56", GlobalBusiness::forkAgentHistory, "/agents/{agentId}/history/fork", HistoryWindow,
        errors = arrayOf(AGENT_NOT_FOUND, CACHE_NONCE_MISMATCH, INVALID_HISTORY_BOUNDARY, TURN_BUSY, FORK_NOT_ALLOWED))
        .post(agentUrl, BusinessRequests.HistoryBoundary.serializer(), AgentId.serializer(), W)
    public val deleteSession: BusinessHttpRoute<BusinessParameters.Root, Unit, Boolean> =
        g("G57", GlobalBusiness::deleteSession, "/sessions/{rootAgentId}/delete", SessionRoot,
        errors = arrayOf(SESSION_NOT_FOUND, SESSION_HAS_RUNNING_SUBAGENTS))
        .post(rootUrl, Boolean.serializer(), W)
    public val archiveSession: BusinessHttpRoute<BusinessParameters.Root, Unit, SessionArchiveReceipt> =
        g("G118", GlobalBusiness::archiveSession, "/sessions/{rootAgentId}/archive", SessionRoot,
        errors = arrayOf(SESSION_NOT_FOUND, SESSION_HAS_SCHEDULES))
        .post(rootUrl, SessionArchiveReceipt.serializer(), W)
    public val unarchiveSession: BusinessHttpRoute<BusinessParameters.Root, Unit, SessionArchiveReceipt> =
        g("G119", GlobalBusiness::unarchiveSession, "/sessions/{rootAgentId}/unarchive", SessionRoot,
        errors = arrayOf(SESSION_NOT_FOUND))
        .post(rootUrl, SessionArchiveReceipt.serializer(), W)

    public val followEnvironmentTerminalOutput: BusinessHttpRoute<BusinessParameters.TerminalFollow, Unit, EnvironmentTerminalOutputFrame> =
        g("G67", GlobalBusiness::followEnvironmentTerminalOutput, "/environments/terminals/{ref}/output/follow", EnvironmentTerminal,
        errors = arrayOf(INVALID_REQUEST, SHELL_NOT_REGISTERED, OUTPUT_NOT_RETAINED, OFFSET_OUT_OF_RANGE))
        .watch(terminalFollowUrl, EnvironmentTerminalOutputFrame.serializer(), BusinessRecovery.FiniteStream)
    public val killEnvironmentTerminal: BusinessHttpRoute<BusinessParameters.Terminal, Unit, Unit> =
        g("G70", GlobalBusiness::killEnvironmentTerminal, "/environments/terminals/{ref}/kill", EnvironmentTerminal,
        errors = arrayOf(INVALID_REQUEST, SHELL_NOT_REGISTERED, UNAVAILABLE))
        .command(terminalUrl, W)
    public val listEnvironmentTerminalsFlow: BusinessHttpRoute<Unit, BusinessRequests.EnvironmentTerminalList, List<EnvironmentTerminalSummary>> =
        g("G71", GlobalBusiness::listEnvironmentTerminalsFlow, "/environments/terminals/list/changes", EnvironmentTerminal,
        errors = arrayOf(INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY))
        .post(BusinessRequests.EnvironmentTerminalList.serializer(), ListSerializer(EnvironmentTerminalSummary.serializer()), S, response = BusinessHttpResponse.Snapshot)

    /** Full catalog snapshots, rather than a lookup by schedule ID. */
    public val getSchedulesFlow: BusinessHttpRoute<Unit, Unit, List<ManagedScheduleEntry>> =
        g("G73", GlobalBusiness::getSchedulesFlow, "/schedules/changes", Global)
        .watch(noUrl, ListSerializer(ManagedScheduleEntry.serializer()))
    public val updateSchedule: BusinessHttpRoute<Unit, BusinessRequests.UpdateSchedule, ScheduleRecord> =
        g("G74", GlobalBusiness::updateSchedule, "/schedules/update", BusinessScope.ScheduleRecord,
        errors = arrayOf(SCHEDULE_NOT_FOUND, INVALID_SCHEDULE))
        .post(BusinessRequests.UpdateSchedule.serializer(), ScheduleRecord.serializer(), W)

    public val turnErrors: BusinessHttpRoute<Unit, Unit, AgentTurnError> =
        g("A54", GlobalBusiness::turnErrors, "/turn/errors", Global)
        .watch(noUrl, AgentTurnError.serializer(), BusinessRecovery.FiniteStream)

    public val readCatalog: BusinessHttpRoute<Unit, CatalogReadQuery, CatalogReadResult> =
        g("G120", GlobalBusiness::readCatalog, "/session-catalog/read", Global, errors = arrayOf(INVALID_REQUEST))
            .post(noUrl, CatalogReadQuery.serializer(), CatalogReadResult.serializer(), QX,
                recovery = BusinessRecovery.RetrySameQuery)
    public val readTabs: BusinessHttpRoute<Unit, TabsQuery, TabsSnapshot> =
        g("G121", GlobalBusiness::readTabs, "/session-catalog/tabs", Global, errors = arrayOf(INVALID_REQUEST))
            .post(noUrl, TabsQuery.serializer(), TabsSnapshot.serializer(), Q,
                recovery = BusinessRecovery.RetrySameQuery)
    public val listSessionGroupHeads: BusinessHttpRoute<Unit, Unit, List<UnifiedSessionGroupSummary>> =
        g("G84", GlobalBusiness::listSessionGroupHeads, "/session-catalog/groups", Global)
        .get(ListSerializer(UnifiedSessionGroupSummary.serializer()), QX)
    public val listUnifiedSessionsInGroup: BusinessHttpRoute<Unit, UnifiedSessionGroupQuery, UnifiedSessionGroupPage> =
        g("G85", GlobalBusiness::listUnifiedSessionsInGroup, "/session-catalog/groups/query", Global,
            errors = arrayOf(INVALID_REQUEST))
        .post(UnifiedSessionGroupQuery.serializer(), UnifiedSessionGroupPage.serializer(), QX)
    public val listTaskSessions: BusinessHttpRoute<Unit, UnifiedTasksQuery, UnifiedTasksSnapshot> =
        g("G86", GlobalBusiness::listTaskSessions, "/session-catalog/tasks/query", Global,
            errors = arrayOf(INVALID_REQUEST))
        .post(UnifiedTasksQuery.serializer(), UnifiedTasksSnapshot.serializer(), QX)
    public val unifiedSessionCatalogNonce: BusinessHttpRoute<Unit, Unit, Long> =
        g("G87", GlobalBusiness::unifiedSessionCatalogNonce, "/session-catalog/changes", Global)
        .watch(noUrl, Long.serializer())

    public val listSubagents: BusinessHttpRoute<BusinessParameters.Agent, SubagentsQuery, SubagentsSnapshot> =
        g("G106", GlobalBusiness::listSubagents, "/session-catalog/agents/{agentId}/subagents", Global,
            errors = arrayOf(AGENT_NOT_FOUND, INVALID_REQUEST))
        .post(agentUrl, SubagentsQuery.serializer(), SubagentsSnapshot.serializer(), QX)

    // Workspace metadata and local open target the requested environment directly.
    public val listWorkspaceEntries: BusinessHttpRoute<Unit, WorkspaceEntriesQuery, WorkspaceEntriesResult> =
        g("G107", GlobalBusiness::listWorkspaceEntries, "/workspace/entries/list", Directory,
            errors = arrayOf(INVALID_ENVIRONMENT_OR_DIRECTORY))
        .post(WorkspaceEntriesQuery.serializer(), WorkspaceEntriesResult.serializer(), QD)
    public val openWorkspaceFileLocally: BusinessHttpRoute<Unit, WorkspaceFileQuery, WorkspaceFileOpenLocalResult> =
        g("G109", GlobalBusiness::openWorkspaceFileLocally, "/workspace/files/open-local", Directory,
            errors = arrayOf(INVALID_ENVIRONMENT_OR_DIRECTORY))
        .post(WorkspaceFileQuery.serializer(), WorkspaceFileOpenLocalResult.serializer(), W)

    // --- Environment Shell Catalog (G110-G114) ---
    public val listEnvironmentShells: BusinessHttpRoute<BusinessParameters.Environment, Unit, EnvironmentShellCatalog> =
        g("G110", GlobalBusiness::listEnvironmentShells, "/environments/{environmentId}/shells", Environment,
            errors = arrayOf(INVALID_ENVIRONMENT_OR_DIRECTORY))
        .get(environmentUrl, EnvironmentShellCatalog.serializer(), Q)
    public val upsertEnvironmentShell: BusinessHttpRoute<Unit, UpsertEnvironmentShellRequest, EnvironmentShellCatalog> =
        g("G111", GlobalBusiness::upsertEnvironmentShell, "/environments/shells", Environment,
            errors = arrayOf(INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY, SHELL_NOT_REGISTERED))
        .post(UpsertEnvironmentShellRequest.serializer(), EnvironmentShellCatalog.serializer(), W)
    public val deleteEnvironmentShell: BusinessHttpRoute<Unit, DeleteEnvironmentShellRequest, EnvironmentShellCatalog> =
        g("G112", GlobalBusiness::deleteEnvironmentShell, "/environments/shells/delete", Environment,
            errors = arrayOf(INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY, SHELL_NOT_REGISTERED))
        .post(DeleteEnvironmentShellRequest.serializer(), EnvironmentShellCatalog.serializer(), W)
    public val setEnvironmentDefaultShell: BusinessHttpRoute<Unit, SetEnvironmentDefaultShellRequest, EnvironmentShellCatalog> =
        g("G113", GlobalBusiness::setEnvironmentDefaultShell, "/environments/shells/set-default", Environment,
            errors = arrayOf(INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY, SHELL_NOT_REGISTERED))
        .post(SetEnvironmentDefaultShellRequest.serializer(), EnvironmentShellCatalog.serializer(), W)
    public val refreshEnvironmentShells: BusinessHttpRoute<BusinessParameters.Environment, Unit, EnvironmentShellCatalog> =
        g("G114", GlobalBusiness::refreshEnvironmentShells, "/environments/{environmentId}/shells/refresh", Environment,
            errors = arrayOf(INVALID_ENVIRONMENT_OR_DIRECTORY, UNAVAILABLE))
        .post(environmentUrl, EnvironmentShellCatalog.serializer(), W)

    public val observeOAuthAttempt: BusinessHttpRoute<BusinessParameters.Attempt, Unit, OAuthAttemptState> =
        g("OA-SSE", GlobalBusiness::observeOAuthAttempt, "/oauth/attempts/{ref}/changes", OAuthAttempt,
        errors = arrayOf(OAUTH_RESULT_UNAVAILABLE))
        .watch(attemptUrl, OAuthAttemptState.serializer())
    public val releasePendingOAuthAttempt: BusinessHttpRoute<BusinessParameters.Attempt, Unit, Unit> =
        g("OA-REL", GlobalBusiness::releasePendingOAuthAttempt,
        "/oauth/attempts/{ref}/release-pending", OAuthAttempt).command(attemptUrl, W)

    public val getAcpClientAccountUsageFlow: BusinessHttpRoute<BusinessParameters.AcpClient, Unit, AcpAccountUsageState> =
        g("G116", GlobalBusiness::getAcpClientAccountUsageFlow, "/acp/clients/{clientId}/usage/changes", AcpConfig,
        errors = arrayOf(ACP_CLIENT_NOT_FOUND))
        .watch(acpClientUrl, AcpAccountUsageState.serializer())
    public val refreshAcpClientAccountUsage: BusinessHttpRoute<BusinessParameters.AcpClient, BusinessRequests.RefreshAcpClientUsage, Unit> =
        g("G117", GlobalBusiness::refreshAcpClientAccountUsage, "/acp/clients/{clientId}/usage/refresh", AcpConfig,
        errors = arrayOf(INVALID_REQUEST, ACP_CLIENT_NOT_FOUND))
        .command(acpClientUrl, BusinessRequests.RefreshAcpClientUsage.serializer(), W)

    public val all: List<BusinessHttpRoute<*, *, *>> = listOf(
        listDeviceTokens, createDeviceToken, revokeDeviceToken, listPasskeys, deletePasskey, changeAccessPassword,
        logoutAllBrowserSessions, validateDirectory, listDirectories,
        getFrontendSettingsFlow, compareAndSetFrontendSettings, getSettingsFlow, compareAndSetSettings,
        listProviders, getProvidersFlow, upsertApiKeyProvider, updateProvider, deleteProvider, testProviderConnection,
        getProviderCatalogsFlow, refreshProviderModelCatalog,
        getProviderAccountUsageFlow, refreshProviderAccountUsage, consumeProviderUsageReset,
        listAcpClientConfigs, upsertAcpClientConfig, deleteAcpClientConfig, probeAcpClientConfigOptions,
        getAcpClientAccountUsageFlow, refreshAcpClientAccountUsage,
        startOAuthAttempt, reportFrontendError, cancelOAuthAttempt,
        getMcpServersFlow, reconnectMcpServer, logoutMcpServer,
        getEnvironmentsFlow, revokeEnvironment, renameEnvironment, createEnvironmentConnectCommand,
        isRootAgent, spawnSession, deleteSchedule,
        forkAgentHistory, deleteSession, archiveSession, unarchiveSession,
        followEnvironmentTerminalOutput, killEnvironmentTerminal, listEnvironmentTerminalsFlow,
        getSchedulesFlow, updateSchedule,
        turnErrors,
        readCatalog, readTabs,
        listSessionGroupHeads, listUnifiedSessionsInGroup, listTaskSessions, unifiedSessionCatalogNonce, listSubagents,
        listWorkspaceEntries, openWorkspaceFileLocally,
        listEnvironmentShells, upsertEnvironmentShell, deleteEnvironmentShell,
        setEnvironmentDefaultShell, refreshEnvironmentShells,
        observeOAuthAttempt, releasePendingOAuthAttempt,
    )
}

private fun g(
    id: String,
    function: KFunction<*>,
    path: String,
    scope: BusinessScope,
    vararg errors: BusinessErrorCode,
): BusinessOperation = BusinessOperation(BusinessFamily.Global, id, function.name, path, scope, errors.toSet())
