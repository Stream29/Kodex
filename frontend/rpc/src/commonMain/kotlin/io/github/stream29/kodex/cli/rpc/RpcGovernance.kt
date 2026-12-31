package io.github.stream29.kodex.cli.rpc

import io.github.stream29.kodex.app.settings.contract.GovernanceDataSource
import io.github.stream29.kodex.app.settings.contract.GovernanceViewModel
import io.github.stream29.kodex.app.settings.contract.HookDraft
import io.github.stream29.kodex.app.settings.contract.SettingsIdentity
import io.github.stream29.kodex.app.settings.contract.createGovernanceViewModel
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow

internal fun createGovernance(
    scope: CoroutineScope,
    rpc: GlobalBusiness,
    settings: RpcGlobalSettings,
    identity: MutableStateFlow<SettingsIdentity>,
    reconnectNotifications: RpcReconnectNotifications,
): () -> GovernanceViewModel = createGovernanceViewModel(
    scope = scope,
    source = RpcGovernance(rpc),
    environments = settings.environments,
    identity = identity,
    isStopped = { reconnectNotifications.isStopped },
    awaitStop = reconnectNotifications::awaitStop,
    isRetryableRead = { it.isRetryableRpcRead() },
)

private class RpcGovernance(private val rpc: GlobalBusiness) : GovernanceDataSource {
    override suspend fun updateProfile(request: UpdateProfileRequest) = rpc.updateProfile(request)
    override suspend fun getTenant() = rpc.getTenant()
    override suspend fun updateTenantName(request: UpdateTenantNameRequest) = rpc.updateTenantName(request)
    override suspend fun listTenantMembers() = rpc.listTenantMembers()
    override suspend fun updateMemberRole(request: UpdateMemberRoleRequest) = rpc.updateMemberRole(request)
    override suspend fun transferTenantOwnership(request: TransferTenantOwnershipRequest) = rpc.transferTenantOwnership(request)
    override suspend fun removeMember(request: RemoveMemberRequest) = rpc.removeMember(request)
    override suspend fun listTenantInvitations(query: TenantInvitationQuery) = rpc.listTenantInvitations(query)
    override suspend fun createTenantInvitation(request: CreateTenantInvitationRequest) = rpc.createTenantInvitation(request)
    override suspend fun revokeTenantInvitation(inviteId: String) =
        rpc.revokeTenantInvitation(RevokeTenantInvitationRequest(inviteId))

    override suspend fun listHooks(kind: UserNotificationHookKind) = rpc.listUserNotificationHooks(kind)
    override suspend fun saveHook(draft: HookDraft): UserNotificationHook {
        val original = draft.original
        return rpc.saveUserNotificationHook(
            SaveUserNotificationHookRequest(
                kind = draft.kind,
                name = draft.name,
                environmentId = draft.environmentId,
                command = draft.command,
                enabled = draft.enabled,
                hookId = original?.hookId,
                expectedSha256 = original?.contentSha256(),
            ),
        )
    }
    override suspend fun deleteHook(hookId: String) = rpc.deleteUserNotificationHook(hookId)
}
