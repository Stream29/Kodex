package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.AccessSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.AccessTokenReveal
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.rpc.models.AccessDeviceRole
import io.github.stream29.kodex.rpc.models.AccessDeviceToken
import io.github.stream29.kodex.rpc.models.CreateAccessDeviceToken
import kotlinx.datetime.TimeZone
import kotlin.time.Clock
import kotlin.time.Instant

@Composable
internal fun AccessSettingsContent(
    viewModel: AccessSettingsViewModel,
    renderer: AccessSettingsRenderer,
    presentation: AccessPagePresentation,
    revealingToken: Boolean,
) {
    val state by viewModel.state.collectAsState()
    val enabled = !state.busy && !state.refreshing && !revealingToken
    val fields = renderer.fields
    var passkeyLabel by remember(viewModel) { mutableStateOf("") }

    state.error?.let { UiProse(it, UiTextRole.Error) }
    fields.AccessAction(
        if (state.refreshing) "Refreshing access metadata…" else "Refresh access metadata",
        viewModel::refresh,
        enabled = enabled,
    )
    val zone = TimeZone.currentSystemDefault()

    fields.Section("Device tokens") {
        when (val tokens = state.tokens) {
            null -> if (!state.refreshing) UiText("Device token metadata is unavailable.", UiTextRole.Supporting)
            else -> if (tokens.isEmpty()) UiText("No device tokens.", UiTextRole.Supporting) else {
                val now = Clock.System.now()
                tokens.forEach { token ->
                    key(token.id) {
                        fields.Item(safeLabel(token.label), tokenDescription(token, now, zone), enabled) {
                            if (token.revokedAt == null) {
                                fields.AccessAction("Revoke", onClick = {
                                    presentation.dialog = AccessDialog.Confirm(
                                        "Revoke device token",
                                        "Revoke “${safeLabel(token.label)}” and disconnect clients using it?",
                                        "Revoke",
                                    ) { viewModel.revokeToken(token.id) }
                                }, enabled = enabled)
                            }
                        }
                    }
                }
            }
        }
        CreateTokenFields(fields, enabled, viewModel::createToken)
    }

    fields.Section("Passkeys") {
        when (val passkeys = state.passkeys) {
            null -> if (!state.refreshing) UiText("Passkey metadata is unavailable.", UiTextRole.Supporting)
            else -> if (passkeys.isEmpty()) UiText("No passkeys.", UiTextRole.Supporting) else {
                passkeys.forEach { passkey ->
                    key(passkey.id) {
                        fields.Item(
                            safeLabel(passkey.label),
                            "Created ${formatPopupTimestamp(passkey.createdAt, zone)}; last used " +
                                (passkey.lastUsedAt?.let { formatPopupTimestamp(it, zone) } ?: "never"),
                            enabled,
                        ) {
                            fields.AccessAction("Delete", onClick = {
                                presentation.dialog = AccessDialog.Confirm(
                                    "Delete passkey", "Delete “${safeLabel(passkey.label)}”?", "Delete",
                                ) { viewModel.deletePasskey(passkey.id) }
                            }, enabled = enabled)
                        }
                    }
                }
            }
        }
        if (renderer.hasPasskeyRegistration) {
            fields.TextField(viewModel, "Passkey label", passkeyLabel, autoFocus = false, onChange = { passkeyLabel = it })
            fields.AccessAction("Register passkey", onClick = {
                viewModel.registerPasskey(passkeyLabel, renderer::registerPasskey)
            }, enabled = enabled && validLabel(passkeyLabel.trim()))
        } else {
            UiText("To register a passkey, sign in directly at the backend URL in a browser and open Access / Security.",
                UiTextRole.Supporting)
            viewModel.backendUrl?.let { renderer.CopyableText(it, "Copy backend URL") }
        }
    }

    fields.Section("Password and browser sessions") {
        UiText("Changing the password signs out all browsers. Device tokens and passkeys are not revoked.",
            UiTextRole.Supporting)
        fields.AccessAction("Change password", onClick = { presentation.dialog = AccessDialog.Password }, enabled = enabled)
        fields.AccessAction("Log out all browsers", onClick = {
            presentation.dialog = AccessDialog.Confirm(
                "Log out all browsers", "Sign out all browser sessions, including this one if connected directly?",
                "Log out all browsers", viewModel::logoutAllBrowsers,
            )
        }, enabled = enabled)
    }

}

