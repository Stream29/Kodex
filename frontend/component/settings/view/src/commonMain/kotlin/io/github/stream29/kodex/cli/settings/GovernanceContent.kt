package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.rpc.models.preservesLastOwner
import kotlin.time.Clock

@Composable
internal fun <T, D> GovernancePage<T, D>.Mounted(
    identity: SettingsIdentity,
    content: @Composable (GovernanceState<T, D>) -> Unit,
) {
    key(this, identity.userId, identity.tenantId, identity.role) {
        DisposableEffect(Unit) {
            show(identity)
            onDispose { hide() }
        }
        // Do not seed a new composition with the previous mount's draft or one-time link.
        val current by state.collectAsState(initial = GovernanceState<T, D>())
        UiColumn {
            current.error?.let { UiProse(it, UiTextRole.Error) }
            if (current.busy && current.draft == null) UiText("Loading…", UiTextRole.Supporting)
            content(current)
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
public actual fun ProfileIdentityContent(
    viewModel: GovernanceViewModel,
    identity: SettingsIdentity,
    renderer: SettingsRenderer,
) {
    val page = viewModel.profile
    page.Mounted(identity) { state ->
        val draft = state.draft
        if (draft == null) {
            renderer.Item(
                identity.displayName.ifBlank { identity.userId.value },
                "User ID: ${identity.userId}\n${identity.tenantName} (${identity.role})", true,
            ) {
                UiAction("Edit name", { page.begin(state.token, identity.displayName) }, enabled = state.data != null)
            }
        } else {
            renderer.TextField(state.token, "Display name", draft, true, !state.busy, { page.submit(state.token) }) { name ->
                page.edit(state.token) { name }
            }
            page.EditorActions(state)
        }
    }
}

@Composable
public actual fun TenantMembersContent(
    viewModel: GovernanceViewModel,
    identity: SettingsIdentity,
    renderer: SettingsRenderer,
    access: AccessSettingsRenderer,
    backendUrl: String?,
) {
    val page = viewModel.members
    page.Mounted(identity) { state ->
        val owner = identity.role == TenantRole.Owner
        val draft = state.draft
        if (draft != null && owner) {
            key(state.token) { page.MemberEditor(state, draft, renderer, access, backendUrl) }
            return@Mounted
        }
        val roster = state.data
        val writable = owner && roster != null && !state.busy
        renderer.SectionHeader(identity.tenantName) {
            if (owner) UiAction("Edit name", { page.begin(state.token, MemberEdit.Rename(identity.tenantName)) }, writable)
        }
        access.CopyableText(identity.tenantId.value, "Copy tenant ID")
        if (!owner) UiText("Read-only. Only owners can manage members.", UiTextRole.Supporting)
        renderer.SectionHeader(roster?.let { "Members (${it.members.size})" } ?: "Members") {
            UiActions {
                UiAction("Refresh", page::refresh, !state.busy)
                if (owner) UiAction("Invite member", { page.begin(state.token, MemberEdit.Invite()) }, writable, role = UiActionRole.Primary)
            }
        }
        if (roster == null) return@Mounted
        val owners = roster.members.count { it.role == TenantRole.Owner }
        roster.members.forEach { member ->
            key(member.userId) {
                val self = member.userId == identity.userId
                val name = member.displayName.ifBlank { member.userId.value }
                renderer.Item(if (self) "$name (you)" else name, member.userId.value, true) {
                    if (owner && !self) {
                        val next = if (member.role == TenantRole.Owner) TenantRole.Member else TenantRole.Owner
                        renderer.ActionMenu(
                            menuKey = "member:${member.userId}", label = member.role.name,
                            options = listOf(
                                UiChoiceOption("role", "Make $next", preservesLastOwner(owners, member.role, next)),
                                UiChoiceOption("remove", "Remove member", preservesLastOwner(owners, member.role, null)),
                            ),
                            onSelect = { action ->
                                when (action) {
                                    "role" -> page.begin(state.token, MemberEdit.Change(member, next))
                                    "remove" -> page.begin(state.token, MemberEdit.Change(member, null))
                                }
                            },
                            enabled = writable, role = UiActionRole.Secondary,
                        )
                    } else UiText(member.role.name, UiTextRole.Supporting)
                }
            }
        }
        if (owner) renderer.Section("Invitations") {
            roster.invitationError?.let { UiProse(it, UiTextRole.Error) }
            if (roster.invitationError == null && roster.invitations.isEmpty()) UiText("No invitations.", UiTextRole.Supporting)
            roster.invitations.forEach { invite ->
                key(invite.inviteId) {
                    val expired = invite.expiresAt <= Clock.System.now()
                    val status = when {
                        invite.acceptedAt != null -> "Accepted${invite.acceptedUserId?.let { " by $it" }.orEmpty()}"
                        expired -> "Expired"
                        else -> "Pending"
                    }
                    renderer.Item(
                        "${invite.role} invitation ($status)",
                        "Created ${invite.createdAt}${invite.invitedBy?.let { " by $it" }.orEmpty()}\nExpires ${invite.expiresAt}", true,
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
private fun GovernancePage<TenantRoster, MemberEdit>.MemberEditor(
    state: GovernanceState<TenantRoster, MemberEdit>,
    draft: MemberEdit,
    renderer: SettingsRenderer,
    access: AccessSettingsRenderer,
    backendUrl: String?,
) {
    val token = state.token
    when (draft) {
        is MemberEdit.Rename -> {
            renderer.TextField(token, "Tenant name", draft.name, true, !state.busy, {
                if (draft.name.isNotBlank()) submit(token)
            }) { name -> edit(token) { MemberEdit.Rename(name) } }
            EditorActions(state, valid = draft.name.isNotBlank())
        }
        is MemberEdit.Invite -> renderer.Section("Invite member") {
            renderer.Choice(
                "invitation-role", "Role", TenantRole.entries.map { UiChoiceOption(it.name, it.name) }, draft.role.name,
                { role -> edit(token) { (it as MemberEdit.Invite).copy(role = TenantRole.valueOf(role)) } },
                !state.busy, if (draft.role == TenantRole.Owner) "Owners can manage members and shared resources." else null,
            )
            val valid = (draft.hours.toIntOrNull() ?: 0) > 0
            renderer.TextField(token, "Expires in hours", draft.hours, false, !state.busy, {}) { hours ->
                edit(token) { (it as MemberEdit.Invite).copy(hours = hours) }
            }
            if (!valid) UiText("Enter a positive whole number of hours.", UiTextRole.Error)
            EditorActions(state, "Create invitation", valid)
        }
        is MemberEdit.Link -> renderer.Section("One-time invitation") {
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
            val id = draft.member.userId
            if (draft.role == null) {
                UiProse("Remove $id? This stops their active turns and permanently deletes their account and personal data.")
                EditorActions(state, "Remove member", destructive = true)
            } else {
                UiText("Change $id from ${draft.member.role} to ${draft.role}?")
                EditorActions(state, "Change role")
            }
        }
    }
}
