package io.github.stream29.kodex.app.settings.contract

import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.formatBusinessCallFailureMessage
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.rpc.models.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.seconds

public actual fun createGovernanceViewModel(
    scope: CoroutineScope,
    source: GovernanceDataSource,
    environments: StateFlow<List<EnvironmentDescriptor>>,
    identity: MutableStateFlow<SettingsIdentity>,
    isStopped: () -> Boolean,
    awaitStop: suspend () -> Unit,
    isRetryableRead: (Throwable) -> Boolean,
): () -> GovernanceViewModel {
    val workspace = HookWorkspace(scope, source, isStopped, awaitStop, isRetryableRead)
    return { GovernanceOwner(scope, source, environments, identity, workspace) }
}

private class HookMount(
    val kind: UserNotificationHookKind,
    val caller: UserContext,
    val onInvalidated: (unconfirmed: Boolean) -> Unit,
) {
    fun sameSubject(other: HookMount): Boolean =
        caller.userId == other.caller.userId && caller.tenantId == other.caller.tenantId
}

private class HookKindSlot {
    var active: HookMount? = null
    var unconfirmed: Boolean = false
}

// Workspace-scoped hook write custody and per-kind mount/unconfirmed registry; serialized on the interaction dispatcher.
private class HookWorkspace(
    private val workspaceScope: CoroutineScope,
    private val source: GovernanceDataSource,
    private val isStopped: () -> Boolean,
    private val awaitStop: suspend () -> Unit,
    private val isRetryableRead: (Throwable) -> Boolean,
) {
    private val slots = UserNotificationHookKind.entries.associateWith { HookKindSlot() }

    init {
        workspaceScope.coroutineContext[Job]?.invokeOnCompletion {
            for (slot in slots.values) {
                slot.active = null
                slot.unconfirmed = false
            }
        }
    }

    fun register(mount: HookMount): Boolean {
        if (!workspaceScope.isActive) return false
        val slot = slots.getValue(mount.kind)
        slot.active = mount
        return slot.unconfirmed
    }

    fun unregister(mount: HookMount) {
        val slot = slots.getValue(mount.kind)
        if (slot.active === mount) {
            slot.active = null
        }
    }

    fun hasUnconfirmed(kind: UserNotificationHookKind): Boolean =
        workspaceScope.isActive && slots.getValue(kind).unconfirmed

    fun isReadStopped(): Boolean = !workspaceScope.isActive || isStopped()

    suspend fun awaitReadStop() = awaitStop()

    fun isReadRetryable(failure: Throwable): Boolean = isRetryableRead(failure)

    fun saveHook(
        origin: HookMount?,
        submitted: HookDraft,
    ): Deferred<Result<UserNotificationHook>> = launchHookWrite(origin, submitted.kind) {
        source.saveHook(submitted)
    }

    fun deleteHook(
        origin: HookMount?,
        kind: UserNotificationHookKind,
        hookId: String,
    ): Deferred<Result<Boolean>> = launchHookWrite(origin, kind) {
        source.deleteHook(hookId)
    }

    private fun <R> launchHookWrite(
        origin: HookMount?,
        kind: UserNotificationHookKind,
        call: suspend () -> R,
    ): Deferred<Result<R>> = workspaceScope.async(start = CoroutineStart.UNDISPATCHED) {
        val result = try {
            Result.success(call())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Result.failure(failure)
        }
        val unconfirmed = when (val failure = result.exceptionOrNull()) {
            null -> false
            is Exception -> when (failure.hookWriteFailure()) {
                BusinessCallFailure.NotSent,
                is BusinessCallFailure.Reported -> return@async result
                BusinessCallFailure.Unconfirmed,
                BusinessCallFailure.Transient -> true
            }
            else -> return@async result
        }
        if (workspaceScope.isActive) {
            val slot = slots.getValue(kind)
            if (unconfirmed) {
                slot.unconfirmed = true
            }
            val receiver = slot.active
            if (receiver != null && receiver !== origin &&
                (origin == null || receiver.sameSubject(origin))
            ) {
                receiver.onInvalidated(unconfirmed)
            }
        }
        result
    }
}

private val SettingsIdentity.caller get() = UserContext(userId, tenantId, role)

public actual fun EnvironmentDescriptor.isHookTarget(caller: UserContext): Boolean =
    status != EnvironmentStatus.Revoked && owner != ResourceOwner.Platform && owner?.isVisibleTo(caller) == true

