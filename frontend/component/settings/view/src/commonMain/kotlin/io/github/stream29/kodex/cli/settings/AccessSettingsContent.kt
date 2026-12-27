package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.AccessSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.AccessSettingsState
import io.github.stream29.kodex.app.settings.contract.SettingsViewModel
import io.github.stream29.kodex.app.environmentsettings.EnvironmentSettingsRoute
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.frontend.component.widgets.components.formatPopupTimestamp
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.rpc.models.AccessDeviceRole
import io.github.stream29.kodex.rpc.models.AccessDeviceToken
import io.github.stream29.kodex.rpc.models.CreateAccessDeviceToken
import kotlinx.datetime.TimeZone
import kotlin.time.Clock
import kotlin.time.Instant

@Composable
internal fun DeviceTokens(
    viewModel: AccessSettingsViewModel,
    fields: SettingsRenderer,
    presentation: AccessPagePresentation,
    state: AccessSettingsState,
    environment: EnvironmentDescriptor?,
) {
    val enabled = !state.busy && !state.refreshing && presentation.dialog == null
    var showRevokedTokens by remember(presentation) { mutableStateOf(false) }
    val agent = presentation.role == AccessDeviceRole.Agent
    fields.SectionHeader(if (agent) "Daemon agent tokens" else "Personal access tokens") {
        if (agent) fields.AccessAction(if (state.refreshing) "Refreshing…" else "Refresh", viewModel::refresh, enabled)
        fields.AccessAction(
            label = if (agent) "Create agent token" else "Create personal token",
            onClick = { if (presentation.current()) presentation.dialog = AccessDialog.CreateToken() },
            enabled = enabled,
            role = UiActionRole.Secondary,
        )
    }
    state.tokenError?.messageFor(presentation.revokeKey)?.let { UiProse(it, UiTextRole.Error) }
    if (agent) {
        state.error?.let { UiProse(it, UiTextRole.Error) }
        if (state.refreshPending) UiText("Environment changed. Refresh the token list.", UiTextRole.Supporting)
    }
    val zone = TimeZone.currentSystemDefault()
    when (val tokens = state.tokens?.filter { token ->
        token.role == presentation.role && token.environmentId == presentation.environmentId?.value
    }) {
        null -> if (!state.refreshing) UiText("Device token metadata is unavailable.", UiTextRole.Supporting)
        else -> if (tokens.isEmpty()) UiText("No device tokens.", UiTextRole.Supporting) else {
            val now = Clock.System.now()
            val activeTokens = tokens.filter { it.revokedAt == null }
            val revokedTokens = tokens.filter { it.revokedAt != null }
            if (activeTokens.isEmpty()) {
                UiText("No active device tokens.", UiTextRole.Supporting)
            } else {
                activeTokens.forEach { token ->
                    key(token.id) {
                        DeviceTokenRow(
                            token = token,
                            now = now,
                            zone = zone,
                            environment = environment,
                            fields = fields,
                            enabled = enabled,
                            presentation = presentation,
                            onRevoke = { if (presentation.current()) viewModel.revokeToken(token.id, presentation.revokeKey) },
                        )
                    }
                }
            }
            if (revokedTokens.isNotEmpty()) {
                fields.AccessAction(
                    label = if (showRevokedTokens) {
                        "Hide revoked tokens (${revokedTokens.size})"
                    } else {
                        "Revoked tokens (${revokedTokens.size})"
                    },
                    onClick = { showRevokedTokens = !showRevokedTokens },
                    enabled = true,
                    role = UiActionRole.Normal,
                )
                if (showRevokedTokens) {
                    revokedTokens.forEach { token ->
                        key(token.id) {
                            DeviceTokenRow(
                                token = token,
                                now = now,
                                zone = zone,
                                environment = environment,
                                fields = fields,
                                enabled = enabled,
                                presentation = null,
                                onRevoke = null,
                            )
                        }
                    }
                }
            }
        }
    }
}

internal fun EnvironmentDescriptor.showsTokenHistoryFor(owner: ResourceOwner): Boolean =
    this.owner == owner && !readOnly && status == EnvironmentStatus.Revoked

