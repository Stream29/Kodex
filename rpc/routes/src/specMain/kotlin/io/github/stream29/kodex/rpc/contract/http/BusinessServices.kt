package io.github.stream29.kodex.rpc.contract.http

import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef

import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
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
import io.github.stream29.kodex.app.settings.contract.UpdateProviderRequest
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.mcp.contract.McpManagedServerState
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.accountusage.CodexRateLimitResetOutcome
import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.flow.Flow

/** Service ports borrow backend capabilities. There is no shared connection or generic invocation in this API. */
public interface FrontendBusiness {
    public val global: GlobalBusiness
    public val agent: AgentBusiness
}

/**
 * Application-wide business capabilities. A Flow initially gives the current value, then source
 * updates, not a replayable log. Collection owns only its subscription. A null CAS result means
 * a revision mismatch, never acknowledgement loss. Omitted write scopes select User.
 */
public interface GlobalBusiness {
    public suspend fun listDeviceTokens(): List<AccessDeviceToken>
    public suspend fun createDeviceToken(request: CreateAccessDeviceToken): IssuedAccessDeviceToken
    public suspend fun revokeDeviceToken(id: String): Boolean
    public suspend fun listPasskeys(): List<AccessPasskey>
    public suspend fun deletePasskey(id: String): Boolean
    public suspend fun changeAccessPassword(request: ChangeAccessPassword): AccessPasswordChangeResult
    public suspend fun accountEmail(): AccountEmailStatus
    public suspend fun sendAccountEmailCode(request: AccountEmailCodeRequest): EmailCodeResult
    public suspend fun confirmAccountEmail(request: ConfirmEmailRequest): EmailConfirmation
    public suspend fun logoutAllBrowserSessions()
    public suspend fun updateProfile(request: UpdateProfileRequest)
    public suspend fun getTenant(): TenantInfo
    public suspend fun updateTenantName(request: UpdateTenantNameRequest)
    public suspend fun listTenantMembers(): List<TenantMemberInfo>
    public suspend fun updateMemberRole(request: UpdateMemberRoleRequest)
    public suspend fun transferTenantOwnership(request: TransferTenantOwnershipRequest)
    public suspend fun transferResourceScope(resource: ResourceRef, targetScope: ResourceScope): ResourceOwner
    public suspend fun removeMember(request: RemoveMemberRequest): MemberRemovalResult

    /**
     * Reads one independent page of at most [TenantInvitationPageSize] rows, newest first,
     * breaking ties by ascending ID. Continue from the last received row even on a short page:
     * the byte limit may shorten a page, and only an empty result signals the end.
     */
    public suspend fun listTenantInvitations(query: TenantInvitationQuery): List<TenantInvitationInfo>

    public suspend fun createTenantInvitation(request: CreateTenantInvitationRequest): IssuedTenantInvitation
    public suspend fun revokeTenantInvitation(request: RevokeTenantInvitationRequest): Boolean
    /**
     * Validates the directory independently of listing. For a missing path or an unreadable
     * directory, the device may suggest a directory to try without guaranteeing access.
     */
    public suspend fun validateEnvironmentDirectory(environmentId: String, query: DirectoryQuery): DirectoryValidationResult
    /**
     * Lists directory metadata. Only directory-only queries run the preliminary check used by
     * [validateEnvironmentDirectory] and forward its failure with any navigation hint.
     * @throws BusinessCallException if the target rejects the read or cannot be reached (UNAVAILABLE).
     */
    public suspend fun listEnvironmentEntries(environmentId: String, query: EnvironmentEntriesQuery): EnvironmentEntriesResult
    /**
     * Opens the original file at the same environment path as a preview. A lost reply must not trigger replay.
     * @throws BusinessCallException if the target rejects the request or cannot be reached (UNAVAILABLE).
     */
    public suspend fun openEnvironmentFileLocally(environmentId: String, query: EnvironmentFileQuery): EnvironmentFileOpenLocalResult
    public suspend fun getSharedSettings(): SharedSettingsSnapshot
    public fun getSharedSettingsFlow(): Flow<SharedSettingsSnapshot>
    public suspend fun compareAndSetUserSettings(request: CompareAndSetUserSettingsRequest): SharedSettingsSnapshot?
    public suspend fun compareAndSetTenantSettings(request: CompareAndSetTenantSettingsRequest): SharedSettingsSnapshot?
    public suspend fun listUserNotificationHooks(kind: UserNotificationHookKind): List<UserNotificationHook>
    public suspend fun saveUserNotificationHook(request: SaveUserNotificationHookRequest): UserNotificationHook
    public suspend fun deleteUserNotificationHook(hookId: String): Boolean