private class GovernanceOwner(
    scope: CoroutineScope,
    private val source: GovernanceDataSource,
    override val environments: StateFlow<List<EnvironmentDescriptor>>,
    private val identity: MutableStateFlow<SettingsIdentity>,
    private val workspace: HookWorkspace,
) : GovernanceViewModel {
    private val owner = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))

    override val profile: GovernancePage<Unit, String> = object : Page<Unit, String>() {
        override suspend fun load(caller: UserContext) = Unit

        override suspend fun save(caller: UserContext, old: GovernanceState<Unit, String>): GovernanceState<Unit, String> {
            val draft = checkNotNull(old.draft)
            val name = normalizeDisplayName(draft)
                ?: throw InvalidInput("Display name cannot be blank or contain control characters.")
            source.updateProfile(UpdateProfileRequest(name))
            publishIdentity(caller) { it.copy(displayName = name) }
            return GovernanceState(data = Unit)
        }
    }

    override val members: TenantMembersPage = object : Page<TenantRoster, MemberEdit>(), TenantMembersPage {
        override suspend fun load(caller: UserContext): TenantRoster = coroutineScope {
            val tenant = async { source.getTenant() }
            val people = source.listTenantMembers()
            val self = people.single { it.userId == caller.userId }
            val info = tenant.await()
            check(info.tenantId == caller.tenantId)
            publishIdentity(caller) {
                it.copy(tenantName = info.name, username = self.username, displayName = self.displayName, role = self.role)
            }
            val invitations = if (caller.role.canManageTenant && self.role.canManageTenant) {
                TenantInvitations.Loading
            } else {
                TenantInvitations.Hidden
            }
            TenantRoster(people, invitations)
        }

        override fun mergeResult(
            start: GovernanceState<TenantRoster, MemberEdit>,
            result: GovernanceState<TenantRoster, MemberEdit>,
            current: GovernanceState<TenantRoster, MemberEdit>,
        ): GovernanceState<TenantRoster, MemberEdit> {
            val startData = start.data ?: return result
            val resultData = result.data ?: return result
            val currentData = current.data ?: return result
            if (startData.invitations != TenantInvitations.Loading || resultData.invitations != TenantInvitations.Loading) {
                return result
            }
            return if (currentData.invitations == resultData.invitations) {
                result
            } else {
                result.copy(data = resultData.copy(invitations = currentData.invitations))
            }
        }

        override fun afterLoad(start: TenantRoster?, published: TenantRoster) {
            if (start?.invitations == TenantInvitations.Loading || published.invitations != TenantInvitations.Loading) {
                return
            }
            readInvitations(
                TenantInvitationQuery(unacceptedOnly = false, after = null),
                (start?.invitations as? TenantInvitations.Settled)?.unconfirmedIssue,
                fullRefresh = true,
            )
        }

        override fun navigateInvitations(token: Any, action: InvitationNavigation) {
            val old = current(token) ?: return
            if (old.draft != null || !identity.value.role.canManageTenant) return
            val roster = old.data ?: return
            val page = roster.invitations as? TenantInvitations.Settled ?: return
            val query = when (action) {
                InvitationNavigation.Filter -> TenantInvitationQuery(!page.query.unacceptedOnly, after = null)
                InvitationNavigation.First -> {
                    if (page.query.after == null) return
                    page.query.copy(after = null)
                }
                InvitationNavigation.Retry -> if (page.error != null) page.query else return
                InvitationNavigation.More -> page.query.copy(after = page.next ?: return)
            }
            publishSnapshot(old.copy(data = roster.copy(invitations = TenantInvitations.Loading), token = Any()))
            readInvitations(query, page.unconfirmedIssue, fullRefresh = false)
        }

        private fun readInvitations(query: TenantInvitationQuery, priorIssue: String?, fullRefresh: Boolean) {
            readPartition(
                isLoading = { it.invitations == TenantInvitations.Loading },
                read = { caller ->
                    try {
                        val items = source.listTenantInvitations(query)
                        items.forEach {
                            check(it.tenantId == caller.tenantId && (!query.unacceptedOnly || it.acceptedAt == null))
                        }
                        val next = items.lastOrNull()?.let { TenantInvitationCursor(it.createdAt, it.inviteId) }
                        TenantInvitations.Settled(
                            query, next, items, unconfirmedIssue = if (fullRefresh) null else priorIssue,
                        )
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        TenantInvitations.Settled(
                            query, null, emptyList(), error = failure.governanceError(write = false),
                            unconfirmedIssue = priorIssue,
                        )
                    }
                },
                merge = { latest, page -> latest.copy(invitations = page) },
            )
        }

        override fun loadFailed(
            old: GovernanceState<TenantRoster, MemberEdit>,
            message: String,
        ): GovernanceState<TenantRoster, MemberEdit> {
            val data = old.data ?: return super.loadFailed(old, message)
            return old.copy(data = data.copy(memberRefreshError = message), error = null)
        }

        override fun acceptsDraft(data: TenantRoster, draft: MemberEdit): Boolean =
            if (draft is MemberEdit.Change) {
                if (draft.role == null) {
                    draft.member.userId !in data.unconfirmedRemovals
                } else {
                    data.memberRefreshError == null && draft.member.userId !in data.unconfirmedRoleChanges
                }
            } else {
                true
            }

        override fun begin(token: Any, draft: MemberEdit, submitImmediately: Boolean) {
            if (draft is MemberEdit.Invite || draft is MemberEdit.Revoke) {
                val old = current(token) ?: return
                if (old.data?.invitations !is TenantInvitations.Settled) return
            }
            super.begin(token, draft, submitImmediately)
        }

        override suspend fun save(
            caller: UserContext, old: GovernanceState<TenantRoster, MemberEdit>,
        ): GovernanceState<TenantRoster, MemberEdit> {
            val data = checkNotNull(old.data)
            val draft = checkNotNull(old.draft)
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
                        val outcome = try {
                            source.removeMember(RemoveMemberRequest(target.userId))
                        } catch (failure: Exception) {
                            currentCoroutineContext().ensureActive()
                            return failure.memberChangeState(data, draft)
                        }
                        data.copy(
                            members = data.members.filterNot { it.userId == target.userId },
                            unconfirmedRemovals = data.unconfirmedRemovals - target.userId,
                            lastRemovalNotice = outcome.removalNotice(target),
                            unconfirmedRoleChanges = data.unconfirmedRoleChanges - target.userId,
                        )
                    } else {
                        try {
                            source.updateMemberRole(UpdateMemberRoleRequest(target.userId, role))
                        } catch (failure: Exception) {
                            currentCoroutineContext().ensureActive()
                            return failure.memberChangeState(data, draft)
                        }
                        data.copy(members = data.members.map { if (it == target) it.copy(role = role) else it })
                    }
                }
                is MemberEdit.TransferOwnership -> {
                    val target = draft.member
                    check(target in data.members && canTransferTenantOwnership(caller.role, target.role, target.userId == caller.userId))
                    source.transferTenantOwnership(TransferTenantOwnershipRequest(target.userId))
                    publishIdentity(caller) { it.copy(role = TenantRole.Admin) }
                    data
                }
                is MemberEdit.Invite -> {
                    val invitations = checkNotNull(data.invitations as? TenantInvitations.Settled)
                    val hours = draft.hours.toIntOrNull()
                    if (hours == null || hours <= 0) {
                        throw InvalidInput("Enter a positive whole number of hours.")
                    }
                    require(draft.role != TenantRole.Owner)
                    val request = CreateTenantInvitationRequest(draft.role, hours)
                    val issued = try {
                        source.createTenantInvitation(request)
                    } catch (failure: Exception) {
                        currentCoroutineContext().ensureActive()
                        return failure.invitationCreateState(data, invitations, draft)
                    }
                    return GovernanceState(
                        data.copy(invitations = invitations.copy(items = listOf(issued.invitation) + invitations.items)),
                        MemberEdit.Link(issued),
                    )
                }
                is MemberEdit.Revoke -> {
                    val invitations = checkNotNull(data.invitations as? TenantInvitations.Settled)
                    check(draft.invitation in invitations.items && draft.invitation.acceptedAt == null)
                    if (!source.revokeTenantInvitation(draft.invitation.inviteId)) {
                        return GovernanceState(
                            data = data,
                            draft = draft,
                            error = "This request did not revoke the invitation. To check its status, select Cancel, then Refresh.",
                        )
                    }
                    data.copy(invitations = invitations.copy(items = invitations.items - draft.invitation))
                }
                is MemberEdit.Link -> return GovernanceState(data)
            }
            return GovernanceState(updated)
        }
    }

    private val hookPages = UserNotificationHookKind.entries.associateWith { kind ->
        object : Page<List<UserNotificationHook>, HookEdit>(), HookPage {
            private var activeMount: HookMount? = null
            private var activeRuntime: HookMountRuntime? = null

            override fun onMount(scope: CoroutineScope, caller: UserContext) {
                val registered = HookMount(kind, caller) { unconfirmed ->
                    onHookInvalidated(scope, unconfirmed)
                }
                activeMount = registered
                val runtime = HookMountRuntime(
                    scope = scope,
                    caller = caller,
                    calibrating = workspace.register(registered),
                )
                activeRuntime = runtime
                val watcher = scope.launch(start = CoroutineStart.LAZY) {
                    if (!workspace.isReadStopped()) {
                        workspace.awaitReadStop()
                    }
                    if (isActive && runtime === activeRuntime && isCurrentMount(scope, caller)) {
                        runtime.stopBackgroundReads()
                    }
                }
                watcher.start()
            }

            override fun onUnmount(scope: CoroutineScope?) {
                val runtime = activeRuntime
                activeRuntime = null
                runtime?.stopBackgroundReads()
                val previous = activeMount
                activeMount = null
                if (previous != null) {
                    workspace.unregister(previous)
                }
            }

            override fun onBeginAllowed(token: Any, draft: HookEdit) {
                val runtime = activeRuntime ?: return
                runtime.cancelBackground(restoreHint = true)
                runtime.cancelTimer()
                runtime.errorSource = HookErrorSource.None
            }

            override fun onEditApplied() {
                activeRuntime?.errorSource = HookErrorSource.None
            }

            override fun onDismissApplied() {
                val runtime = activeRuntime ?: return
                runtime.errorSource = HookErrorSource.None
                afterForegroundSettled(runtime)
            }

            override fun onBeforeForegroundRead() {
                val runtime = activeRuntime ?: return
                runtime.cancelBackground(restoreHint = false)
                runtime.dirty = false
                runtime.cancelTimer()
                runtime.autoStopped = false
                runtime.timerStopped = false
                runtime.errorSource = HookErrorSource.None
            }

            override fun onBeforeForegroundWrite() {
                val runtime = activeRuntime ?: return
                runtime.cancelBackground(restoreHint = true)
                runtime.cancelTimer()
                runtime.errorSource = HookErrorSource.None
            }

            override fun onForegroundComplete(
                write: Boolean,
                result: GovernanceState<List<UserNotificationHook>, HookEdit>,
                failure: Exception?,
            ) {
                val runtime = activeRuntime ?: return
                if (write) {
                    runtime.errorSource = if (result.error != null) HookErrorSource.Write else HookErrorSource.None
                } else if (failure != null) {
                    runtime.errorSource = HookErrorSource.ForegroundRead
                    classifyReadFailure(runtime, failure)
                } else {
                    runtime.errorSource = HookErrorSource.None
                    runtime.autoStopped = false
                    runtime.timerStopped = false
                    if (runtime.transientRetryPending) {
                        runtime.transientRetryPending = false
                        runtime.nextBackoffSeconds = HookCalibrationInitialSeconds
                    }
                }
                afterForegroundSettled(runtime)
            }

            private fun onHookInvalidated(scope: CoroutineScope, unconfirmed: Boolean) {
                val runtime = activeRuntime ?: return
                if (runtime.scope !== scope || !isCurrentMount(runtime.scope, runtime.caller)) return
                if (unconfirmed) {
                    runtime.calibrating = true
                }
                if (workspace.isReadStopped()) {
                    runtime.stopBackgroundReads()
                    return
                }
                runtime.dirty = true
                scheduleBackgroundIfReady(runtime)
            }

            private fun afterForegroundSettled(runtime: HookMountRuntime) {
                if (runtime !== activeRuntime || !isCurrentMount(runtime.scope, runtime.caller)) return
                if (workspace.isReadStopped()) {
                    runtime.stopBackgroundReads()
                    return
                }
                val currentState = state.value
                if (currentState.busy || currentState.draft != null) return
                when {
                    runtime.dirty -> scheduleBackgroundIfReady(runtime)
                    !runtime.autoStopped && !runtime.timerStopped &&
                        (runtime.calibrating || runtime.transientRetryPending) -> scheduleTimer(runtime)
                }
            }

            private fun scheduleBackgroundIfReady(runtime: HookMountRuntime) {
                if (runtime !== activeRuntime || !isCurrentMount(runtime.scope, runtime.caller)) return
                if (workspace.isReadStopped()) {
                    runtime.stopBackgroundReads()
                    return
                }
                if (runtime.autoStopped || runtime.bgJob != null || !runtime.dirty) return
                val currentState = state.value
                if (currentState.busy || currentState.draft != null) return
                runtime.bgConsumedHint = true
                runtime.dirty = false
                runtime.cancelTimer()
                val job = runtime.scope.launch(start = CoroutineStart.LAZY) {
                    val self = coroutineContext[Job]
                    if (workspace.isReadStopped()) {
                        if (runtime === activeRuntime && self === runtime.bgJob) {
                            runtime.stopBackgroundReads()
                        }
                        return@launch
                    }
                    val result = try {
                        Result.success(load(runtime.caller))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Result.failure(failure)
                    }
                    if (!isActive || self !== runtime.bgJob || runtime !== activeRuntime ||
                        !isCurrentMount(runtime.scope, runtime.caller)
                    ) {
                        return@launch
                    }
                    runtime.bgJob = null
                    runtime.bgConsumedHint = false
                    if (workspace.isReadStopped()) {
                        runtime.stopBackgroundReads()
                        return@launch
                    }
                    val old = state.value
                    if (old.busy || old.draft != null) return@launch
                    result.fold(
                        onSuccess = { refreshed ->
                            val clearError = runtime.errorSource == HookErrorSource.BackgroundRead ||
                                runtime.errorSource == HookErrorSource.ForegroundRead
                            if (clearError) runtime.errorSource = HookErrorSource.None
                            runtime.autoStopped = false
                            runtime.timerStopped = false
                            if (runtime.transientRetryPending) {
                                runtime.transientRetryPending = false
                                runtime.nextBackoffSeconds = HookCalibrationInitialSeconds
                            }
                            publishSnapshot(
                                old.copy(
                                    data = refreshed,
                                    token = if (refreshed == old.data) old.token else Any(),
                                    error = if (clearError) null else old.error,
                                ),
                            )
                        },
                        onFailure = { throwable ->
                            val failure = throwable as Exception
                            if (runtime.errorSource != HookErrorSource.Write) {
                                runtime.errorSource = HookErrorSource.BackgroundRead
                                publishSnapshot(old.copy(error = failure.governanceError(write = false)))
                            }
                            classifyReadFailure(runtime, failure)
                        },
                    )
                    afterForegroundSettled(runtime)
                }
                runtime.bgJob = job
                job.start()
            }

            private fun classifyReadFailure(runtime: HookMountRuntime, failure: Exception) {
                val responseLimit = failure is BusinessCallException &&
                    failure.reportedError?.code == BusinessErrorCode.RESPONSE_LIMIT
                when {
                    responseLimit -> {
                        runtime.timerStopped = true
                        runtime.transientRetryPending = false
                        runtime.cancelTimer()
                    }
                    workspace.isReadRetryable(failure) -> {
                        if (!runtime.timerStopped) {
                            runtime.transientRetryPending = true
                        }
                    }
                    else -> {
                        runtime.autoStopped = true
                        runtime.transientRetryPending = false
                        runtime.cancelTimer()
                    }
                }
            }

            private fun scheduleTimer(runtime: HookMountRuntime) {
                if (runtime !== activeRuntime || !isCurrentMount(runtime.scope, runtime.caller)) return
                if (workspace.isReadStopped()) {
                    runtime.stopBackgroundReads()
                    return
                }
                if (runtime.autoStopped || runtime.timerStopped || runtime.bgJob != null) return
                if (!runtime.calibrating && !runtime.transientRetryPending) return
                val currentState = state.value
                if (currentState.busy || currentState.draft != null) return
                runtime.cancelTimer()
                val waitSeconds = runtime.takeNextBackoffSeconds()
                val job = runtime.scope.launch(start = CoroutineStart.LAZY) {
                    val self = coroutineContext[Job]
                    delay(waitSeconds.seconds)
                    if (!isActive || self !== runtime.timerJob || runtime !== activeRuntime ||
                        !isCurrentMount(runtime.scope, runtime.caller)
                    ) {
                        return@launch
                    }
                    runtime.timerJob = null
                    if (workspace.isReadStopped()) {
                        runtime.stopBackgroundReads()
                        return@launch
                    }
                    runtime.dirty = true
                    scheduleBackgroundIfReady(runtime)
                }
                runtime.timerJob = job
                job.start()
            }

            override suspend fun load(caller: UserContext) = source.listHooks(kind)

            override fun refreshDraft(token: Any) {
                val old = current(token) ?: return
                val draft = old.draft as? HookDraft ?: return
                val check = draft.check ?: return
                onBeforeForegroundRead()
                run(old, write = false, isLoad = false) { caller ->
                    val refreshed = load(caller)
                    old.copy(
                        data = refreshed,
                        draft = draft.copy(check = check.copy(refreshed = true)),
                        error = null,
                    )
                }
            }

            override suspend fun save(
                caller: UserContext, old: GovernanceState<List<UserNotificationHook>, HookEdit>,
            ): GovernanceState<List<UserNotificationHook>, HookEdit> {
                val data = checkNotNull(old.data)
                val draft = checkNotNull(old.draft)
                val origin = activeMount
                val edit = when (draft) {
                    is HookEdit.Delete -> {
                        if (draft.hook !in data || draft.hook.kind != kind) {
                            throw InvalidInput(HookTargetCheckMessage)
                        }
                        val deleted = workspace.deleteHook(origin, kind, draft.hook.hookId).await().getOrThrow()
                        return GovernanceState(
                            data = data - draft.hook,
                            error = if (deleted) null else "Hook not found. Nothing was deleted by this request.",
                        )
                    }
                    is HookEdit.Toggle -> HookDraft(draft.hook.kind, draft.hook, enabled = draft.enabled)
                    is HookDraft -> draft
                }
                if (edit.kind != kind) {
                    throw InvalidInput(HookTargetCheckMessage)
                }
                if (draft is HookDraft && draft.check?.refreshed == true) {
                    val original = draft.original
                    val trimmedName = draft.name.trim()
                    if ((original != null && original !in data) ||
                        data.any { it.hookId != original?.hookId && it.name == trimmedName }
                    ) {
                        return old
                    }
                }
                if (edit.original != null && edit.original !in data) {
                    throw InvalidInput(HookTargetCheckMessage)
                }
                if (edit.name.isBlank() || edit.command.isBlank()) {
                    throw InvalidInput(HookNameAndCommandMessage)
                }
                if (environments.value.none { it.environmentId.value == edit.environmentId && it.isHookTarget(caller) }) {
                    throw InvalidInput(AvailableEnvironmentMessage)
                }
                val submitted = edit.copy(name = edit.name.trim())
                val saved = try {
                    workspace.saveHook(origin, submitted).await().getOrThrow()
                } catch (failure: Exception) {
                    if (draft is HookDraft) {
                        currentCoroutineContext()[HookSaveContext]?.submittedName = submitted.name
                    }
                    throw failure
                }
                val updated = if (edit.original == null) data + saved else data.map { if (it == edit.original) saved else it }
                return GovernanceState(updated)
            }
        }
    }

    override fun hooks(kind: UserNotificationHookKind): HookPage = hookPages.getValue(kind)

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
        protected abstract suspend fun save(caller: UserContext, old: GovernanceState<T, D>): GovernanceState<T, D>
        protected open fun acceptsDraft(data: T, draft: D): Boolean = true
        protected open fun loadFailed(
            old: GovernanceState<T, D>,
            message: String,
        ): GovernanceState<T, D> = old.copy(error = message)
        protected open fun mergeResult(
            start: GovernanceState<T, D>,
            result: GovernanceState<T, D>,
            current: GovernanceState<T, D>,
        ): GovernanceState<T, D> = result
        protected open fun afterLoad(start: T?, published: T) {}
        protected open fun onMount(scope: CoroutineScope, caller: UserContext) {}
        protected open fun onUnmount(scope: CoroutineScope?) {}
        protected open fun onBeginAllowed(token: Any, draft: D) {}
        protected open fun onEditApplied() {}
        protected open fun onDismissApplied() {}
        protected open fun onBeforeForegroundRead() {}
        protected open fun onBeforeForegroundWrite() {}
        protected open fun onForegroundComplete(write: Boolean, result: GovernanceState<T, D>, failure: Exception?) {}

        protected fun isCurrentMount(scope: CoroutineScope, caller: UserContext): Boolean =
            scope === mount && scope.isActive && caller == identity.value.caller

        protected fun publishSnapshot(value: GovernanceState<T, D>) {
            snapshot.value = value
        }

        override fun show(identity: SettingsIdentity) {
            if (!owner.isActive || identity.caller != this@GovernanceOwner.identity.value.caller) return
            hide()
            mountedCaller = identity.caller
            val scope = CoroutineScope(owner.coroutineContext + SupervisorJob(owner.coroutineContext[Job]))
            mount = scope
            onMount(scope, identity.caller)
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                this@GovernanceOwner.identity.map { it.caller }.distinctUntilChanged().collect { caller ->
                    if (scope === mount && caller != mountedCaller) hide()
                }
            }
            refresh()
        }

        override fun hide() {
            val previous = mount
            mount = null
            mountedCaller = null
            onUnmount(previous)
            previous?.cancel()
            snapshot.value = GovernanceState()
        }

        protected fun current(token: Any): GovernanceState<T, D>? = snapshot.value.takeIf {
            it.token === token && !it.busy && mount?.isActive == true && mountedCaller == identity.value.caller
        }

        private fun CoroutineScope.isMountValid(mountedScope: CoroutineScope, caller: UserContext): Boolean =
            isActive && mountedScope === mount && mountedCaller == caller && identity.value.caller == caller

        // Foreground commands may replace the token, draft or roster while this partition is loading.
        protected fun <R> readPartition(
            isLoading: (T) -> Boolean,
            read: suspend (UserContext) -> R,
            merge: (T, R) -> T,
        ) {
            val scope = mount ?: return
            val caller = mountedCaller ?: return
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                if (!isMountValid(scope, caller) || snapshot.value.data?.let(isLoading) != true) return@launch
                val result = read(caller)
                if (!isMountValid(scope, caller)) return@launch
                val latest = snapshot.value
                val data = latest.data ?: return@launch
                if (isLoading(data)) snapshot.value = latest.copy(data = merge(data, result))
            }
        }

        override fun begin(token: Any, draft: D, submitImmediately: Boolean) {
            val old = current(token) ?: return
            val data = old.data ?: return
            if (old.draft != null || !acceptsDraft(data, draft)) return
            onBeginAllowed(token, draft)
            val editor = GovernanceState(data, draft)
            snapshot.value = editor
            if (submitImmediately) submit(editor.token)
        }

        override fun edit(token: Any, transform: (D) -> D) {
            val old = current(token) ?: return
            val data = old.data ?: return
            val draft = old.draft ?: return
            val next = transform(draft)
            if (current(token) !== old || !acceptsDraft(data, next)) return
            snapshot.value = old.copy(draft = next, error = null)
            onEditApplied()
        }

        override fun dismiss(token: Any) {
            val old = current(token) ?: return
            snapshot.value = GovernanceState(old.data)
            onDismissApplied()
        }

        override fun refresh() {
            val old = current(snapshot.value.token) ?: return
            if (old.draft != null) return
            onBeforeForegroundRead()
            run(old, write = false, isLoad = true) { GovernanceState(data = load(it)) }
        }

        override fun submit(token: Any) {
            val old = current(token) ?: return
            if (old.data == null || old.draft == null) return
            onBeforeForegroundWrite()
            run(old, write = true, isLoad = false) { save(it, old) }
        }

        protected fun run(
            old: GovernanceState<T, D>,
            write: Boolean,
            isLoad: Boolean = false,
            operation: suspend (UserContext) -> GovernanceState<T, D>,
        ) {
            val scope = mount ?: return
            val caller = mountedCaller ?: return
            val hookSave = if (write && old.draft is HookDraft) HookSaveContext() else null
            snapshot.value = old.copy(busy = true, error = null)
            scope.launch(context = hookSave ?: EmptyCoroutineContext, start = CoroutineStart.UNDISPATCHED) {
                if (!isMountValid(scope, caller)) return@launch
                var succeeded = false
                var failureOut: Exception? = null
                val result = try {
                    operation(caller).also { succeeded = true }
                } catch (failure: Exception) {
                    ensureActive()
                    failureOut = failure
                    val draft = old.draft
                    when {
                        !write -> loadFailed(old, failure.governanceError(write = false))
                        draft is HookEdit -> {
                            val classified = failure.hookWriteFailure()
                            val error = failure.hookWriteError(draft, classified)
                            val submittedName = hookSave?.submittedName
                            when {
                                draft is HookEdit.Toggle -> GovernanceState<T, D>(data = old.data, error = error)
                                draft is HookDraft &&
                                    classified == BusinessCallFailure.Unconfirmed &&
                                    submittedName != null -> {
                                    @Suppress("UNCHECKED_CAST") // draft came from old.draft: D, so D is a supertype of HookDraft.
                                    val nextDraft = draft.copy(check = HookCheck(submittedName, refreshed = false)) as D
                                    old.copy(draft = nextDraft, error = error)
                                }
                                else -> old.copy(error = error)
                            }
                        }
                        else -> old.copy(error = failure.governanceError(write = true))
                    }
                }
                if (!isMountValid(scope, caller)) return@launch
                val published = mergeResult(old, result, snapshot.value)
                snapshot.value = published
                onForegroundComplete(write, published, failureOut)
                if (!isLoad || !succeeded) return@launch
                val publishedData = published.data ?: return@launch
                if (!isMountValid(scope, caller)) return@launch
                afterLoad(old.data, publishedData)
            }
        }
    }
}