@Composable
internal fun EnvironmentTokenHistory(
    viewModel: AccessSettingsViewModel, root: SettingsRootRenderer, state: AccessSettingsState,
    owner: ResourceOwner, environments: Map<String, EnvironmentDescriptor>,
) {
    val fields = root.access.fields
    var expanded by remember(state.mountKey) { mutableStateOf(false) }
    val agents = state.tokens.orEmpty().filter { it.role == AccessDeviceRole.Agent }
    val syncing = agents.count { it.environmentId !in environments }
    val history = agents.filter { environments[it.environmentId]?.showsTokenHistoryFor(owner) == true }
    state.error?.let { UiProse(it, UiTextRole.Error) }
    if (syncing > 0 || state.refreshPending || state.error != null || history.isNotEmpty() && expanded) {
        val message = when {
            syncing > 0 -> "$syncing agent token(s) are syncing with the environment list."
            state.refreshPending -> "Environment changed. Refresh the token list."
            state.refreshing -> "Refreshing token history…"
            else -> "Environment token history"
        }
        root.chrome.InfoStrip(message, false) {
            fields.AccessAction("Refresh", viewModel::refresh, !state.busy && !state.refreshing)
        }
    }
    if (history.isEmpty()) return
    fields.AccessAction(
        if (expanded) "Hide revoked environment tokens (${history.size})" else "Revoked environment tokens (${history.size})",
        onClick = { expanded = !expanded; if (expanded) viewModel.refresh() },
    )
    if (expanded) {
        val now = Clock.System.now()
        val zone = TimeZone.currentSystemDefault()
        for (token in history) key(token.id) {
            DeviceTokenRow(token, now, zone, environments[token.environmentId], fields, true, presentation = null, onRevoke = null)
        }
    }
}

@Composable
internal fun ProfileSecurity(
    viewModel: AccessSettingsViewModel, renderer: AccessSettingsRenderer, presentation: AccessPagePresentation, state: AccessSettingsState,
) {
    val fields = renderer.fields
    val enabled = !state.busy && !state.refreshing && presentation.dialog == null
    val zone = TimeZone.currentSystemDefault()
    fields.SectionHeader("Security") {
        fields.AccessAction(if (state.refreshing) "Refreshing…" else "Refresh", viewModel::refresh, enabled)
    }
    state.error?.let { UiProse(it, UiTextRole.Error) }
    fields.Item("Password", "Changing the password signs out all browsers. Device tokens and passkeys are not revoked.", enabled) {
        fields.AccessAction("Change password", { presentation.dialog = AccessDialog.Password() }, enabled)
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
                                ) { if (presentation.current()) viewModel.deletePasskey(passkey.id) }
                            }, enabled = enabled, role = UiActionRole.Destructive)
                        }
                    }
                }
            }
        }
        if (renderer.hasPasskeyRegistration) {
            fields.AccessAction("Register passkey", { presentation.dialog = AccessDialog.Passkey() }, enabled)
        } else {
            UiText("To register a passkey, sign in directly at the backend URL in a browser and open Settings > User > Profile > Security.",
                UiTextRole.Supporting)
            viewModel.backendUrl?.let { renderer.CopyableText(it, "Copy backend URL") }
        }
    }

    fields.Item("Browser sessions", null, enabled) {
        fields.AccessAction("Log out all browsers", onClick = {
            presentation.dialog = AccessDialog.Confirm(
                "Log out all browsers", "Sign out all browser sessions, including this one if connected directly?",
                "Log out all browsers",
            ) { if (presentation.current()) viewModel.logoutAllBrowsers() }
        }, enabled = enabled)
    }
}

@Composable
private fun DeviceTokenRow(
    token: AccessDeviceToken,
    now: Instant,
    zone: TimeZone,
    environment: EnvironmentDescriptor?,
    fields: SettingsRenderer,
    enabled: Boolean,
    presentation: AccessPagePresentation?,
    onRevoke: (() -> Unit)?,
) {
    fields.Item(
        label = safeLabel(token.label),
        supportingText = tokenDescription(token, now, zone, environment),
        enabled = enabled,
    ) {
        if (presentation != null && onRevoke != null && token.revokedAt == null) {
            fields.AccessAction("Revoke", onClick = {
                presentation.dialog = AccessDialog.Confirm(
                    "Revoke device token",
                    "Revoke “${safeLabel(token.label)}” and disconnect clients using it?",
                    "Revoke",
                    onRevoke,
                )
            }, enabled = enabled, role = UiActionRole.Destructive)
        }
    }
}

