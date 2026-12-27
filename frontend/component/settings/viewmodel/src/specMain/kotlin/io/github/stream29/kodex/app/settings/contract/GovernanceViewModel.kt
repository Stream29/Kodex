package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

public interface GovernanceDataSource {
    public suspend fun updateProfile(request: UpdateProfileRequest)
    public suspend fun getTenant(): TenantInfo
    public suspend fun updateTenantName(request: UpdateTenantNameRequest)
    public suspend fun listTenantMembers(): List<TenantMemberInfo>
    public suspend fun updateMemberRole(request: UpdateMemberRoleRequest)
    public suspend fun transferTenantOwnership(request: TransferTenantOwnershipRequest)
    public suspend fun removeMember(request: RemoveMemberRequest)
    public suspend fun listTenantInvitations(): List<TenantInvitationInfo>
    public suspend fun createTenantInvitation(request: CreateTenantInvitationRequest): IssuedTenantInvitation
    public suspend fun revokeTenantInvitation(inviteId: String): Boolean
    public suspend fun listHooks(kind: UserNotificationHookKind): List<UserNotificationHook>
    public suspend fun saveHook(draft: HookDraft): UserNotificationHook
    public suspend fun deleteHook(hookId: String): Boolean
}

public data class TenantRoster(
    public val members: List<TenantMemberInfo>,
    public val invitations: List<TenantInvitationInfo>,
    public val invitationError: String? = null,
)

public sealed interface MemberEdit {
    public data class Rename(public val name: String) : MemberEdit
    public data class Invite(public val role: TenantRole = TenantRole.Member, public val hours: String = "24") : MemberEdit
    public data class Revoke(public val invitation: TenantInvitationInfo) : MemberEdit
    /** A null role removes the member. */
    public data class Change(public val member: TenantMemberInfo, public val role: TenantRole?) : MemberEdit
    public data class TransferOwnership(public val member: TenantMemberInfo) : MemberEdit
    /** Ephemeral result, cleared on dismissal or unmount. Never publish in the roster. */
    public class Link(public val issued: IssuedTenantInvitation) : MemberEdit
}

public sealed interface HookEdit {
    public data class Toggle(public val hook: UserNotificationHook, public val enabled: Boolean) : HookEdit
    public data class Delete(public val hook: UserNotificationHook) : HookEdit
}

public expect fun EnvironmentDescriptor.isHookTarget(caller: UserContext): Boolean

public data class HookDraft(
    public val kind: UserNotificationHookKind,
    public val original: UserNotificationHook? = null,
    public val name: String = original?.name.orEmpty(),
    public val environmentId: String = original?.environmentId.orEmpty(),
    public val command: String = original?.command.orEmpty(),
    public val enabled: Boolean = original?.enabled ?: true,
) : HookEdit

public data class GovernanceState<T, D>(
    public val data: T? = null,
    public val draft: D? = null,
    public val token: Any = Any(),
    public val busy: Boolean = false,
    public val error: String? = null,
)

/** Interaction-dispatcher commands. A token identifies one displayed list or editor, not an entity ID. */
public interface GovernancePage<T, D> {
    public val state: StateFlow<GovernanceState<T, D>>
    public fun show(identity: SettingsIdentity)
    public fun hide()
    public fun refresh()
    public fun begin(token: Any, draft: D, submitImmediately: Boolean = false)
    public fun edit(token: Any, transform: (D) -> D)
    public fun dismiss(token: Any)
    public fun submit(token: Any)
}

public interface GovernanceViewModel : AutoCloseable {
    public val profile: GovernancePage<Unit, String>
    public val members: GovernancePage<TenantRoster, MemberEdit>
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    public fun hooks(kind: UserNotificationHookKind): GovernancePage<List<UserNotificationHook>, HookEdit>
    override fun close()
}

public expect fun createGovernanceViewModel(
    scope: CoroutineScope,
    source: GovernanceDataSource,
    environments: StateFlow<List<EnvironmentDescriptor>>,
    identity: MutableStateFlow<SettingsIdentity>,
): GovernanceViewModel