private const val HookCalibrationInitialSeconds: Long = 30L
private const val HookCalibrationMaxSeconds: Long = 300L

private enum class HookErrorSource { None, Write, ForegroundRead, BackgroundRead }

private class HookMountRuntime(
    val scope: CoroutineScope,
    val caller: UserContext,
    var calibrating: Boolean,
) {
    var dirty: Boolean = false
    var autoStopped: Boolean = false
    var timerStopped: Boolean = false
    var transientRetryPending: Boolean = false
    var nextBackoffSeconds: Long = HookCalibrationInitialSeconds
    var bgJob: Job? = null
    var bgConsumedHint: Boolean = false
    var timerJob: Job? = null
    var errorSource: HookErrorSource = HookErrorSource.None

    fun takeNextBackoffSeconds(): Long {
        val current = nextBackoffSeconds
        nextBackoffSeconds = (current * 2L).coerceAtMost(HookCalibrationMaxSeconds)
        return current
    }

    fun cancelBackground(restoreHint: Boolean) {
        val previous = bgJob
        bgJob = null
        if (restoreHint && bgConsumedHint) {
            dirty = true
        }
        bgConsumedHint = false
        previous?.cancel()
    }

    fun cancelTimer() {
        val previous = timerJob
        timerJob = null
        previous?.cancel()
    }

    fun stopBackgroundReads() {
        cancelBackground(restoreHint = false)
        cancelTimer()
    }
}