internal class AccessPagePresentation(
    private val settings: SettingsViewModel,
    private val caller: UserContext,
    private val mountKey: Any,
    private val nav: SettingsNavState,
    val scope: ResourceScope,
    val environmentId: EnvironmentId?,
) {
    val role = if (environmentId == null) AccessDeviceRole.Frontend else AccessDeviceRole.Agent
    val revokeKey = Any()
    var dialog by mutableStateOf<AccessDialog?>(null)
    private var mounted = true

    fun current(): Boolean {
        val identity = settings.identity.value
        if (!mounted || settings.navigation.value != nav || settings.access.state.value.mountKey !== mountKey ||
            caller != UserContext(identity.userId, identity.tenantId, identity.role)) return false
        if (environmentId == null) return nav.section == SettingsSectionId.Profile
        val page = settings.global.environmentSettings
        val state = page.state.value
        if (!state.canWrite || (state.route as? EnvironmentSettingsRoute.Detail)?.environmentId != environmentId) return false
        val owner = when (nav.scope) {
            SettingsScope.User -> ResourceOwner.User(identity.userId, identity.tenantId)
            SettingsScope.Tenant -> ResourceOwner.Tenant(identity.tenantId)
        }
        return page.allEnvironments.value.any {
            it.environmentId == environmentId && it.owner == owner && !it.readOnly && it.status != EnvironmentStatus.Revoked
        }
    }

    fun dismiss(expected: AccessDialog) {
        if (dialog !== expected) return
        if (expected is AccessDialog.CreateToken) settings.access.dismissTokenReveal(expected)
        dialog = null
    }

    fun dispose() {
        mounted = false
        dialog?.let(::dismiss)
    }
}

@Composable
public actual fun AccessSettingsRenderer.PasswordField(
    label: String,
    value: String,
    autoFocus: Boolean,
    readOnly: Boolean,
    isReadOnly: () -> Boolean,
    onChange: (String) -> Unit,
): Unit = RenderPasswordField(label, value, autoFocus, readOnly, isReadOnly, onChange)

