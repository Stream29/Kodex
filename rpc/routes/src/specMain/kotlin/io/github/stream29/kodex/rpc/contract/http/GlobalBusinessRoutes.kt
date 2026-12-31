package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.AgentSqlQueryResult
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogInvalidation
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsSnapshot
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAccountUsageState
import io.github.stream29.kodex.app.settings.contract.TestProviderConnectionResult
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
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.nullable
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
    public val accountEmail: BusinessHttpRoute<Unit, Unit, AccountEmailStatus> =
        g("G147", GlobalBusiness::accountEmail, "/access/email", Access)
            .get(AccountEmailStatus.serializer(), Q)
    public val sendAccountEmailCode: BusinessHttpRoute<Unit, AccountEmailCodeRequest, EmailCodeResult> =
        g("G148", GlobalBusiness::sendAccountEmailCode, "/access/email/code", Access,
            EMAIL_VERIFICATION_DISABLED)
            .post(AccountEmailCodeRequest.serializer(), EmailCodeResult.serializer(), W)
    public val confirmAccountEmail: BusinessHttpRoute<Unit, ConfirmEmailRequest, EmailConfirmation> =
        g("G149", GlobalBusiness::confirmAccountEmail, "/access/email/confirm", Access,
            EMAIL_VERIFICATION_DISABLED)
            .post(ConfirmEmailRequest.serializer(), EmailConfirmation.serializer(), W)
    public val logoutAllBrowserSessions: BusinessHttpRoute<Unit, Unit, Unit> =
        g("G07", GlobalBusiness::logoutAllBrowserSessions, "/access/browser-sessions/logout-all", Access)
        .command(noUrl, W)
    public val updateProfile: BusinessHttpRoute<Unit, UpdateProfileRequest, Unit> =
        g("G123", GlobalBusiness::updateProfile, "/access/profile", Access)
            .command(noUrl, UpdateProfileRequest.serializer(), W)
    public val getTenant: BusinessHttpRoute<Unit, Unit, TenantInfo> =
        g("G124", GlobalBusiness::getTenant, "/tenant", Access).get(TenantInfo.serializer(), Q)
    public val updateTenantName: BusinessHttpRoute<Unit, UpdateTenantNameRequest, Unit> =
        g("G125", GlobalBusiness::updateTenantName, "/tenant/name", Access)
            .command(noUrl, UpdateTenantNameRequest.serializer(), W)
    public val listTenantMembers: BusinessHttpRoute<Unit, Unit, List<TenantMemberInfo>> =
        g("G126", GlobalBusiness::listTenantMembers, "/tenant/members", Access)
            .get(ListSerializer(TenantMemberInfo.serializer()), QX)
    public val updateMemberRole: BusinessHttpRoute<Unit, UpdateMemberRoleRequest, Unit> =
        g("G127", GlobalBusiness::updateMemberRole, "/tenant/members/role", Access, LAST_OWNER_PROTECTED)
            .command(noUrl, UpdateMemberRoleRequest.serializer(), W)
    public val transferTenantOwnership: BusinessHttpRoute<Unit, TransferTenantOwnershipRequest, Unit> =
        g("G144", GlobalBusiness::transferTenantOwnership, "/tenant/ownership/transfer", Access)
            .command(noUrl, TransferTenantOwnershipRequest.serializer(), W)
    public val transferResourceScope: BusinessHttpRoute<Unit, BusinessRequests.TransferResourceScope, ResourceScopeTransferReceipt> =
        g("G145", GlobalBusiness::transferResourceScope, "/resources/scope/transfer", Global,
            INVALID_REQUEST, FORBIDDEN, CREDENTIAL_NOT_FOUND, INVALID_ENVIRONMENT_OR_DIRECTORY,
            MCP_SERVER_NOT_FOUND, ACP_CLIENT_NOT_FOUND, RESOURCE_NAME_CONFLICT, CREDENTIAL_LABEL_CONFLICT,
            INPUT_REJECTED, TARGET_REJECTED)
            .post(BusinessRequests.TransferResourceScope.serializer(), ResourceScopeTransferReceipt.serializer(), W)
    public val removeMember: BusinessHttpRoute<Unit, RemoveMemberRequest, MemberRemovalResult> =
        g("G128", GlobalBusiness::removeMember, "/tenant/members/remove", Access, LAST_OWNER_PROTECTED)
            .post(RemoveMemberRequest.serializer(), MemberRemovalResult.serializer(), W)
    public val listTenantInvitations: BusinessHttpRoute<Unit, TenantInvitationQuery, List<TenantInvitationInfo>> =
        g("G129", GlobalBusiness::listTenantInvitations, "/tenant/invitations/page", Access)
            .post(TenantInvitationQuery.serializer(), ListSerializer(TenantInvitationInfo.serializer()), QI)
    public val createTenantInvitation: BusinessHttpRoute<Unit, CreateTenantInvitationRequest, IssuedTenantInvitation> =
        g("G130", GlobalBusiness::createTenantInvitation, "/tenant/invitations", Access, INVALID_INVITATION)
            .post(CreateTenantInvitationRequest.serializer(), IssuedTenantInvitation.serializer(), W)
    public val revokeTenantInvitation: BusinessHttpRoute<Unit, RevokeTenantInvitationRequest, Boolean> =
        g("G131", GlobalBusiness::revokeTenantInvitation, "/tenant/invitations/revoke", Access, INVALID_INVITATION)
            .post(RevokeTenantInvitationRequest.serializer(), Boolean.serializer(), W)

    public val getSharedSettings: BusinessHttpRoute<Unit, Unit, SharedSettingsSnapshot> =
        g("G132", GlobalBusiness::getSharedSettings, "/settings/shared", Settings)
            .get(SharedSettingsSnapshot.serializer(), QX)
    public val getSharedSettingsFlow: BusinessHttpRoute<Unit, Unit, SharedSettingsSnapshot> =
        g("G133", GlobalBusiness::getSharedSettingsFlow, "/settings/shared/changes", Settings)
            .watch(noUrl, SharedSettingsSnapshot.serializer())
    public val compareAndSetUserSettings: BusinessHttpRoute<Unit, CompareAndSetUserSettingsRequest, SharedSettingsSnapshot?> =
        g("G134", GlobalBusiness::compareAndSetUserSettings, "/settings/shared/user/compare-and-set", Settings,
            INVALID_SETTINGS, INVALID_ENVIRONMENT_OR_DIRECTORY, UNAVAILABLE, INPUT_REJECTED, TARGET_REJECTED)
            .post(CompareAndSetUserSettingsRequest.serializer(), SharedSettingsSnapshot.serializer().nullable, WX)
    public val compareAndSetTenantSettings: BusinessHttpRoute<Unit, CompareAndSetTenantSettingsRequest, SharedSettingsSnapshot?> =
        g("G135", GlobalBusiness::compareAndSetTenantSettings, "/settings/shared/tenant/compare-and-set", Settings,
            INVALID_SETTINGS, INVALID_ENVIRONMENT_OR_DIRECTORY, UNAVAILABLE, INPUT_REJECTED, TARGET_REJECTED)
            .post(CompareAndSetTenantSettingsRequest.serializer(), SharedSettingsSnapshot.serializer().nullable, WX)
    public val listUserNotificationHooks: BusinessHttpRoute<Unit, BusinessRequests.ListHooks, HookListFrame> =
        g("G136", GlobalBusiness::listUserNotificationHooks, "/user/notification-hooks/list", Settings)
            .post(
                noUrl,
                BusinessRequests.ListHooks.serializer(),
                HookListFrame.serializer(),
                S,
                wait = 30.seconds,
                recovery = BusinessRecovery.FiniteStream,
                response = BusinessHttpResponse.Snapshot,
            )
    public val saveUserNotificationHook: BusinessHttpRoute<Unit, SaveUserNotificationHookRequest, SaveUserNotificationHookReceipt> =
        g("G137", GlobalBusiness::saveUserNotificationHook, "/user/notification-hooks/save", Settings,
            RESOURCE_NAME_CONFLICT, INVALID_ENVIRONMENT_OR_DIRECTORY, NOT_FOUND, USER_NOTIFICATION_HOOK_CONFLICT,
            INPUT_REJECTED, TARGET_REJECTED)
            .post(SaveUserNotificationHookRequest.serializer(), SaveUserNotificationHookReceipt.serializer(), W)
    public val deleteUserNotificationHook: BusinessHttpRoute<Unit, BusinessRequests.DeleteHook, Boolean> =
        g("G138", GlobalBusiness::deleteUserNotificationHook, "/user/notification-hooks/delete", Settings,
            INPUT_REJECTED, TARGET_REJECTED)
            .post(BusinessRequests.DeleteHook.serializer(), Boolean.serializer(), W)

    // --- Providers Registry, Catalogs & Usage ---
    public val getProvidersFlow: BusinessHttpRoute<Unit, Unit, List<ProviderSummary>> =
        g("G89", GlobalBusiness::getProvidersFlow, "/providers/changes", Provider)
        .watch(noUrl, ListSerializer(ProviderSummary.serializer()))
    public val upsertApiKeyProvider: BusinessHttpRoute<Unit, UpsertApiKeyProviderWireRequest, ProviderSummary> =
        g("G90", GlobalBusiness::upsertApiKeyProvider, "/providers/codex-api", Provider,
        errors = arrayOf(INVALID_REQUEST, CREDENTIAL_NOT_FOUND, CREDENTIAL_LABEL_CONFLICT, INVALID_ENVIRONMENT_OR_DIRECTORY, UNAVAILABLE, INPUT_REJECTED, TARGET_REJECTED))
        .post(UpsertApiKeyProviderWireRequest.serializer(), ProviderSummary.serializer(), WX)
    public val updateProvider: BusinessHttpRoute<Unit, UpdateProviderWireRequest, ProviderSummary> =
        g("G91", GlobalBusiness::updateProvider, "/providers/update", Provider,
        errors = arrayOf(INVALID_REQUEST, CREDENTIAL_NOT_FOUND, CREDENTIAL_LABEL_CONFLICT, INVALID_ENVIRONMENT_OR_DIRECTORY, UNAVAILABLE, INPUT_REJECTED, TARGET_REJECTED))
        .post(UpdateProviderWireRequest.serializer(), ProviderSummary.serializer(), WX)
    public val deleteProvider: BusinessHttpRoute<Unit, BusinessRequests.ProviderId, Boolean> =
        g("G92", GlobalBusiness::deleteProvider, "/providers/delete", Provider, CREDENTIAL_NOT_FOUND)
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
    public val getProviderAccountUsage: BusinessHttpRoute<BusinessParameters.Provider, Unit, SettingsAccountUsageState> =
        g("G98", GlobalBusiness::getProviderAccountUsage, "/providers/{providerId}/usage", Provider,
        errors = arrayOf(CREDENTIAL_NOT_FOUND))
        .get(providerUrl, SettingsAccountUsageState.serializer(), Q)
    public val refreshProviderAccountUsage: BusinessHttpRoute<BusinessParameters.Provider, BusinessRequests.WriteScope, SettingsAccountUsageState> =
        g("G99", GlobalBusiness::refreshProviderAccountUsage, "/providers/{providerId}/usage/refresh", Provider,
        errors = arrayOf(CREDENTIAL_NOT_FOUND))
        .post(providerUrl, BusinessRequests.WriteScope.serializer(), SettingsAccountUsageState.serializer(), W)
    public val consumeProviderUsageReset: BusinessHttpRoute<BusinessParameters.Provider, BusinessRequests.ConsumeReset, CodexRateLimitResetOutcome> =
        g("G100", GlobalBusiness::consumeProviderUsageReset, "/providers/{providerId}/usage/consume-reset", Provider,
        errors = arrayOf(CREDENTIAL_NOT_FOUND, USAGE_RESET_NOT_AVAILABLE))
        .post(providerUrl, BusinessRequests.ConsumeReset.serializer(), CodexRateLimitResetOutcome.serializer(), W)

    // --- ACP Client Profiles ---
    public val listAcpClientConfigs: BusinessHttpRoute<Unit, Unit, List<AcpClientConfig>> =
        g("G102", GlobalBusiness::listAcpClientConfigs, "/acp/clients", AcpConfig)
        .get(ListSerializer(AcpClientConfig.serializer()), QX)
    public val upsertAcpClientConfig: BusinessHttpRoute<Unit, BusinessRequests.UpsertAcpClientConfig, AcpClientConfig> =
        g("G103", GlobalBusiness::upsertAcpClientConfig, "/acp/clients", AcpConfig,
        errors = arrayOf(INVALID_REQUEST, ACP_CLIENT_CONFIG_CONFLICT, RESOURCE_NAME_CONFLICT, INVALID_ENVIRONMENT_OR_DIRECTORY, INPUT_REJECTED, TARGET_REJECTED))
        .post(BusinessRequests.UpsertAcpClientConfig.serializer(), AcpClientConfig.serializer(), W)
    public val deleteAcpClientConfig: BusinessHttpRoute<Unit, BusinessRequests.DeleteAcpClientConfig, Boolean> =
        g("G104", GlobalBusiness::deleteAcpClientConfig, "/acp/clients/delete", AcpConfig)
        .post(BusinessRequests.DeleteAcpClientConfig.serializer(), Boolean.serializer(), W)
    public val probeAcpClientConfigOptions: BusinessHttpRoute<Unit, BusinessRequests.ProbeAcpClientConfig, AcpClientConfig> =
        g("G105", GlobalBusiness::probeAcpClientConfigOptions, "/acp/clients/probe", AcpConfig,
        errors = arrayOf(INVALID_REQUEST, ACP_CLIENT_NOT_FOUND, UNAVAILABLE))
        .post(BusinessRequests.ProbeAcpClientConfig.serializer(), AcpClientConfig.serializer(), W)

    public val getMcpOAuthRedirectUri: BusinessHttpRoute<Unit, Unit, McpOAuthRedirectUri> =
        g("G122", GlobalBusiness::getMcpOAuthRedirectUri, "/oauth/mcp/redirect-uri", Global,
        errors = arrayOf(UNAVAILABLE, INVALID_OAUTH_TARGET))
        .get(McpOAuthRedirectUri.serializer(), Q)
    public val startOAuthAttempt: BusinessHttpRoute<Unit, BusinessRequests.StartOAuth, OAuthAttemptStarted> =
        g("G25", GlobalBusiness::startOAuthAttempt, "/oauth/attempts", BusinessScope.OAuthTarget,
        errors = arrayOf(OAUTH_BUSY, INVALID_OAUTH_TARGET, CREDENTIAL_NOT_FOUND, CREDENTIAL_LABEL_CONFLICT, MCP_SERVER_NOT_FOUND, MCP_SERVER_DISABLED, UNAVAILABLE))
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
    public val listMcpServers: BusinessHttpRoute<Unit, Unit, List<McpManagedServerState>> =
        g("G139", GlobalBusiness::listMcpServers, "/mcp/servers", McpServer)
            .get(ListSerializer(McpManagedServerState.serializer()), QX)
    public val saveMcpServer: BusinessHttpRoute<Unit, SaveMcpServerRequest, Unit> =
        g("G140", GlobalBusiness::saveMcpServer, "/mcp/servers/save", McpServer,
            RESOURCE_NAME_CONFLICT, INVALID_ENVIRONMENT_OR_DIRECTORY, MCP_SERVER_NOT_FOUND, MCP_SERVER_CONFLICT, OAUTH_BUSY)
            .command(noUrl, SaveMcpServerRequest.serializer(), W)
    public val deleteMcpServer: BusinessHttpRoute<Unit, DeleteMcpServerRequest, Unit> =
        g("G141", GlobalBusiness::deleteMcpServer, "/mcp/servers/delete", McpServer,
            MCP_SERVER_NOT_FOUND, MCP_SERVER_CONFLICT, OAUTH_BUSY, TARGET_REJECTED)
            .command(noUrl, DeleteMcpServerRequest.serializer(), W)
    public val setMcpServerEnabled: BusinessHttpRoute<Unit, SetMcpServerEnabledRequest, McpServerMutationReceipt> =
        g("G142", GlobalBusiness::setMcpServerEnabled, "/mcp/servers/enabled", McpServer,
            INVALID_ENVIRONMENT_OR_DIRECTORY, MCP_SERVER_NOT_FOUND, MCP_SERVER_CONFLICT, OAUTH_BUSY, UNAVAILABLE, TARGET_REJECTED)
            .post(SetMcpServerEnabledRequest.serializer(), McpServerMutationReceipt.serializer(), W)
    public val loginMcpServer: BusinessHttpRoute<Unit, BusinessRequests.McpServer, OAuthAttemptStarted> =
        g("G143", GlobalBusiness::loginMcpServer, "/mcp/servers/login", McpServer,
            MCP_SERVER_NOT_FOUND, MCP_SERVER_DISABLED, OAUTH_BUSY, INVALID_OAUTH_TARGET)
            .post(BusinessRequests.McpServer.serializer(), OAuthAttemptStarted.serializer(), W, wait = 45.seconds)
    public val reconnectMcpServer: BusinessHttpRoute<Unit, ReconnectMcpServerRequest, McpServerMutationReceipt> =
        g("G32", GlobalBusiness::reconnectMcpServer, "/mcp/servers/reconnect", McpServer,
        errors = arrayOf(MCP_SERVER_NOT_FOUND, MCP_SERVER_DISABLED, UNAVAILABLE, TARGET_REJECTED))
        .post(ReconnectMcpServerRequest.serializer(), McpServerMutationReceipt.serializer(), W)
    public val logoutMcpServer: BusinessHttpRoute<Unit, BusinessRequests.McpServer, Unit> =
        g("G33", GlobalBusiness::logoutMcpServer, "/mcp/servers/logout", McpServer,
        errors = arrayOf(MCP_SERVER_NOT_FOUND, OAUTH_BUSY))
        .command(noUrl, BusinessRequests.McpServer.serializer(), W)
    public val getEnvironmentsFlow: BusinessHttpRoute<Unit, Unit, List<EnvironmentDescriptor>> =
        g("G36", GlobalBusiness::getEnvironmentsFlow, "/environments/changes", Global)
        .watch(noUrl, ListSerializer(EnvironmentDescriptor.serializer()))
    public val revokeEnvironment: BusinessHttpRoute<Unit, BusinessRequests.RevokeEnvironment, EnvironmentRevokeReceipt> =
        g("G37", GlobalBusiness::revokeEnvironment, "/environments/revoke", Environment,
        errors = arrayOf(INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY, INPUT_REJECTED, TARGET_REJECTED))
        .post(BusinessRequests.RevokeEnvironment.serializer(), EnvironmentRevokeReceipt.serializer(), W)
    public val renameEnvironment: BusinessHttpRoute<Unit, BusinessRequests.RenameEnvironment, EnvironmentDescriptor> =
        g("G61", GlobalBusiness::renameEnvironment, "/environments/rename", Environment,
        errors = arrayOf(INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY, RESOURCE_NAME_CONFLICT, INPUT_REJECTED, TARGET_REJECTED))
        .post(BusinessRequests.RenameEnvironment.serializer(), EnvironmentDescriptor.serializer(), W)
    public val createEnvironmentConnectCommand: BusinessHttpRoute<Unit, EnvironmentConnectRequest, EnvironmentConnectCommand> =
        g("G62", GlobalBusiness::createEnvironmentConnectCommand, "/environments/connect-command", Environment,
        errors = arrayOf(INVALID_REQUEST, UNAVAILABLE, INPUT_REJECTED))
        .post(EnvironmentConnectRequest.serializer(), EnvironmentConnectCommand.serializer(), W)
    public val spawnSession: BusinessHttpRoute<Unit, SessionSpawnRequest, SessionSpawnResult> =
        g("G45", GlobalBusiness::spawnSession, "/sessions/spawn", SpawnSource)
        .post(SessionSpawnRequest.serializer(), SessionSpawnResult.serializer(), W)
    public val deleteSchedule: BusinessHttpRoute<Unit, BusinessRequests.DeleteSchedule, Boolean> =
        g("G50", GlobalBusiness::deleteSchedule, "/schedules/delete", BusinessScope.ScheduleRecord)
        .post(BusinessRequests.DeleteSchedule.serializer(), Boolean.serializer(), W)
    public val forkAgentHistory: BusinessHttpRoute<BusinessParameters.Agent, AgentForkSelection, AgentId> =
        g("G56", GlobalBusiness::forkAgentHistory, "/agents/{agentId}/history/fork", ForkSource,
        errors = arrayOf(AGENT_NOT_FOUND, REVERT_CLOCK_MISMATCH, INVALID_HISTORY_BOUNDARY, TURN_BUSY, FORK_NOT_ALLOWED, INPUT_REJECTED, TARGET_REJECTED))
        .post(agentUrl, AgentForkSelection.serializer(), AgentId.serializer(), W)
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
        errors = arrayOf(INVALID_REQUEST, SHELL_NOT_REGISTERED, OUTPUT_NOT_RETAINED, OFFSET_OUT_OF_RANGE, BUSY, UNAVAILABLE))
        .watch(terminalFollowUrl, EnvironmentTerminalOutputFrame.serializer(), BusinessRecovery.FiniteStream)
    public val killEnvironmentTerminal: BusinessHttpRoute<BusinessParameters.Terminal, Unit, Unit> =
        g("G70", GlobalBusiness::killEnvironmentTerminal, "/environments/terminals/{ref}/kill", EnvironmentTerminal,
        errors = arrayOf(INVALID_REQUEST, SHELL_NOT_REGISTERED, UNAVAILABLE))
        .command(terminalUrl, W)
    public val listEnvironmentTerminalsFlow: BusinessHttpRoute<Unit, BusinessRequests.EnvironmentTerminalList, List<EnvironmentTerminalSummary>> =
        g("G71", GlobalBusiness::listEnvironmentTerminalsFlow, "/environments/terminals/list/changes", TerminalList,
        errors = arrayOf(INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY))
        .post(BusinessRequests.EnvironmentTerminalList.serializer(), ListSerializer(EnvironmentTerminalSummary.serializer()), S, response = BusinessHttpResponse.Snapshot)

    /** Full catalog snapshots, rather than a lookup by schedule ID. */
    public val listAllSchedules: BusinessHttpRoute<Unit, Unit, List<ManagedScheduleEntry>> =
        g("G73", GlobalBusiness::listAllSchedules, "/schedules", PersonalSchedules)
        .get(ListSerializer(ManagedScheduleEntry.serializer()), QX)
    public val updateSchedule: BusinessHttpRoute<Unit, BusinessRequests.UpdateSchedule, ScheduleRecord> =
        g("G74", GlobalBusiness::updateSchedule, "/schedules/update", BusinessScope.ScheduleRecord,
        errors = arrayOf(SCHEDULE_NOT_FOUND, INVALID_SCHEDULE, INVALID_ENVIRONMENT_OR_DIRECTORY, UNAVAILABLE, INPUT_REJECTED, TARGET_REJECTED))
        .post(BusinessRequests.UpdateSchedule.serializer(), ScheduleRecord.serializer(), WX)

    public val turnErrors: BusinessHttpRoute<Unit, Unit, AgentTurnError> =
        g("A54", GlobalBusiness::turnErrors, "/turn/errors", PersonalTurnErrors)
        .watch(noUrl, AgentTurnError.serializer(), BusinessRecovery.FiniteStream)

    public val readCatalog: BusinessHttpRoute<Unit, CatalogReadQuery, CatalogReadResult> =
        g("G120", GlobalBusiness::readCatalog, "/session-catalog/read", PersonalCatalog, errors = arrayOf(INVALID_REQUEST))
            .post(noUrl, CatalogReadQuery.serializer(), CatalogReadResult.serializer(), QX,
                recovery = BusinessRecovery.RetrySameQuery)
    public val readTabs: BusinessHttpRoute<Unit, TabsQuery, TabsSnapshot> =
        g("G121", GlobalBusiness::readTabs, "/session-catalog/tabs", PersonalTabs, errors = arrayOf(INVALID_REQUEST))
            .post(noUrl, TabsQuery.serializer(), TabsSnapshot.serializer(), Q,
                recovery = BusinessRecovery.RetrySameQuery)
    public val listTaskSessions: BusinessHttpRoute<Unit, UnifiedTasksQuery, UnifiedTasksSnapshot> =
        g("G86", GlobalBusiness::listTaskSessions, "/session-catalog/tasks/query", PersonalCatalog,
            errors = arrayOf(INVALID_REQUEST))
        .post(UnifiedTasksQuery.serializer(), UnifiedTasksSnapshot.serializer(), QX)
    public val unifiedSessionCatalogNonce: BusinessHttpRoute<Unit, Unit, Long> =
        g("G87", GlobalBusiness::unifiedSessionCatalogNonce, "/session-catalog/changes", PersonalCatalog)
        .watch(noUrl, Long.serializer())
    // Route ID G146 reserved for W76 scoped catalog invalidations (G144=#9050, G145=#9058).
    public val sessionCatalogInvalidations: BusinessHttpRoute<Unit, Unit, CatalogInvalidation> =
        g("G146", GlobalBusiness::sessionCatalogInvalidations, "/session-catalog/invalidations", PersonalCatalog)
        .watch(noUrl, CatalogInvalidation.serializer())

    public val listSubagents: BusinessHttpRoute<BusinessParameters.Agent, SubagentsQuery, SubagentsSnapshot> =
        g("G106", GlobalBusiness::listSubagents, "/session-catalog/agents/{agentId}/subagents", Subagents,
            errors = arrayOf(AGENT_NOT_FOUND, INVALID_REQUEST))
        .post(agentUrl, SubagentsQuery.serializer(), SubagentsSnapshot.serializer(), QX)

    public val validateEnvironmentDirectory: BusinessHttpRoute<BusinessParameters.Environment, DirectoryQuery, DirectoryValidationResult> =
        g("G08", GlobalBusiness::validateEnvironmentDirectory, "/environments/{environmentId}/files/validate", Environment)
        .post(environmentUrl, DirectoryQuery.serializer(), DirectoryValidationResult.serializer(), QD)
    public val listEnvironmentEntries: BusinessHttpRoute<BusinessParameters.Environment, EnvironmentEntriesQuery, EnvironmentEntriesResult> =
        g("G107", GlobalBusiness::listEnvironmentEntries, "/environments/{environmentId}/files/list", Environment,
            errors = arrayOf(INVALID_ENVIRONMENT_OR_DIRECTORY))
        .post(environmentUrl, EnvironmentEntriesQuery.serializer(), EnvironmentEntriesResult.serializer(), QD)
    public val openEnvironmentFileLocally: BusinessHttpRoute<BusinessParameters.Environment, EnvironmentFileQuery, EnvironmentFileOpenLocalResult> =
        g("G109", GlobalBusiness::openEnvironmentFileLocally, "/environments/{environmentId}/files/open-local", Environment,
            errors = arrayOf(INVALID_ENVIRONMENT_OR_DIRECTORY))
        .post(environmentUrl, EnvironmentFileQuery.serializer(), EnvironmentFileOpenLocalResult.serializer(), W)

    // --- Environment Shell Catalog ---
    public val listEnvironmentShells: BusinessHttpRoute<Unit, ListEnvironmentShellsRequest, EnvironmentShellCatalog> =
        g("G110", GlobalBusiness::listEnvironmentShells, "/environments/shells/list", Environment,
            errors = arrayOf(INVALID_ENVIRONMENT_OR_DIRECTORY, INPUT_REJECTED, TARGET_REJECTED))
        .post(
            noUrl,
            ListEnvironmentShellsRequest.serializer(),
            EnvironmentShellCatalog.serializer(),
            Q,
            recovery = BusinessRecovery.RetrySameQuery,
        )
    public val upsertEnvironmentShell: BusinessHttpRoute<Unit, UpsertEnvironmentShellWireRequest, EnvironmentShellCatalog> =
        g("G111", GlobalBusiness::upsertEnvironmentShell, "/environments/shells", Environment,
            errors = arrayOf(INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY, SHELL_NOT_REGISTERED, UNAVAILABLE, INPUT_REJECTED, TARGET_REJECTED))
        .post(UpsertEnvironmentShellWireRequest.serializer(), EnvironmentShellCatalog.serializer(), WX)
    public val deleteEnvironmentShell: BusinessHttpRoute<Unit, DeleteEnvironmentShellWireRequest, EnvironmentShellCatalog> =
        g("G112", GlobalBusiness::deleteEnvironmentShell, "/environments/shells/delete", Environment,
            errors = arrayOf(INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY, SHELL_NOT_REGISTERED, INPUT_REJECTED, TARGET_REJECTED))
        .post(DeleteEnvironmentShellWireRequest.serializer(), EnvironmentShellCatalog.serializer(), W)
    public val refreshEnvironmentShells: BusinessHttpRoute<Unit, RefreshEnvironmentShellsRequest, EnvironmentShellCatalog> =
        g("G114", GlobalBusiness::refreshEnvironmentShells, "/environments/shells/refresh", Environment,
            errors = arrayOf(INVALID_ENVIRONMENT_OR_DIRECTORY, UNAVAILABLE, INPUT_REJECTED, TARGET_REJECTED))
        .post(RefreshEnvironmentShellsRequest.serializer(), EnvironmentShellCatalog.serializer(), W)

    public val observeOAuthAttempt: BusinessHttpRoute<BusinessParameters.Attempt, Unit, OAuthAttemptState> =
        g("OA-SSE", GlobalBusiness::observeOAuthAttempt, "/oauth/attempts/{ref}/changes", OAuthAttempt,
        errors = arrayOf(OAUTH_RESULT_UNAVAILABLE))
        .watch(attemptUrl, OAuthAttemptState.serializer())
    public val releasePendingOAuthAttempt: BusinessHttpRoute<BusinessParameters.Attempt, Unit, Unit> =
        g("OA-REL", GlobalBusiness::releasePendingOAuthAttempt,
        "/oauth/attempts/{ref}/release-pending", OAuthAttempt).command(attemptUrl, W)

    public val getAcpClientAccountUsage: BusinessHttpRoute<BusinessParameters.AcpClient, Unit, AcpAccountUsageState> =
        g("G116", GlobalBusiness::getAcpClientAccountUsage, "/acp/clients/{clientId}/usage", AcpConfig,
        errors = arrayOf(ACP_CLIENT_NOT_FOUND))
        .get(acpClientUrl, AcpAccountUsageState.serializer(), QX)
    public val refreshAcpClientAccountUsage: BusinessHttpRoute<BusinessParameters.AcpClient, BusinessRequests.RefreshAcpClientUsage, AcpAccountUsageState> =
        g("G117", GlobalBusiness::refreshAcpClientAccountUsage, "/acp/clients/{clientId}/usage/refresh", AcpConfig,
        errors = arrayOf(INVALID_REQUEST, ACP_CLIENT_NOT_FOUND))
        .post(acpClientUrl, BusinessRequests.RefreshAcpClientUsage.serializer(), AcpAccountUsageState.serializer(), W)

    // --- CLI R5 Shared Business Routes (G150–G167) ---
    public val currentSubject: BusinessHttpRoute<Unit, Unit, CurrentSubjectReceipt> =
        g("G150", GlobalBusiness::currentSubject, "/access/current-subject", Global)
            .get(CurrentSubjectReceipt.serializer(), Q)
    public val orchestratedSpawn: BusinessHttpRoute<Unit, OrchestratedSpawnRequest, OrchestratedSpawnResult> =
        g("G151", GlobalBusiness::orchestratedSpawn, "/sessions/orchestrated-spawn", SpawnSource,
            INVALID_REQUEST, FORBIDDEN, INVALID_ENVIRONMENT_OR_DIRECTORY, UNAVAILABLE, INPUT_REJECTED, TARGET_REJECTED)
            .post(OrchestratedSpawnRequest.serializer(), OrchestratedSpawnResult.serializer(), WX)
    public val listSessionSummaries: BusinessHttpRoute<Unit, SessionSummaryListQuery, List<SessionSummaryItem>> =
        g("G152", GlobalBusiness::listSessionSummaries, "/sessions/summaries", PersonalCatalog, INVALID_REQUEST)
            .post(SessionSummaryListQuery.serializer(), ListSerializer(SessionSummaryItem.serializer()), QX)
    public val listAgents: BusinessHttpRoute<Unit, AgentListQuery, AgentListPage> =
        g("G153", GlobalBusiness::listAgents, "/agents/list", Subagents, INVALID_REQUEST, INPUT_REJECTED)
            .post(AgentListQuery.serializer(), AgentListPage.serializer(), QX)
    public val listEnvironmentsLive: BusinessHttpRoute<Unit, Unit, List<EnvironmentDescriptor>> =
        g("G154", GlobalBusiness::listEnvironmentsLive, "/environments", Environment)
            .get(ListSerializer(EnvironmentDescriptor.serializer()), QX)
    public val listAgentSchedules: BusinessHttpRoute<Unit, AgentScheduleListQuery, List<ScheduleRecord>> =
        g("G155", GlobalBusiness::listAgentSchedules, "/schedules/agent/list", BusinessScope.ScheduleRecord,
            AGENT_NOT_FOUND, SESSION_NOT_FOUND, INVALID_REQUEST, TARGET_REJECTED)
            .post(AgentScheduleListQuery.serializer(), ListSerializer(ScheduleRecord.serializer()), QX)
    public val createSchedule: BusinessHttpRoute<Unit, CreateScheduleRequest, ScheduleRecord> =
        g("G156", GlobalBusiness::createSchedule, "/schedules/create", BusinessScope.ScheduleRecord,
            AGENT_NOT_FOUND, SESSION_NOT_FOUND, INVALID_SCHEDULE, INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY, UNAVAILABLE,
            INPUT_REJECTED, TARGET_REJECTED)
            .post(CreateScheduleRequest.serializer(), ScheduleRecord.serializer(), WX)
    public val spawnEnvironmentTerminal: BusinessHttpRoute<Unit, SpawnScriptRunRequest, EnvironmentTerminalOutputResult> =
        g("G157", GlobalBusiness::spawnEnvironmentTerminal, "/environments/terminals/spawn", EnvironmentTerminal,
            INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY, SHELL_NOT_REGISTERED, BUSY, UNAVAILABLE,
            INPUT_REJECTED, TARGET_REJECTED)
            .writeWait(SpawnScriptRunRequest.serializer(), EnvironmentTerminalOutputResult.serializer(), SX)
    public val getEnvironmentTerminalDetails: BusinessHttpRoute<BusinessParameters.Terminal, Unit, EnvironmentTerminalDetails> =
        g("G158", GlobalBusiness::getEnvironmentTerminalDetails, "/environments/terminals/{ref}/details", EnvironmentTerminal,
            INVALID_REQUEST, SHELL_NOT_REGISTERED, UNAVAILABLE, TARGET_REJECTED)
            .get(terminalUrl, EnvironmentTerminalDetails.serializer(), QD)
    public val readEnvironmentTerminalOutput: BusinessHttpRoute<BusinessParameters.Terminal, ScriptRunReadQuery, StdoutSlice> =
        g("G159", GlobalBusiness::readEnvironmentTerminalOutput, "/environments/terminals/{ref}/output/read", EnvironmentTerminal,
            INVALID_REQUEST, SHELL_NOT_REGISTERED, OUTPUT_NOT_RETAINED, OFFSET_OUT_OF_RANGE, OFFSET_NOT_UTF8_BOUNDARY, BUSY, UNAVAILABLE,
            INPUT_REJECTED, TARGET_REJECTED)
            .post(terminalUrl, ScriptRunReadQuery.serializer(), StdoutSlice.serializer(), QD)
    public val writeEnvironmentTerminal: BusinessHttpRoute<BusinessParameters.Terminal, WriteScriptRunRequest, EnvironmentTerminalOutputResult> =
        g("G160", GlobalBusiness::writeEnvironmentTerminal, "/environments/terminals/{ref}/write", EnvironmentTerminal,
            INVALID_REQUEST, SHELL_NOT_REGISTERED, SHELL_STDIN_CLOSED, INVALID_ENVIRONMENT_OR_DIRECTORY, BUSY, UNAVAILABLE,
            INPUT_REJECTED, TARGET_REJECTED)
            .post(terminalUrl, WriteScriptRunRequest.serializer(), EnvironmentTerminalOutputResult.serializer(), WX)
    public val listMcpTools: BusinessHttpRoute<Unit, ListMcpToolsRequest, List<McpCatalogTool>> =
        g("G161", GlobalBusiness::listMcpTools, "/mcp/servers/tools", McpServer,
            INVALID_REQUEST, MCP_SERVER_NOT_FOUND, MCP_SERVER_DISABLED, UNAVAILABLE, INPUT_REJECTED, TARGET_REJECTED)
            .post(ListMcpToolsRequest.serializer(), ListSerializer(McpCatalogTool.serializer()), QX)
    public val callMcpTool: BusinessHttpRoute<Unit, CallMcpToolRequest, CallToolResult> =
        g("G162", GlobalBusiness::callMcpTool, "/mcp/servers/call-tool", McpServer,
            INVALID_REQUEST, MCP_SERVER_NOT_FOUND, MCP_SERVER_DISABLED, MCP_TOOL_NOT_FOUND,
            INVALID_ENVIRONMENT_OR_DIRECTORY, PROVIDER_FAILED, UNAVAILABLE, INPUT_REJECTED, TARGET_REJECTED)
            .writeWait(CallMcpToolRequest.serializer(), CallToolResult.serializer(), SX)
    public val runWebSearch: BusinessHttpRoute<Unit, RunWebSearchRequest, SearchResponse> =
        g("G163", GlobalBusiness::runWebSearch, "/tools/web-search", HistoryWindow,
            AGENT_NOT_FOUND, INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY, PROVIDER_FAILED, PROVIDER_UNAVAILABLE, UNAVAILABLE,
            INPUT_REJECTED, TARGET_REJECTED)
            .writeWait(RunWebSearchRequest.serializer(), SearchResponse.serializer(), SX)
    public val readAgentSqlSchema: BusinessHttpRoute<Unit, Unit, AgentSqlSchemaWireOutcome> =
        g("G164", GlobalBusiness::readAgentSqlSchema, "/agents/sql/schema", AgentSql, UNAVAILABLE)
            .get(AgentSqlSchemaWireOutcome.serializer(), QX)
    public val queryAgentSql: BusinessHttpRoute<Unit, AgentSqlQueryRequest, AgentSqlQueryResult> =
        g("G165", GlobalBusiness::queryAgentSql, "/agents/sql/query", AgentSql,
            INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY, UNAVAILABLE, INPUT_REJECTED, TARGET_REJECTED)
            .post(AgentSqlQueryRequest.serializer(), AgentSqlQueryResult.serializer(), QI)
    public val awaitEvents: BusinessHttpRoute<Unit, AwaitEventsRequest, AwaitEventWaitResult> =
        g("G166", GlobalBusiness::awaitEvents, "/events/await", EventObserve,
            AGENT_NOT_FOUND, INVALID_EVENT_ID, EVENT_EXPIRED, INVALID_REQUEST, INPUT_REJECTED, TARGET_REJECTED)
            .post(
                noUrl,
                AwaitEventsRequest.serializer(),
                AwaitEventWaitResult.serializer(),
                S,
                recovery = BusinessRecovery.FiniteStream,
                response = BusinessHttpResponse.Snapshot,
            )
    public val generateImage: BusinessHttpRoute<Unit, GenerateImageRequest, GenerateImageResult> =
        g("G167", GlobalBusiness::generateImage, "/tools/image/generate", AgentMedia,
            AGENT_NOT_FOUND, INVALID_REQUEST, INVALID_ENVIRONMENT_OR_DIRECTORY, UNSUPPORTED_IMAGE_INPUT,
            PROVIDER_FAILED, PROVIDER_UNAVAILABLE, UNAVAILABLE, INPUT_REJECTED, TARGET_REJECTED)
            .writeWait(GenerateImageRequest.serializer(), GenerateImageResult.serializer(), S)

    public val all: List<BusinessHttpRoute<*, *, *>> = listOf(
        listDeviceTokens, createDeviceToken, revokeDeviceToken, listPasskeys, deletePasskey, changeAccessPassword,
        accountEmail, sendAccountEmailCode, confirmAccountEmail,
        logoutAllBrowserSessions, validateEnvironmentDirectory,
        updateProfile, getTenant, updateTenantName, listTenantMembers, updateMemberRole, transferTenantOwnership,
        transferResourceScope, removeMember,
        listTenantInvitations, createTenantInvitation, revokeTenantInvitation,
        getSharedSettings, getSharedSettingsFlow, compareAndSetUserSettings, compareAndSetTenantSettings,
        listUserNotificationHooks, saveUserNotificationHook, deleteUserNotificationHook,
        getProvidersFlow, upsertApiKeyProvider, updateProvider, deleteProvider, testProviderConnection,
        getProviderCatalogsFlow, refreshProviderModelCatalog,
        getProviderAccountUsage, refreshProviderAccountUsage, consumeProviderUsageReset,
        listAcpClientConfigs, upsertAcpClientConfig, deleteAcpClientConfig, probeAcpClientConfigOptions,
        getAcpClientAccountUsage, refreshAcpClientAccountUsage,
        getMcpOAuthRedirectUri, startOAuthAttempt, reportFrontendError, cancelOAuthAttempt,
        getMcpServersFlow, listMcpServers, saveMcpServer, deleteMcpServer, setMcpServerEnabled,
        loginMcpServer, reconnectMcpServer, logoutMcpServer,
        getEnvironmentsFlow, revokeEnvironment, renameEnvironment, createEnvironmentConnectCommand,
        spawnSession, deleteSchedule,
        forkAgentHistory, deleteSession, archiveSession, unarchiveSession,
        followEnvironmentTerminalOutput, killEnvironmentTerminal, listEnvironmentTerminalsFlow,
        listAllSchedules, updateSchedule,
        turnErrors,
        readCatalog, readTabs, listTaskSessions, unifiedSessionCatalogNonce, sessionCatalogInvalidations, listSubagents,
        listEnvironmentEntries, openEnvironmentFileLocally,
        listEnvironmentShells, upsertEnvironmentShell, deleteEnvironmentShell,
        refreshEnvironmentShells,
        observeOAuthAttempt, releasePendingOAuthAttempt,
        currentSubject, orchestratedSpawn, listSessionSummaries, listAgents, listEnvironmentsLive,
        listAgentSchedules, createSchedule, spawnEnvironmentTerminal, getEnvironmentTerminalDetails,
        readEnvironmentTerminalOutput, writeEnvironmentTerminal, listMcpTools, callMcpTool, runWebSearch,
        readAgentSqlSchema, queryAgentSql, awaitEvents, generateImage,
    )
}

private fun g(
    id: String,
    function: KFunction<*>,
    path: String,
    scope: BusinessScope,
    vararg errors: BusinessErrorCode,
): BusinessOperation = BusinessOperation(BusinessFamily.Global, id, function.name, path, scope, errors.toSet())