private const val HookNotSentMessage = "Hook change not sent."
private const val HookNotAppliedMessage = "Hook change not applied."
private const val HookNotFoundMessage = "Hook not found. No change was made."
private const val HookNotFoundEditMessage = "Copy any changes before canceling, then refresh."
private const val HookNotFoundToggleMessage = "Refresh the list."
private const val HookConflictEditMessage = "This hook changed. Copy any changes before canceling, then refresh and reopen it."
private const val HookConflictToggleMessage = "This hook changed. Refresh to check the latest version."
private const val UnconfirmedWriteMessage = "Change not confirmed. Refresh before retrying."
private const val AvailableEnvironmentMessage = "Choose an available environment."
private const val HookTargetCheckMessage = "Check the selected hook and try again."
private const val HookNameAndCommandMessage = "Enter a hook name and command."
private const val HookRequestPrepMessage = "Check the request, including its size."
private const val CheckPermissionsMessage = "Check your permissions."

private class HookSaveContext : AbstractCoroutineContextElement(Key) {
    var submittedName: String? = null

    companion object Key : CoroutineContext.Key<HookSaveContext>
}

private const val LastOwnerProtectedMessage =
    "The tenant owner cannot be modified or removed here. Transfer ownership first."

private fun MemberRemovalResult.removalNotice(target: TenantMemberInfo): String {
    val label = target.username.trim().ifEmpty { target.displayName.trim().ifEmpty { "this member" } }
    return when (this) {
        MemberRemovalResult.Marked ->
            "Marked $label for removal. Permanent deletion is not yet confirmed, and this does not confirm that all stop signals succeeded or that the mark is still present. Refresh to check the member list; absence does not confirm deletion."
        MemberRemovalResult.Removed ->
            "Removed $label. Permanent deletion completed. External cleanup is not guaranteed to have finished."
    }
}

