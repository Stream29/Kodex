package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.models.TenantMemberInfo
import io.github.stream29.kodex.rpc.models.TenantTransitionOutcome
import io.github.stream29.kodex.rpc.models.canTransferTenantOwnership
import io.github.stream29.kodex.rpc.models.evaluateTenantMemberTransition
import io.github.stream29.kodex.rpc.models.normalizeDisplayName
import kotlin.time.Clock

internal const val UnavailableAccountLabel: String = "Deleted or unavailable account"
internal const val UnavailableTenantLabel: String = "Unavailable tenant"
private const val UnavailableAccountInlineLabel: String = "deleted or unavailable account"

private fun formatMemberLabel(
    member: TenantMemberInfo,
    unavailableLabel: String = UnavailableAccountLabel,
): String {
    val display = member.displayName.trim()
    val username = member.username.trim()
    return when {
        display.isNotEmpty() && username.isNotEmpty() -> "$display ($username)"
        display.isNotEmpty() -> display
        username.isNotEmpty() -> username
        else -> unavailableLabel
    }
}

private fun Map<UserId, TenantMemberInfo>.inviteAccountLabel(userId: UserId?): String =
    userId?.let { this[it] }?.let { formatMemberLabel(it, UnavailableAccountInlineLabel) }
        ?: UnavailableAccountInlineLabel

@Composable
internal fun <T, D> GovernancePage<T, D>.mountedState(identity: SettingsIdentity): GovernanceState<T, D> =
    key(this, identity.userId, identity.tenantId, identity.role) {
        DisposableEffect(Unit) {
            show(identity)
            onDispose { hide() }
        }
        // Do not seed a new composition with the previous mount's draft or one-time link.
        state.collectAsState(initial = GovernanceState<T, D>()).value
    }

@Composable
internal fun GovernanceBody(state: GovernanceState<*, *>, content: @Composable () -> Unit) {
    UiColumn {
        state.error?.let { UiProse(it, UiTextRole.Error) }
        if (state.busy && state.draft == null) UiText("Loading…", UiTextRole.Supporting)
        content()
    }
}

@Composable
internal fun <T, D> GovernancePage<T, D>.EditorModal(
    root: SettingsRootRenderer, state: GovernanceState<T, D>, title: String, content: @Composable () -> Unit,
) {
    key(state.token) {
        root.Modal(SettingsModalFrame.Access, title, { dismiss(state.token) }) {
            state.error?.let { UiProse(it, UiTextRole.Error) }
            content()
        }
    }
}

@Composable
internal fun <T, D> GovernancePage<T, D>.EditorActions(
    state: GovernanceState<T, D>,
    label: String = "Save",
    valid: Boolean = true,
    destructive: Boolean = false,
) {
    UiActions {
        UiAction("Cancel", { dismiss(state.token) }, enabled = !state.busy, autoFocus = destructive)
        UiAction(
            if (state.busy) "Working…" else label, { submit(state.token) },
            enabled = !state.busy && valid, role = if (destructive) UiActionRole.Destructive else UiActionRole.Primary,
        )
    }
}

@Composable
internal fun GovernancePage<Unit, String>.ProfileIdentityContent(
    state: GovernanceState<Unit, String>, identity: SettingsIdentity, chrome: SettingsChrome,
) {
    GovernanceBody(state) {
        val details = buildList {
            identity.username.takeIf(String::isNotBlank)?.let { add("Username: $it") }
            identity.email?.takeIf(String::isNotBlank)?.let { add("Email: $it") }
        }
        chrome.IdentityHero(
            SettingsScope.User,
            identity.displayName.ifBlank { identity.username.ifBlank { UnavailableAccountLabel } },
            details,
            "${identity.tenantName.ifBlank { UnavailableTenantLabel }} (${identity.role})",
        ) {
            UiAction("Edit name", { begin(state.token, identity.displayName) }, state.data != null && !state.busy)
        }
    }
}