@Composable
internal fun AccessDialogHost(
    viewModel: AccessSettingsViewModel,
    root: SettingsRootRenderer,
    presentation: AccessPagePresentation,
    environment: EnvironmentDescriptor?,
) {
    val renderer = root.access
    val fields = renderer.fields
    val dialog = presentation.dialog ?: return
    val dismiss = { presentation.dismiss(dialog) }
    val isCurrent = { presentation.dialog === dialog && presentation.current() }
    if (!isCurrent()) return
    when (dialog) {
        is AccessDialog.CreateToken -> {
            val issued = viewModel.tokenReveal.collectAsState().value
            if (issued == null) {
                CreateTokenModal(viewModel, presentation, dialog, root, fields, environment, dismiss)
            } else if (issued.requestKey === dialog && issued === viewModel.tokenReveal.value) {
                root.Modal(SettingsModalFrame.Access, "Device token created", dismiss) {
                    UiText("This token is shown only once. Copy it now and keep it private.", UiTextRole.Supporting)
                    renderer.CopyableText(issued.token, "Copy token")
                    if (presentation.role == AccessDeviceRole.Frontend) {
                        UiText("Run in a POSIX shell. The command contains the token; avoid saving it in shell history.", UiTextRole.Supporting)
                    }
                    if (viewModel.backendUrl == null) UiText("Replace <backend-url> with the backend URL before running.")
                    renderer.CopyableText(issued.command, "Copy command")
                    UiActions { fields.AccessAction("Done", dismiss, autoFocus = true, role = UiActionRole.Primary) }
                }
            }
        }
        is AccessDialog.Passkey -> root.Modal(SettingsModalFrame.Access, "Register passkey", {
            if (!viewModel.state.value.busy) dismiss()
        }) {
            val state by viewModel.state.collectAsState()
            var label by remember(dialog) { mutableStateOf("") }
            val enabled = !state.busy && !state.refreshing && renderer.hasPasskeyRegistration
            val submit: () -> Unit = {
                if (isCurrent() && enabled && validLabel(label.trim())) viewModel.registerPasskey(label, renderer::registerPasskey, dismiss)
            }
            fields.TextField(dialog, "Passkey label", label, true, enabled, submit) { label = it }
            state.error?.let { UiProse(it, UiTextRole.Error) }
            UiActions {
                fields.AccessAction("Cancel", { if (!viewModel.state.value.busy) dismiss() }, !state.busy)
                fields.AccessAction("Register", submit, enabled && validLabel(label.trim()), role = UiActionRole.Primary)
            }
        }
        is AccessDialog.Password -> root.Modal(SettingsModalFrame.Access, "Change password", {
            if (!viewModel.state.value.busy) dismiss()
        }) {
            val state by viewModel.state.collectAsState()
            var current by remember { mutableStateOf("") }
            var replacement by remember { mutableStateOf("") }
            var confirmation by remember { mutableStateOf("") }
            var error by remember { mutableStateOf<String?>(null) }
            val isReadOnly = { viewModel.state.value.busy }
            renderer.PasswordField(
                "Current password", current, autoFocus = true, readOnly = state.busy, isReadOnly = isReadOnly,
            ) { current = it }
            renderer.PasswordField(
                "New password", replacement, readOnly = state.busy, isReadOnly = isReadOnly,
            ) { replacement = it }
            renderer.PasswordField(
                "Confirm new password", confirmation, readOnly = state.busy, isReadOnly = isReadOnly,
            ) { confirmation = it }
            if (confirmation.isNotEmpty() && replacement != confirmation) {
                UiText("The new passwords do not match.", UiTextRole.Error)
            }
            error?.let { UiProse(it, UiTextRole.Error) }
            UiActions {
                fields.AccessAction("Cancel", { if (!viewModel.state.value.busy) dismiss() }, enabled = !state.busy)
                fields.AccessAction(if (state.busy) "Changing password…" else "Change password", onClick = {
                    if (isCurrent() && !viewModel.state.value.busy && !viewModel.state.value.refreshing) {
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
        is AccessDialog.Confirm -> {
            var accepted = false
            root.DestructiveConfirm(fields, dialog.title, dialog.message, dialog.confirmLabel, {
                accepted = isCurrent()
                dismiss()
            }, { if (accepted) dialog.confirm() })
        }
    }
}

@Composable
private fun CreateTokenModal(
    viewModel: AccessSettingsViewModel,
    presentation: AccessPagePresentation,
    dialog: AccessDialog.CreateToken,
    root: SettingsRootRenderer,
    fields: SettingsRenderer,
    environment: EnvironmentDescriptor?,
    onDismiss: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val role = presentation.role
    var label by remember { mutableStateOf("") }
    var expires by remember { mutableStateOf("") }

    val editable = !state.busy && !state.refreshing
    val dismiss = { if (!viewModel.state.value.busy && viewModel.tokenReveal.value == null) onDismiss() }
    val days = expires.trim().toIntOrNull()
    val validExpiry = expires.isBlank() || (days != null && days in 1..3650)
    val valid = validLabel(label.trim()) && validExpiry && environment?.environmentId == presentation.environmentId
    val submit: () -> Unit = {
        if (editable && valid) {
            viewModel.createToken(
                CreateAccessDeviceToken(
                    label = label.trim(),
                    role = role,
                    environmentId = presentation.environmentId?.value,
                    scope = presentation.scope.takeIf { role == AccessDeviceRole.Agent },
                    expiresInDays = days,
                ),
                requestKey = dialog,
                isCurrent = { presentation.dialog === dialog && presentation.current() },
            )
        }
    }

    root.Modal(
        kind = SettingsModalFrame.Access,
        title = "Create device token",
        onDismiss = dismiss,
        footer = {
            UiActions {
                fields.AccessAction("Cancel", dismiss, enabled = !state.busy)
                fields.AccessAction(
                    label = if (state.busy) "Creating…" else "Create token",
                    onClick = submit,
                    enabled = editable && valid,
                    role = UiActionRole.Primary,
                )
            }
        },
    ) {
        fields.TextField(
            token = "modal-device-label",
            label = "Device label",
            value = label,
            autoFocus = true,
            enabled = editable,
            onSubmit = submit,
            onChange = { label = it },
        )
        if (environment != null) UiText("Environment: ${environment.settingsDisplayLabel()}")
        fields.TextField(
            token = "modal-expiry-days",
            label = "Expires in days (optional)",
            value = expires,
            autoFocus = false,
            enabled = editable,
            onSubmit = submit,
            onChange = { expires = it },
        )
        if (!validExpiry) UiText("Enter a lifetime between 1 and 3650 days.", UiTextRole.Error)
        state.tokenError?.messageFor(dialog)?.let { UiProse(it, UiTextRole.Error) }
    }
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
    class CreateToken : AccessDialog
    class Password : AccessDialog
    class Passkey : AccessDialog
    class Confirm(val title: String, val message: String, val confirmLabel: String, val confirm: () -> Unit) : AccessDialog
}

private fun validLabel(label: String): Boolean = label.length in 1..128 && label.none(Char::isISOControl)
private fun safeLabel(label: String): String = label.map { if (it.isISOControl()) '\uFFFD' else it }.joinToString("")

private fun tokenDescription(
    token: AccessDeviceToken,
    now: Instant,
    zone: TimeZone,
    resolvedEnvironment: EnvironmentDescriptor?,
): String = buildString {
    append(if (token.role == AccessDeviceRole.Agent) "agent" else "frontend")
    token.environmentId?.let { id ->
        val display = resolvedEnvironment?.settingsDisplayLabel() ?: safeLabel(id)
        append("; Environment ").append(display)
    }
    append("; Created ").append(formatPopupTimestamp(token.createdAt, zone))
    val revoked = token.revokedAt
    val expires = token.expiresAt
    if (expires == null) append("; No expiry")
    else append(if (expires <= now) "; Expired " else "; Expires ").append(formatPopupTimestamp(expires, zone))
    if (revoked != null) append("; Revoked ").append(formatPopupTimestamp(revoked, zone))
}