internal class AccessPagePresentation {
    var dialog by mutableStateOf<AccessDialog?>(null)
}

@Composable
internal fun LocalClientSignOutContent(fields: SettingsRenderer, presentation: AccessPagePresentation) {
    val action = LocalClientSignOutAction.current ?: return
    val state = action.state?.collectAsState()?.value
    fields.Section("Local sign-in") {
        UiProse(action.notice, UiTextRole.Supporting)
        state?.error?.let { UiProse(it, UiTextRole.Error) }
        action.confirm?.let { confirm ->
            fields.AccessAction(if (state?.pending == true) "Signing out…" else "Sign out", onClick = {
                presentation.dialog = AccessDialog.Confirm(
                    "Sign out of this device?",
                    "This ends the current TUI workspace and clears its saved local login. " +
                        "The CLI also needs to sign in again when using this configuration. " +
                        "The daemon, running tasks, other clients, and server access are not affected.",
                    "Sign out",
                    confirm,
                )
            }, enabled = state?.pending != true)
        }
    }
}

@Composable
internal fun AccessDialogHost(
    viewModel: AccessSettingsViewModel?,
    root: SettingsRootRenderer,
    presentation: AccessPagePresentation,
    reveal: AccessTokenReveal?,
) {
    val renderer = root.access
    val fields = renderer.fields
    val dismiss = { presentation.dialog = null }
    when (val dialog = presentation.dialog) {
        null -> Unit
        AccessDialog.Password -> if (viewModel != null) root.Modal(SettingsModalFrame.Access, "Change password", {
            if (!viewModel.state.value.busy) dismiss()
        }) {
            val state by viewModel.state.collectAsState()
            var current by remember { mutableStateOf("") }
            var replacement by remember { mutableStateOf("") }
            var confirmation by remember { mutableStateOf("") }
            var error by remember { mutableStateOf<String?>(null) }
            renderer.PasswordField("Current password", current, autoFocus = true, readOnly = state.busy) { current = it }
            renderer.PasswordField("New password", replacement, readOnly = state.busy) { replacement = it }
            renderer.PasswordField("Confirm new password", confirmation, readOnly = state.busy) { confirmation = it }
            if (confirmation.isNotEmpty() && replacement != confirmation) {
                UiText("The new passwords do not match.", UiTextRole.Error)
            }
            error?.let { UiProse(it, UiTextRole.Error) }
            UiActions {
                fields.AccessAction("Cancel", { if (!viewModel.state.value.busy) dismiss() }, enabled = !state.busy)
                fields.AccessAction(if (state.busy) "Changing password…" else "Change password", onClick = {
                    if (!viewModel.state.value.busy && !viewModel.state.value.refreshing) {
                        error = null
                        viewModel.changePassword(current, replacement) { failure ->
                            if (failure == null) {
                                current = ""
                                replacement = ""
                                confirmation = ""
                                dismiss()
                            } else error = failure
                        }
                    }
                }, enabled = !state.busy && !state.refreshing && current.isNotEmpty() &&
                    replacement.isNotEmpty() && replacement == confirmation,
                    role = UiActionRole.Primary)
            }
        }
        is AccessDialog.Confirm -> root.Modal(SettingsModalFrame.Access, dialog.title, dismiss) {
            UiText(dialog.message)
            UiActions {
                fields.AccessAction("Cancel", dismiss, autoFocus = true)
                fields.AccessAction(dialog.confirmLabel, onClick = {
                    dismiss()
                    dialog.confirm()
                }, role = UiActionRole.Destructive)
            }
        }
    }
    if (viewModel != null) reveal?.let { issued ->
        val close = viewModel::dismissTokenReveal
        root.Modal(SettingsModalFrame.Access, "Device token created", close) {
            UiText("This token is shown only once. Copy it now and keep it private.", UiTextRole.Supporting)
            renderer.CopyableText(issued.token, "Copy token")
            UiText("Run in a POSIX shell. The command contains the token; avoid saving it in shell history.",
                UiTextRole.Supporting)
            if (viewModel.backendUrl == null) UiText("Replace <backend-url> with the backend URL before running.")
            renderer.CopyableText(issued.command, "Copy command")
            UiActions { fields.AccessAction("Done", close, autoFocus = true, role = UiActionRole.Primary) }
        }
    }
}