    // --- Providers Registry, Per-Provider Catalog & Per-Provider Account Usage ---
    public fun getProvidersFlow(): Flow<List<ProviderSummary>>
    public suspend fun upsertApiKeyProvider(request: UpsertApiKeyProviderRequest): ProviderSummary
    public suspend fun updateProvider(request: UpdateProviderRequest): ProviderSummary
    public suspend fun deleteProvider(providerId: String, scope: ResourceScope? = null): Boolean
    public suspend fun testProviderConnection(providerId: String, scope: ResourceScope? = null): TestProviderConnectionResult
    public fun getProviderCatalogsFlow(): Flow<List<ProviderCatalogEntry>>
    public suspend fun refreshProviderModelCatalog(providerId: String, scope: ResourceScope? = null): ModelCatalogRefreshResult
    public suspend fun getProviderAccountUsage(providerId: String): SettingsAccountUsageState
    public suspend fun refreshProviderAccountUsage(providerId: String, scope: ResourceScope? = null): SettingsAccountUsageState
    public suspend fun getAcpClientAccountUsage(clientId: String): AcpAccountUsageState
    public suspend fun refreshAcpClientAccountUsage(clientId: String, maxAgeSeconds: Long?, scope: ResourceScope? = null): AcpAccountUsageState
    public suspend fun consumeProviderUsageReset(providerId: String, creditId: String, scope: ResourceScope? = null): CodexRateLimitResetOutcome

    // --- ACP Client Profiles ---
    public suspend fun listAcpClientConfigs(): List<AcpClientConfig>
    public suspend fun upsertAcpClientConfig(
        id: String? = null,
        name: String,
        environmentId: String,
        command: String,
        args: List<String> = emptyList(),
        defaults: Map<String, String> = emptyMap(),
        scope: ResourceScope? = null,
    ): AcpClientConfig
    public suspend fun deleteAcpClientConfig(id: String, scope: ResourceScope? = null): Boolean
    public suspend fun probeAcpClientConfigOptions(id: String, cwd: String? = null, scope: ResourceScope? = null): AcpClientConfig

