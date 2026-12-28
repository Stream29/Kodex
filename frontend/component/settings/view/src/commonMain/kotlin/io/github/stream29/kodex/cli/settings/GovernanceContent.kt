package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.rpc.models.TenantMemberInfo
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

private fun TenantRoster?.memberLabel(userId: UserId): String =
    this?.members?.firstOrNull { it.userId == userId }?.let(::formatMemberLabel)
        ?: UnavailableAccountLabel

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
    page: GovernancePage<TenantRoster, MemberEdit>, state: GovernanceState<TenantRoster, MemberEdit>,
    identity: SettingsIdentity, root: SettingsRootRenderer,
) {
    val renderer = root.fields.preferences
    GovernanceBody(state) {
        val manager = identity.role.canManageTenant
        val owner = identity.role == TenantRole.Owner
        val roster = state.data
        val writable = manager && roster != null && !state.busy && state.draft == null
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
                UiAction("Refresh", page::refresh, !state.busy)
                if (manager) UiAction("Invite member", { page.begin(state.token, MemberEdit.Invite()) }, writable, role = UiActionRole.Primary)
            }
        }
        if (roster == null) return@GovernanceBody
        val membersById = remember(roster.members) { roster.members.associateBy { it.userId } }
        val manageableRoles = listOf(TenantRole.Admin, TenantRole.Member)
        roster.members.forEach { member ->
            key(member.userId) {
                val self = member.userId == identity.userId
                val display = member.displayName.trim()
                val username = member.username.trim()
                val title = display.ifEmpty { username.ifEmpty { UnavailableAccountLabel } }
                val supporting = username.takeIf { it.isNotEmpty() && display.isNotEmpty() }
                renderer.Item(if (self) "$title (you)" else title, supporting, true) {
                    if (manager && !self && member.role != TenantRole.Owner) {
                        renderer.ActionMenu(
                            menuKey = "member:${member.userId}", label = member.role.name,
                            options = manageableRoles.map { role ->
                                UiChoiceOption(role.name, role.name, role != member.role)
                            },
                            onSelect = { page.begin(state.token, MemberEdit.Change(member, TenantRole.valueOf(it))) },
                            enabled = writable, role = UiActionRole.Secondary,
                        )
                        if (owner) {
                            UiAction("Transfer ownership", { page.begin(state.token, MemberEdit.TransferOwnership(member)) },
                                writable, role = UiActionRole.Secondary)
                        }
                        UiAction("Remove", { page.begin(state.token, MemberEdit.Change(member, null)) },
                            writable, role = UiActionRole.Destructive)
                    } else UiText(member.role.name, UiTextRole.Supporting)
                }
            }
        }
        if (manager) renderer.Section("Invitations") {
            roster.invitationError?.let { UiProse(it, UiTextRole.Error) }
            if (roster.invitationError == null && roster.invitations.isEmpty()) UiText("No invitations.", UiTextRole.Supporting)
            roster.invitations.forEach { invite ->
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
                            UiAction("Revoke", { page.begin(state.token, MemberEdit.Revoke(invite)) }, writable, role = UiActionRole.Destructive)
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
    EditorModal(root, state, title) { MemberEditor(state, draft, root.fields.preferences, root.access, backendUrl) }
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
            val target = state.data.memberLabel(draft.member.userId)
            if (draft.role == null) {
                UiProse("Remove $target? This stops their active turns and permanently deletes their account and personal data.")
                EditorActions(state, "Remove member", destructive = true)
            } else {
                UiText("Change $target from ${draft.member.role} to ${draft.role}?")
                EditorActions(state, "Change role")
            }
        }
        is MemberEdit.TransferOwnership -> {
            val target = state.data.memberLabel(draft.member.userId)
            UiProse("Transfer tenant ownership to $target? They will become the sole Owner and your role will change to Admin.")
            EditorActions(state, "Transfer ownership", destructive = true)
        }
    }
}