@Composable
private fun CreateTokenFields(
    fields: SettingsRenderer,
    enabled: Boolean,
    create: (CreateAccessDeviceToken, () -> Unit) -> Unit,
) {
    var label by remember { mutableStateOf("") }
    var role by remember { mutableStateOf(AccessDeviceRole.Frontend) }
    var environmentId by remember { mutableStateOf("") }
    var expires by remember { mutableStateOf("") }
    val days = expires.trim().toIntOrNull()
    val validExpiry = expires.isBlank() || (days != null && days in 1..3650)
    val valid = validLabel(label.trim()) && validExpiry &&
        (role == AccessDeviceRole.Frontend || validLabel(environmentId.trim()))
    UiText("Create device token", UiTextRole.Title)
    fields.TextField("device-label", "Device label", label, autoFocus = false, onChange = { label = it })
    fields.Choice(
        "DeviceTokenRole", "Role",
        listOf(UiChoiceOption(AccessDeviceRole.Frontend.name, "Frontend (CLI, TUI, App or Web)"),
            UiChoiceOption(AccessDeviceRole.Agent.name, "Agent (execution daemon)")),
        role.name, onSelect = { role = AccessDeviceRole.valueOf(it) }, enabled = enabled, supportingText = null,
    )
    if (role == AccessDeviceRole.Agent) {
        fields.TextField("environment-id", "Environment ID", environmentId, autoFocus = false,
            onChange = { environmentId = it })
    }
    fields.TextField("expiry-days", "Expires in days (optional)", expires, autoFocus = false, onChange = { expires = it })
    if (!validExpiry) UiText("Enter a lifetime between 1 and 3650 days.", UiTextRole.Error)
    fields.AccessAction("Create token", onClick = {
        create(CreateAccessDeviceToken(label.trim(), role,
            environmentId.trim().takeIf { role == AccessDeviceRole.Agent }, days)) {
            label = ""
            role = AccessDeviceRole.Frontend
            environmentId = ""
            expires = ""
        }
    }, enabled = enabled && valid, role = UiActionRole.Primary)
}

@Composable
private fun SettingsRenderer.AccessAction(
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    autoFocus: Boolean = false,
    role: UiActionRole = UiActionRole.Normal,
) = Action(label, onClick, enabled, autoFocus, role)

internal sealed interface AccessDialog {
    data object Password : AccessDialog
    class Confirm(val title: String, val message: String, val confirmLabel: String, val confirm: () -> Unit) : AccessDialog
}

private fun validLabel(label: String): Boolean = label.length in 1..128 && label.none(Char::isISOControl)
private fun safeLabel(label: String): String = label.map { if (it.isISOControl()) '�' else it }.joinToString("")

private fun tokenDescription(token: AccessDeviceToken, now: Instant, zone: TimeZone): String = buildString {
    append(if (token.role == AccessDeviceRole.Agent) "agent" else "frontend")
    token.environmentId?.let { append("; Environment ").append(safeLabel(it)) }
    append("; Created ").append(formatPopupTimestamp(token.createdAt, zone))
    val revoked = token.revokedAt
    val expires = token.expiresAt
    if (expires == null) append("; No expiry")
    else append(if (expires <= now) "; Expired " else "; Expires ").append(formatPopupTimestamp(expires, zone))
    if (revoked != null) append("; Revoked ").append(formatPopupTimestamp(revoked, zone))
}
