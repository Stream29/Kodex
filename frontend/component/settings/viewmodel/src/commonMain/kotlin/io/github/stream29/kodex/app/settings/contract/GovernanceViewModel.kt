package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

public actual fun createGovernanceViewModel(
    scope: CoroutineScope,
    source: GovernanceDataSource,
    environments: StateFlow<List<EnvironmentDescriptor>>,
    identity: MutableStateFlow<SettingsIdentity>,
): GovernanceViewModel = GovernanceOwner(scope, source, environments, identity)

private val SettingsIdentity.caller get() = UserContext(userId, tenantId, role)

public actual fun EnvironmentDescriptor.isHookTarget(caller: UserContext): Boolean =
    status != EnvironmentStatus.Revoked && owner != ResourceOwner.Platform && owner?.isVisibleTo(caller) == true

private class GovernanceOwner(
    scope: CoroutineScope,
    private val source: GovernanceDataSource,
    override val environments: StateFlow<List<EnvironmentDescriptor>>,
    private val identity: MutableStateFlow<SettingsIdentity>,
) : GovernanceViewModel {
    private val owner = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    override val profile: GovernancePage<Unit, String> = object : Page<Unit, String>() {
        override suspend fun load(caller: UserContext) = Unit

        override suspend fun save(caller: UserContext, data: Unit, draft: String): GovernanceState<Unit, String> {
            val name = normalizeDisplayName(draft)
                ?: throw InvalidInput("Display name cannot be blank or contain control characters.")
            source.updateProfile(UpdateProfileRequest(name))
            publishIdentity(caller) { it.copy(displayName = name) }
            return GovernanceState(data = Unit)
        }
    }

    override val members: GovernancePage<TenantRoster, MemberEdit> = object : Page<TenantRoster, MemberEdit>() {
        override suspend fun load(caller: UserContext): TenantRoster = coroutineScope {
            val tenant = async { source.getTenant() }
            val people = source.listTenantMembers()
            val self = people.single { it.userId == caller.userId }
            val info = tenant.await()
            check(info.tenantId == caller.tenantId)
            publishIdentity(caller) {
                it.copy(tenantName = info.name, username = self.username, displayName = self.displayName, role = self.role)
            }
            if (!caller.role.canManageTenant || !self.role.canManageTenant) {
                return@coroutineScope TenantRoster(people, emptyList())
            }
            try {
                TenantRoster(people, source.listTenantInvitations())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                TenantRoster(people, emptyList(), failure.governanceError(write = false))
            }
        }

        override suspend fun save(
            caller: UserContext, data: TenantRoster, draft: MemberEdit,
        ): GovernanceState<TenantRoster, MemberEdit> {
            check(caller.role.canManageTenant)
            val updated = when (draft) {
                is MemberEdit.Rename -> {
                    val name = draft.name.trim()
                    if (name.isEmpty() || '\u0000' in name) {
                        throw InvalidInput("Tenant name cannot be blank or contain NUL characters.")
                    }
                    source.updateTenantName(UpdateTenantNameRequest(name))
                    publishIdentity(caller) { it.copy(tenantName = name) }
                    data
                }
                is MemberEdit.Change -> {
                    val target = draft.member
                    check(target in data.members)
                    check(
                        evaluateTenantMemberTransition(
                            caller.role, target.role, draft.role, target.userId == caller.userId,
                        ) == TenantTransitionOutcome.Allowed,
                    )
                    val role = draft.role
                    if (role == null) {
                        source.removeMember(RemoveMemberRequest(target.userId))
                        data.copy(members = data.members - target)
                    } else {
                        source.updateMemberRole(UpdateMemberRoleRequest(target.userId, role))
                        data.copy(members = data.members.map { if (it == target) it.copy(role = role) else it })
                    }
                }
                is MemberEdit.TransferOwnership -> {
                    val target = draft.member
                    check(target in data.members && canTransferTenantOwnership(caller.role, target.role, target.userId == caller.userId))
                    source.transferTenantOwnership(TransferTenantOwnershipRequest(target.userId))
                    publishIdentity(caller) { it.copy(role = TenantRole.Admin) }
                    data.copy(
                        members = data.members.map {
                            when (it.userId) {
                                caller.userId -> it.copy(role = TenantRole.Admin)
                                target.userId -> it.copy(role = TenantRole.Owner)
                                else -> it
                            }
                        },
                    )
                }
                is MemberEdit.Invite -> {
                    val hours = draft.hours.toInt()
                    require(hours > 0 && draft.role != TenantRole.Owner)
                    val issued = source.createTenantInvitation(CreateTenantInvitationRequest(draft.role, hours))
                    return GovernanceState(data.copy(invitations = listOf(issued.invitation) + data.invitations), MemberEdit.Link(issued))
                }
                is MemberEdit.Revoke -> {
                    check(draft.invitation in data.invitations && draft.invitation.acceptedAt == null)
                    check(source.revokeTenantInvitation(draft.invitation.inviteId))
                    data.copy(invitations = data.invitations - draft.invitation)
                }
                is MemberEdit.Link -> return GovernanceState(data)
            }
            return GovernanceState(updated)
        }
    }

    private val hookPages = UserNotificationHookKind.entries.associateWith { kind ->
        object : Page<List<UserNotificationHook>, HookEdit>() {
            override suspend fun load(caller: UserContext) = source.listHooks(kind)

            override suspend fun save(
                caller: UserContext, data: List<UserNotificationHook>, draft: HookEdit,
            ): GovernanceState<List<UserNotificationHook>, HookEdit> {
                val edit = when (draft) {
                    is HookEdit.Delete -> {
                        check(draft.hook in data && draft.hook.kind == kind)
                        check(source.deleteHook(draft.hook.hookId))
                        return GovernanceState(data - draft.hook)
                    }
                    is HookEdit.Toggle -> HookDraft(draft.hook.kind, draft.hook, enabled = draft.enabled)
                    is HookDraft -> draft
                }
                check(edit.kind == kind && (edit.original == null || edit.original in data))
                require(edit.name.isNotBlank() && edit.command.isNotBlank())
                check(environments.value.any { it.environmentId.value == edit.environmentId && it.isHookTarget(caller) })
                val saved = source.saveHook(edit.copy(name = edit.name.trim()))
                val updated = if (edit.original == null) data + saved else data.map { if (it == edit.original) saved else it }
                return GovernanceState(updated)
            }
        }
    }

    override fun hooks(kind: UserNotificationHookKind): GovernancePage<List<UserNotificationHook>, HookEdit> =
        hookPages.getValue(kind)

    private suspend fun publishIdentity(caller: UserContext, change: (SettingsIdentity) -> SettingsIdentity) {
        currentCoroutineContext().ensureActive()
        identity.update { if (it.caller == caller) change(it) else it }
    }

    override fun close() {
        owner.cancel()
        profile.hide()
        members.hide()
        hookPages.values.forEach { it.hide() }
    }

    private abstract inner class Page<T : Any, D : Any> : GovernancePage<T, D> {
        private val snapshot = MutableStateFlow(GovernanceState<T, D>())
        override val state = snapshot.asStateFlow()
        private var mount: CoroutineScope? = null
        private var mountedCaller: UserContext? = null

        protected abstract suspend fun load(caller: UserContext): T
        protected abstract suspend fun save(caller: UserContext, data: T, draft: D): GovernanceState<T, D>

        override fun show(identity: SettingsIdentity) {
            if (!owner.isActive || identity.caller != this@GovernanceOwner.identity.value.caller) return
            hide()
            mountedCaller = identity.caller
            val scope = CoroutineScope(owner.coroutineContext + SupervisorJob(owner.coroutineContext[Job]))
            mount = scope
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                this@GovernanceOwner.identity.map { it.caller }.distinctUntilChanged().collect { caller ->
                    if (scope === mount && caller != mountedCaller) hide()
                }
            }
            refresh()
        }

        override fun hide() {
            mount?.cancel()
            mount = null
            mountedCaller = null
            snapshot.value = GovernanceState()
        }

        private fun current(token: Any): GovernanceState<T, D>? = snapshot.value.takeIf {
            it.token === token && !it.busy && mount?.isActive == true && mountedCaller == identity.value.caller
        }

        override fun begin(token: Any, draft: D, submitImmediately: Boolean) {
            val old = current(token) ?: return
            if (old.data == null || old.draft != null) return
            val editor = GovernanceState(old.data, draft)
            snapshot.value = editor
            if (submitImmediately) submit(editor.token)
        }

        override fun edit(token: Any, transform: (D) -> D) {
            val old = current(token) ?: return
            snapshot.value = old.copy(draft = transform(old.draft ?: return), error = null)
        }

        override fun dismiss(token: Any) {
            val old = current(token) ?: return
            snapshot.value = GovernanceState(old.data)
        }

        override fun refresh() {
            val old = current(snapshot.value.token) ?: return
            if (old.draft == null) run(old) { GovernanceState(data = load(it)) }
        }

        override fun submit(token: Any) {
            val old = current(token) ?: return
            val data = old.data ?: return
            val draft = old.draft ?: return
            run(old) { save(it, data, draft) }
        }

        private fun run(old: GovernanceState<T, D>, operation: suspend (UserContext) -> GovernanceState<T, D>) {
            val scope = mount ?: return
            val caller = mountedCaller ?: return
            snapshot.value = old.copy(busy = true, error = null)
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val result = try {
                    operation(caller)
                } catch (failure: Exception) {
                    ensureActive()
                    val error = failure.governanceError(old.draft != null)
                    if (old.draft is HookEdit.Toggle) GovernanceState<T, D>(data = old.data, error = error)
                    else old.copy(error = error)
                }
                if (isActive && scope === mount && caller == identity.value.caller) snapshot.value = result
            }
        }
    }
}

private class InvalidInput(override val message: String) : IllegalArgumentException(message)

// A transport or decode error can contain the one-time link or a hook command.
private fun Exception.governanceError(write: Boolean): String {
    if (this is InvalidInput) return message
    val reported = (this as? BusinessCallException)?.reportedError
    return when (reported?.code) {
        BusinessErrorCode.INVALID_REQUEST -> "Invalid input. Check the entered value and try again."
        BusinessErrorCode.LAST_OWNER_PROTECTED -> "The tenant owner cannot be modified or removed here. Transfer ownership first."
        BusinessErrorCode.FORBIDDEN -> "Permission denied. Refresh to check your role."
        BusinessErrorCode.RESOURCE_NAME_CONFLICT -> "A hook with this name already exists."
        BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY -> "Choose an available environment."
        BusinessErrorCode.INVALID_INVITATION -> "This invitation is no longer available. Refresh the list."
        else -> {
            val message = if (write) "Change not confirmed. Refresh before retrying." else "Could not load settings. Try refreshing."
            if (reported == null) message else "$message (${reported.code}, request ${reported.requestId})"
        }
    }
}
