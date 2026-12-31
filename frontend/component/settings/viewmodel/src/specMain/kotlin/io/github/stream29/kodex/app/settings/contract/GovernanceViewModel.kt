package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

public interface GovernanceDataSource {
    public suspend fun updateProfile(request: UpdateProfileRequest)
    public suspend fun getTenant(): TenantInfo
    public suspend fun updateTenantName(request: UpdateTenantNameRequest)
    public suspend fun listTenantMembers(): List<TenantMemberInfo>
    public suspend fun updateMemberRole(request: UpdateMemberRoleRequest)
    public suspend fun transferTenantOwnership(request: TransferTenantOwnershipRequest)
    public suspend fun removeMember(request: RemoveMemberRequest): MemberRemovalResult
    /** Reads one page. Only an empty response marks the end of the requested range. */
    public suspend fun listTenantInvitations(query: TenantInvitationQuery): List<TenantInvitationInfo>
    public suspend fun createTenantInvitation(request: CreateTenantInvitationRequest): IssuedTenantInvitation
    public suspend fun revokeTenantInvitation(inviteId: String): Boolean
    public suspend fun listHooks(kind: UserNotificationHookKind): List<UserNotificationHook>
    public suspend fun saveHook(draft: HookDraft): UserNotificationHook
    public suspend fun deleteHook(hookId: String): Boolean
}

/** Partition of tenant invitation state within a [TenantRoster] snapshot. */
public sealed interface TenantInvitations {
    /** Hidden when the caller cannot manage invitations. */
    public data object Hidden : TenantInvitations

    /** An invitation list read is currently in flight for this mount. */
    public data object Loading : TenantInvitations

    /**
     * A settled invitation page for this mount.
     *
     * @property query Request that produced this page or failed and can be retried.
     * @property next Last received key, independent of local creates and revocations.
     * @property items Loaded and newly created invitations. Starts empty when [error] is non-null.
     * @property error Read failure message; `null` means the invitation read succeeded.
     * @property unconfirmedIssue Most recent unconfirmed invitation-creation notice to verify on this mount;
     *   `null` means no such notice is recorded and does not prove the previous request was not created.
     */
    public data class Settled(
        public val query: TenantInvitationQuery,
        public val next: TenantInvitationCursor?,
        public val items: List<TenantInvitationInfo>,
        public val error: String? = null,
        public val unconfirmedIssue: String? = null,
    ) : TenantInvitations
}

/**
 * Member and invitation snapshot for the tenant members settings page.
 *
 * @property memberRefreshError Core roster refresh failure while retaining the previous roster; `null` means no such
 *   failure occurred and does not guarantee the displayed roles match live server state.
 */
public data class TenantRoster(
    public val members: List<TenantMemberInfo>,
    public val invitations: TenantInvitations,
    /** Unconfirmed removal targets and their safe messages for this roster snapshot only. */
    public val unconfirmedRemovals: Map<UserId, String> = emptyMap(),
    /** Notice for the most recent removal receipt in this roster snapshot, or `null` if none. */
    public val lastRemovalNotice: String? = null,
    /** Unconfirmed ordinary role-change targets and their safe messages for this roster snapshot only. */
    public val unconfirmedRoleChanges: Map<UserId, String> = emptyMap(),
    public val memberRefreshError: String? = null,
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

/** Local check state for the latest unconfirmed hook save in this editor dialog; never sent to the server. */
public data class HookCheck(
    public val submittedName: String,
    public val refreshed: Boolean = false,
)

public data class HookDraft(
    public val kind: UserNotificationHookKind,
    public val original: UserNotificationHook? = null,
    public val name: String = original?.name.orEmpty(),
    public val environmentId: String = original?.environmentId.orEmpty(),
    public val command: String = original?.command.orEmpty(),
    public val enabled: Boolean = original?.enabled ?: true,
    public val check: HookCheck? = null,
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

public enum class InvitationNavigation { Filter, First, Retry, More }

public interface TenantMembersPage : GovernancePage<TenantRoster, MemberEdit> {
    /** Resolve the requested navigation against the displayed page, never a caller-supplied cursor. */
    public fun navigateInvitations(token: Any, action: InvitationNavigation)
}

public interface HookPage : GovernancePage<List<UserNotificationHook>, HookEdit> {
    public fun refreshDraft(token: Any)
}

public interface GovernanceViewModel : AutoCloseable {
    public val profile: GovernancePage<Unit, String>
    public val members: TenantMembersPage
    public val environments: StateFlow<List<EnvironmentDescriptor>>
    public fun hooks(kind: UserNotificationHookKind): HookPage
    override fun close()
}

public expect fun createGovernanceViewModel(
    scope: CoroutineScope,
    source: GovernanceDataSource,
    environments: StateFlow<List<EnvironmentDescriptor>>,
    identity: MutableStateFlow<SettingsIdentity>,
    isStopped: () -> Boolean = { false },
    awaitStop: suspend () -> Unit = { awaitCancellation() },
    isRetryableRead: (Throwable) -> Boolean = { false },
): () -> GovernanceViewModel