private fun Exception.directWriteOutcome(): BusinessCallFailure? =
    (this as? BusinessCallException)?.failure

private fun Exception.safeWriteDiagnostic(action: String): String =
    if (this is BusinessCallException) {
        message ?: formatBusinessCallFailureMessage(failure, routeId, detail, cause)
    } else {
        settingsDiagnostic(action)
    }

private fun Exception.memberChangeState(
    data: TenantRoster,
    draft: MemberEdit.Change,
): GovernanceState<TenantRoster, MemberEdit> {
    val targetId = draft.member.userId
    val isRemoval = draft.role == null
    val failure = directWriteOutcome()
    val (summary, keepDraft) = when {
        failure is BusinessCallFailure.NotSent ->
            (if (isRemoval) "Removal request not sent." else "Role change request not sent.") to true
        failure is BusinessCallFailure.Reported && failure.error.effect == BusinessEffect.NotApplied ->
            (if (failure.error.code == BusinessErrorCode.LAST_OWNER_PROTECTED) {
                LastOwnerProtectedMessage
            } else if (isRemoval) {
                "Removal not applied."
            } else {
                "Role change not applied."
            }) to true
        else ->
            (if (isRemoval) {
                "Removal not confirmed. Refresh to check this member. Absence does not confirm deletion."
            } else {
                "Role change outcome unknown. Refresh to check this member before trying again; another submission is a new request."
            }) to false
    }
    val diagnostic = safeWriteDiagnostic(if (isRemoval) "Remove member" else "Change role")
    val diagnosticLabel = if (isRemoval) {
        "Diagnostic (not proof of removal)"
    } else {
        "Diagnostic (not proof of role change)"
    }
    val text = "$summary\n$diagnosticLabel: $diagnostic".protectDiagnosticCredentials()
    return if (keepDraft) {
        GovernanceState(data, draft, error = text)
    } else if (isRemoval) {
        GovernanceState(data.copy(unconfirmedRemovals = data.unconfirmedRemovals + (targetId to text)))
    } else {
        GovernanceState(data.copy(unconfirmedRoleChanges = data.unconfirmedRoleChanges + (targetId to text)))
    }
}