    /** Returns the backend's current authoritative MCP OAuth callback URI for draft defaults. */
    public suspend fun getMcpOAuthRedirectUri(): McpOAuthRedirectUri
    /** One start; a lost reply cannot be recovered by retrying start or looking up the target. */
    public suspend fun startOAuthAttempt(target: OAuthTarget, scope: ResourceScope? = null): OAuthAttemptStarted
    /** Each subscription starts with the current state of [ref] and ends after a terminal value. */
    public fun observeOAuthAttempt(ref: AttemptRef): Flow<OAuthAttemptState>
    /** Releases only preparation/pending callback; not accepted exchange or persistence. */
    public suspend fun releasePendingOAuthAttempt(ref: AttemptRef)
    /** Requests cancellation even after callback acceptance; never rolls back proven commits. */
    public suspend fun cancelOAuthAttempt(ref: AttemptRef)
    public suspend fun reportFrontendError(message: String?)
    public fun getMcpServersFlow(): Flow<List<McpManagedServerState>>
    public suspend fun listMcpServers(): List<McpManagedServerState>
    public suspend fun saveMcpServer(request: SaveMcpServerRequest)
    public suspend fun deleteMcpServer(target: McpServerTarget, scope: ResourceScope? = null)
    public suspend fun setMcpServerEnabled(target: McpServerTarget, enabled: Boolean, scope: ResourceScope? = null)
    public suspend fun loginMcpServer(serverName: String, scope: ResourceScope? = null): OAuthAttemptStarted
    public suspend fun reconnectMcpServer(target: McpServerTarget, scope: ResourceScope? = null)
    public suspend fun logoutMcpServer(serverName: String, scope: ResourceScope? = null)
    public fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>>
    public suspend fun revokeEnvironment(environmentId: EnvironmentId, scope: ResourceScope? = null): Boolean
    public suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String, scope: ResourceScope? = null): EnvironmentDescriptor
    public suspend fun createEnvironmentConnectCommand(request: EnvironmentConnectRequest): EnvironmentConnectCommand
    public suspend fun listEnvironmentShells(environmentId: EnvironmentId): EnvironmentShellCatalog
    public suspend fun upsertEnvironmentShell(request: UpsertEnvironmentShellRequest): EnvironmentShellCatalog
    public suspend fun deleteEnvironmentShell(request: DeleteEnvironmentShellRequest): EnvironmentShellCatalog
    public suspend fun refreshEnvironmentShells(environmentId: EnvironmentId, scope: ResourceScope? = null): EnvironmentShellCatalog
    /** Best-effort errors from all agents, with no initial value or replay. */
    public fun turnErrors(): Flow<AgentTurnError>
    public fun unifiedSessionCatalogNonce(): Flow<Long>

    /** Owner-filtered scoped catalog invalidations (G146). */
    public fun sessionCatalogInvalidations(): Flow<CatalogInvalidation> =
        throw UnsupportedOperationException("Scoped catalog invalidations are not available.")
    public suspend fun readCatalog(query: CatalogReadQuery): CatalogReadResult
    public suspend fun readTabs(query: TabsQuery): TabsSnapshot
    public suspend fun listTaskSessions(query: UnifiedTasksQuery = UnifiedTasksQuery()): UnifiedTasksSnapshot

    /** Reads direct children and the immediate parent without opening an Agent. Refresh on [unifiedSessionCatalogNonce]. */
    public suspend fun listSubagents(agentId: AgentId, query: SubagentsQuery = SubagentsQuery()): SubagentsSnapshot =
        throw UnsupportedOperationException("Subagent catalog is not available.")
    public suspend fun spawnSession(request: SessionSpawnRequest): SessionSpawnResult
    public suspend fun deleteSchedule(scheduleId: Long): Boolean
    /** Read the full schedule catalog on open and on [unifiedSessionCatalogNonce]. */
    public suspend fun listAllSchedules(): List<ManagedScheduleEntry>
    /** Updates the supplied fields without changing the target. */
    public suspend fun updateSchedule(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec? = null,
        description: String? = null,
        message: String? = null,
        enabled: Boolean? = null,
    ): ScheduleRecord
    public suspend fun forkAgentHistory(agentId: AgentId, untilExclusive: Long, expectedRevertClock: Long): AgentId
    public suspend fun deleteSession(rootAgentId: AgentId): Boolean
    public suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    public suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveReceipt
    public fun listEnvironmentTerminalsFlow(
        environmentName: String? = null,
        agentId: AgentId? = null,
    ): Flow<List<EnvironmentTerminalSummary>>
    /**
     * One ordered stream attempt starting at [offset]. A clean EOF completes the flow.
     * On a transient transport interruption, reopen at the last applied slice's `nextOffset`.
     */
    public fun followEnvironmentTerminalOutput(
        ref: ScriptRunRef,
        offset: ULong = 0uL,
    ): Flow<EnvironmentTerminalOutputFrame>
    public suspend fun killEnvironmentTerminal(ref: ScriptRunRef)
}