@Composable
internal fun GovernancePage<Unit, String>.ProfileDialog(root: SettingsRootRenderer, state: GovernanceState<Unit, String>) {
    val draft = state.draft ?: return
    val valid = normalizeDisplayName(draft) != null
    EditorModal(root, state, "Edit name") {
        root.fields.preferences.TextField(
            state.token, "Display name", draft, true, !state.busy, { if (valid) submit(state.token) },
        ) { name -> edit(state.token) { name } }
        if (!valid) UiText("Enter a non-empty display name without control characters.", UiTextRole.Error)
        EditorActions(state, valid = valid)
    }
}

@Composable
internal fun TenantMembersContent(
    page: TenantMembersPage, state: GovernanceState<TenantRoster, MemberEdit>,
    identity: SettingsIdentity, root: SettingsRootRenderer,
) {
    val renderer = root.fields.preferences
    GovernanceBody(state) {
        val manager = identity.role.canManageTenant
        val roster = state.data
        val invitations = roster?.invitations
        val invitationsLoading = invitations == TenantInvitations.Loading
        val writable = manager && roster != null && !state.busy && state.draft == null
        val invitationsWritable = writable && invitations is TenantInvitations.Settled
        val shownToken = state.token
        root.chrome.IdentityHero(
            SettingsScope.Tenant,
            identity.tenantName.ifBlank { UnavailableTenantLabel },
            emptyList(),
            identity.role.name,
        ) {
            if (manager) UiAction("Edit name", { page.begin(state.token, MemberEdit.Rename(identity.tenantName)) }, writable)
        }
        if (!manager) root.chrome.InfoStrip("Only tenant owners or admins can manage members.", true, null)
        renderer.SectionHeader(roster?.let { "Members (${it.members.size})" } ?: "Members") {
            UiActions {
                UiAction(
                    if (invitationsLoading) "Refresh members" else "Refresh",
                    {
                        val live = page.state.value
                        if (live.token === shownToken &&
                            (live.data?.invitations == TenantInvitations.Loading) == invitationsLoading
                        ) {
                            page.refresh()
                        }
                    },
                    !state.busy,
                )
                if (manager) UiAction(
                    "Invite member",
                    { page.begin(state.token, MemberEdit.Invite()) },
                    invitationsWritable,
                    role = UiActionRole.Primary,
                )
            }
        }
        if (roster == null) return@GovernanceBody
        if (manager) {
            (invitations as? TenantInvitations.Settled)?.unconfirmedIssue?.let {
                UiProse(it, UiTextRole.Error)
            }
        }
        roster.memberRefreshError?.let {
            UiProse("$it Displayed roles may be outdated; refresh to try again.", UiTextRole.Error)
        }
        roster.lastRemovalNotice?.let { UiProse(it, UiTextRole.Supporting) }
        val membersById = remember(roster.members) { roster.members.associateBy { it.userId } }
        roster.members.forEach { member ->
            key(member.userId) {
                val self = member.userId == identity.userId
                fun allowed(nextRole: TenantRole?): Boolean =
                    evaluateTenantMemberTransition(identity.role, member.role, nextRole, self) ==
                        TenantTransitionOutcome.Allowed
                val roleOptions = remember(identity.role, member.role, self) {
                    TenantRole.entries.mapNotNull { role ->
                        if (allowed(role)) UiChoiceOption(role.name, role.name, role != member.role) else null
                    }
                }
                val display = member.displayName.trim()
                val username = member.username.trim()
                val title = display.ifEmpty { username.ifEmpty { UnavailableAccountLabel } }
                val supporting = username.takeIf { it.isNotEmpty() && display.isNotEmpty() }
                val unconfirmedRemoval = roster.unconfirmedRemovals[member.userId]
                val unconfirmedRoleChange = roster.unconfirmedRoleChanges[member.userId]
                renderer.Item(if (self) "$title (you)" else title, supporting, true) {
                    if (roleOptions.any { it.enabled }) {
                        renderer.ActionMenu(
                            menuKey = "member:${member.userId}", label = member.role.name,
                            options = roleOptions,
                            onSelect = { page.begin(state.token, MemberEdit.Change(member, TenantRole.valueOf(it))) },
                            enabled = writable && unconfirmedRoleChange == null && roster.memberRefreshError == null,
                            role = UiActionRole.Secondary,
                        )
                    } else UiText(member.role.name, UiTextRole.Supporting)
                    if (canTransferTenantOwnership(identity.role, member.role, self)) {
                        UiAction(
                            "Transfer ownership",
                            { page.begin(state.token, MemberEdit.TransferOwnership(member)) },
                            writable,
                            role = UiActionRole.Secondary,
                        )
                    }
                    if (allowed(null)) {
                        UiAction(
                            "Remove",
                            { page.begin(state.token, MemberEdit.Change(member, null)) },
                            writable && unconfirmedRemoval == null,
                            role = UiActionRole.Destructive,
                        )
                    }
                }
                unconfirmedRemoval?.let { UiProse(it, UiTextRole.Error) }
                unconfirmedRoleChange?.let { UiProse(it, UiTextRole.Error) }
            }
        }
        if (manager && invitations != null && invitations != TenantInvitations.Hidden) renderer.Section("Invitations") {
            when (invitations) {
                TenantInvitations.Hidden -> Unit
                TenantInvitations.Loading -> UiText("Loading…", UiTextRole.Supporting)
                is TenantInvitations.Settled -> {
                    val unaccepted = invitations.query.unacceptedOnly
                    val first = invitations.query.after == null
                    val range = if (unaccepted) "Unaccepted only" else "All invitations"
                    UiText(if (first) "$range · First page" else "$range · Continued", UiTextRole.Supporting)
                    UiActions {
                        UiAction(
                            if (unaccepted) "All invitations" else "Unaccepted only",
                            { page.navigateInvitations(shownToken, InvitationNavigation.Filter) },
                            invitationsWritable,
                        )
                        if (!first) UiAction(
                            "First page",
                            { page.navigateInvitations(shownToken, InvitationNavigation.First) },
                            invitationsWritable,
                        )
                        if (invitations.error != null) UiAction(
                            "Retry",
                            { page.navigateInvitations(shownToken, InvitationNavigation.Retry) },
                            invitationsWritable,
                        )
                        if (invitations.next != null) UiAction(
                            "Check for more",
                            { page.navigateInvitations(shownToken, InvitationNavigation.More) },
                            invitationsWritable,
                        )
                    }
                    invitations.error?.let { UiProse(it, UiTextRole.Error) }
                    if (invitations.error == null && invitations.items.isEmpty()) {
                        val message = when {
                            invitations.unconfirmedIssue != null -> "The invitation list may be outdated; refresh to verify."
                            invitations.next != null -> "No invitations left on this page."
                            !first && unaccepted -> "No more unaccepted invitations."
                            !first -> "No more invitations."
                            unaccepted -> "No unaccepted invitations."
                            else -> "No invitations."
                        }
                        UiText(message, UiTextRole.Supporting)
                    }
                    invitations.items.forEach { invite ->
                        key(invite.inviteId) {
                            val expired = invite.expiresAt <= Clock.System.now()
                            val status = when {
                                invite.acceptedAt != null -> "Accepted by ${membersById.inviteAccountLabel(invite.acceptedUserId)}"
                                expired -> "Expired"
                                else -> "Pending"
                            }
                            renderer.Item(
                                "${invite.role} invitation ($status)",
                                "Created ${invite.createdAt} by ${membersById.inviteAccountLabel(invite.invitedBy)}\nExpires ${invite.expiresAt}", true,
                            ) {
                                if (invite.acceptedAt == null && !expired) {
                                    UiAction(
                                        "Revoke",
                                        { page.begin(state.token, MemberEdit.Revoke(invite)) },
                                        invitationsWritable,
                                        role = UiActionRole.Destructive,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun GovernancePage<TenantRoster, MemberEdit>.MemberDialog(
    state: GovernanceState<TenantRoster, MemberEdit>,
    root: SettingsRootRenderer, backendUrl: String?,
) {
    val draft = state.draft ?: return
    val title = when (draft) {
        is MemberEdit.Rename -> "Edit tenant name"
        is MemberEdit.Invite -> "Invite member"
        is MemberEdit.Link -> "One-time invitation"
        is MemberEdit.Revoke -> "Revoke invitation"
        is MemberEdit.Change -> if (draft.role == null) "Remove member" else "Change role"
        is MemberEdit.TransferOwnership -> "Transfer ownership"
    }
    // Keep the modal shell mounted across token changes; rekey only body content so stale controls dispose.
    root.Modal(SettingsModalFrame.Access, title, { dismiss(state.token) }) {
        key(state.token) {
            state.error?.let { UiProse(it, UiTextRole.Error) }
            MemberEditor(state, draft, root.fields.preferences, root.access, backendUrl)
        }
    }
}

@Composable
private fun GovernancePage<TenantRoster, MemberEdit>.MemberEditor(
    state: GovernanceState<TenantRoster, MemberEdit>, draft: MemberEdit, renderer: SettingsRenderer,
    access: AccessSettingsRenderer, backendUrl: String?,
) {
    val token = state.token
    when (draft) {
        is MemberEdit.Rename -> {
            val valid = draft.name.isNotBlank() && '\u0000' !in draft.name
            renderer.TextField(token, "Tenant name", draft.name, true, !state.busy, {
                if (valid) submit(token)
            }) { name -> edit(token) { MemberEdit.Rename(name) } }
            if (!valid) UiText("Enter a non-empty tenant name without NUL characters.", UiTextRole.Error)
            EditorActions(state, valid = valid)
        }
        is MemberEdit.Invite -> {
            if ((state.data?.invitations as? TenantInvitations.Settled)?.unconfirmedIssue != null) {
                UiProse(
                    "A previous invitation result was not confirmed. Refresh and check the list first; submitting here creates a new invitation.",
                    UiTextRole.Supporting,
                )
            }
            renderer.Choice(
                "invitation-role", "Role",
                listOf(TenantRole.Member, TenantRole.Admin).map { UiChoiceOption(it.name, it.name) },
                draft.role.name,
                { role -> edit(token) { (it as MemberEdit.Invite).copy(role = TenantRole.valueOf(role)) } },
                !state.busy, if (draft.role == TenantRole.Admin) "Admins can manage members, invitations, and shared resources." else null,
            )
            val valid = (draft.hours.toIntOrNull() ?: 0) > 0
            renderer.TextField(token, "Expires in hours", draft.hours, false, !state.busy, {}) { hours ->
                edit(token) { (it as MemberEdit.Invite).copy(hours = hours) }
            }
            if (!valid) UiText("Enter a positive whole number of hours.", UiTextRole.Error)
            EditorActions(state, "Create invitation", valid)
        }
        is MemberEdit.Link -> {
            val invite = draft.issued.invitation
            UiText("The ${invite.role} invitation expires ${invite.expiresAt}. Copy the link before closing.")
            val base = backendUrl?.trimEnd('/').orEmpty()
            if (base.isBlank()) UiText("Add your server address before sharing this path.", UiTextRole.Supporting)
            access.CopyableText(base + draft.issued.invitePath, if (base.isBlank()) "Copy path" else "Copy link")
            UiAction("Done", { dismiss(token) })
        }
        is MemberEdit.Revoke -> {
            UiText("Revoke the ${draft.invitation.role} invitation created ${draft.invitation.createdAt}?")
            EditorActions(state, "Revoke", destructive = true)
        }
        is MemberEdit.Change -> {
            val target = formatMemberLabel(draft.member)
            if (draft.role == null) {
                UiProse("Remove $target? This signals their active turns to stop and permanently deletes their account and personal data. If deletion cannot finish immediately, it may continue in the background after this request returns.")
                EditorActions(state, "Remove member", destructive = true)
            } else {
                UiText("Change $target from ${draft.member.role} to ${draft.role}?")
                EditorActions(state, "Change role")
            }
        }
        is MemberEdit.TransferOwnership -> {
            val target = formatMemberLabel(draft.member)
            UiProse("Transfer tenant ownership to $target? They will become the sole Owner and your role will change to Admin.")
            EditorActions(state, "Transfer ownership", destructive = true)
        }
    }
}