private class InvalidInput(override val message: String) : IllegalArgumentException(message)

private fun Exception.hookWriteFailure(): BusinessCallFailure = when {
    this is InvalidInput -> BusinessCallFailure.NotSent
    this is BusinessCallException -> when (val callFailure = failure) {
        BusinessCallFailure.NotSent -> BusinessCallFailure.NotSent
        is BusinessCallFailure.Reported ->
            if (callFailure.error.effect == BusinessEffect.NotApplied) callFailure else BusinessCallFailure.Unconfirmed
        BusinessCallFailure.Unconfirmed, BusinessCallFailure.Transient -> BusinessCallFailure.Unconfirmed
    }
    else -> BusinessCallFailure.Unconfirmed
}

private fun Exception.hookWriteError(
    edit: HookEdit,
    classified: BusinessCallFailure,
): String = when (classified) {
    BusinessCallFailure.NotSent ->
        if (this is InvalidInput) "$HookNotSentMessage $message"
        else "$HookNotSentMessage $HookRequestPrepMessage"
    is BusinessCallFailure.Reported -> {
        val error = classified.error
        when {
            error.code == BusinessErrorCode.NOT_FOUND && edit is HookDraft && edit.original != null ->
                "$HookNotFoundMessage $HookNotFoundEditMessage"
            error.code == BusinessErrorCode.NOT_FOUND && edit is HookEdit.Toggle ->
                "$HookNotFoundMessage $HookNotFoundToggleMessage"
            error.code == BusinessErrorCode.USER_NOTIFICATION_HOOK_CONFLICT && edit is HookDraft && edit.original != null ->
                "$HookNotAppliedMessage $HookConflictEditMessage"
            error.code == BusinessErrorCode.USER_NOTIFICATION_HOOK_CONFLICT && edit is HookEdit.Toggle ->
                "$HookNotAppliedMessage $HookConflictToggleMessage"
            else -> {
                val detail = error.code.governanceHint() ?: "(${error.code}, request ${error.requestId})"
                "$HookNotAppliedMessage $detail"
            }
        }
    }
    BusinessCallFailure.Unconfirmed, BusinessCallFailure.Transient -> {
        val reported = (this as? BusinessCallException)?.reportedError
        val base = if (reported?.code == BusinessErrorCode.FORBIDDEN) {
            "$UnconfirmedWriteMessage $CheckPermissionsMessage"
        } else {
            UnconfirmedWriteMessage
        }
        if (reported == null) base else "$base (${reported.code}, request ${reported.requestId})"
    }
}

private fun Exception.invitationCreateState(
    data: TenantRoster,
    invitations: TenantInvitations.Settled,
    draft: MemberEdit.Invite,
): GovernanceState<TenantRoster, MemberEdit> {
    val failure = directWriteOutcome()
    val (summary, keepDraft) = when {
        failure is BusinessCallFailure.NotSent ->
            "Invitation request not sent." to true
        failure is BusinessCallFailure.Reported && failure.error.effect == BusinessEffect.NotApplied ->
            (if (failure.error.code == BusinessErrorCode.INVALID_INVITATION) {
                "Invitations were unavailable. No invitation was created by this request."
            } else {
                "Invitation not created."
            }) to true
        else ->
            "Invitation creation was not confirmed and may have succeeded. The list may be outdated; refresh to verify. The one-time link cannot be recovered from the list, and creating again creates another invitation." to false
    }
    val diagnostic = safeWriteDiagnostic("Create invitation")
    val text = "$summary\nDiagnostic (not proof of invitation creation): $diagnostic".protectDiagnosticCredentials()
    return if (keepDraft) {
        GovernanceState(data, draft, error = text)
    } else {
        GovernanceState(data.copy(invitations = invitations.copy(unconfirmedIssue = text)))
    }
}

private fun BusinessErrorCode.governanceHint(): String? = when (this) {
    BusinessErrorCode.INVALID_REQUEST -> "Invalid input. Check the entered value and try again."
    BusinessErrorCode.LAST_OWNER_PROTECTED -> LastOwnerProtectedMessage
    BusinessErrorCode.FORBIDDEN -> "Permission denied. Refresh to check your role."
    BusinessErrorCode.RESOURCE_NAME_CONFLICT -> "A hook with this name already exists."
    BusinessErrorCode.INVALID_ENVIRONMENT_OR_DIRECTORY -> AvailableEnvironmentMessage
    BusinessErrorCode.INVALID_INVITATION -> "This invitation is no longer available. Refresh the list."
    else -> null
}

// A transport or decode error can contain the one-time link or a hook command.
private fun Exception.governanceError(write: Boolean): String {
    if (this is InvalidInput) return message
    val reported = (this as? BusinessCallException)?.reportedError
    reported?.code?.governanceHint()?.let { return it }
    val message = if (write) UnconfirmedWriteMessage else "Could not load settings. Try refreshing."
    return if (reported == null) message else "$message (${reported.code}, request ${reported.requestId})"
}
