package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.AccessSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.AccessTokenReveal
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.cli.components.formatPopupTimestamp
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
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
    allEnvironments: List<EnvironmentDescriptor>,
) {
    val state by viewModel.state.collectAsState()
    val enabled = !state.busy && !state.refreshing && !revealingToken
    val fields = renderer.fields
    var passkeyLabel by remember(viewModel) { mutableStateOf("") }
    var passkeyDraftRevision by remember(viewModel) { mutableLongStateOf(0L) }
    var showRevokedTokens by remember(viewModel) { mutableStateOf(false) }
    // Read-only raw environment index INCLUDING Revoked entries so historical tokens retain readable names.
    val environmentIndex = remember(allEnvironments) {
        allEnvironments.associateBy { it.environmentId.value }
    }

    fields.SectionHeader("Server access") {
        fields.AccessAction(
            label = if (state.refreshing) "Refreshing…" else "Refresh",
            onClick = viewModel::refresh,
            enabled = enabled,
            role = UiActionRole.Secondary,
        )
    }
    state.error?.let { UiProse(it, UiTextRole.Error) }
    val zone = TimeZone.currentSystemDefault()

    fields.SectionHeader("Device tokens") {
        fields.AccessAction(
            label = "+ Create token",
            onClick = { presentation.dialog = AccessDialog.CreateToken },
            enabled = enabled,
            role = UiActionRole.Secondary,
        )
    }
    when (val tokens = state.tokens) {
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
                            environmentIndex = environmentIndex,
                            fields = fields,
                            enabled = enabled,
                            presentation = presentation,
                            onRevoke = { viewModel.revokeToken(token.id) },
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
                                environmentIndex = environmentIndex,
                                fields = fields,
                                enabled = enabled,
                                presentation = presentation,
                                onRevoke = null,
                            )
                        }
                    }
                }
            }
        }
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
                            }, enabled = enabled, role = UiActionRole.Destructive)
                        }
                    }
                }
            }
        }
        if (renderer.hasPasskeyRegistration) {
            val submitPasskey: () -> Unit = {
                if (enabled && validLabel(passkeyLabel.trim())) {
                    val submittedRevision = passkeyDraftRevision
                    viewModel.registerPasskey(passkeyLabel, renderer::registerPasskey) {
                        if (passkeyDraftRevision == submittedRevision) {
                            passkeyDraftRevision++
                            passkeyLabel = ""
                        }
                    }
                }
            }
            fields.TextField(
                token = viewModel,
                label = "Passkey label",
                value = passkeyLabel,
                autoFocus = false,
                enabled = enabled,
                onSubmit = submitPasskey,
                onChange = {
                    passkeyDraftRevision++
                    passkeyLabel = it
                },
            )
            fields.AccessAction("Register passkey", onClick = submitPasskey, enabled = enabled && validLabel(passkeyLabel.trim()))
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

@Composable
private fun DeviceTokenRow(
    token: AccessDeviceToken,
    now: Instant,
    zone: TimeZone,
    environmentIndex: Map<String, EnvironmentDescriptor>,
    fields: SettingsRenderer,
    enabled: Boolean,
    presentation: AccessPagePresentation,
    onRevoke: (() -> Unit)?,
) {
    val envId = token.environmentId
    val resolvedEnv = envId?.let(environmentIndex::get)
    fields.Item(
        label = safeLabel(token.label),
        supportingText = tokenDescription(token, now, zone, resolvedEnv),
        enabled = enabled,
    ) {
        if (envId != null && resolvedEnv == null) {
            fields.AccessAction(
                label = "Env ID",
                onClick = {
                    presentation.dialog = AccessDialog.InspectEnvironmentId(
                        tokenLabel = safeLabel(token.label),
                        environmentId = envId,
                    )
                },
                enabled = true,
                role = UiActionRole.Normal,
            )
        }
        if (onRevoke != null && token.revokedAt == null) {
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
    viewModel: AccessSettingsViewModel?,
    root: SettingsRootRenderer,
    presentation: AccessPagePresentation,
    reveal: AccessTokenReveal?,
    allEnvironments: List<EnvironmentDescriptor>,
) {
    val renderer = root.access
    val fields = renderer.fields
    val dismiss = { presentation.dialog = null }
    when (val dialog = presentation.dialog) {
        null -> Unit
        AccessDialog.CreateToken -> if (viewModel != null) {
            CreateTokenModal(
                viewModel = viewModel,
                root = root,
                fields = fields,
                allEnvironments = allEnvironments,
                onDismiss = dismiss,
            )
        }
        is AccessDialog.InspectEnvironmentId -> root.Modal(
            SettingsModalFrame.Access,
            "Token environment ID",
            dismiss,
        ) {
            UiText("Token: ${dialog.tokenLabel}", UiTextRole.Supporting)
            UiText("This environment is no longer in the registered inventory.", UiTextRole.Supporting)
            renderer.CopyableText(dialog.environmentId, "Copy environment ID")
            UiActions {
                fields.AccessAction("Close", dismiss, autoFocus = true, role = UiActionRole.Primary)
            }
        }
        AccessDialog.Password -> if (viewModel != null) root.Modal(SettingsModalFrame.Access, "Change password", {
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
private fun CreateTokenModal(
    viewModel: AccessSettingsViewModel,
    root: SettingsRootRenderer,
    fields: SettingsRenderer,
    allEnvironments: List<EnvironmentDescriptor>,
    onDismiss: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val selectableEnvironments = remember(allEnvironments) {
        allEnvironments
            .filter { it.status != EnvironmentStatus.Revoked }
            .sortedWith(
                compareBy<EnvironmentDescriptor>(
                    { it.status != EnvironmentStatus.Online },
                    { it.displayName.lowercase() },
                    { it.environmentId.value },
                ),
            )
    }
    var label by remember { mutableStateOf("") }
    var role by remember { mutableStateOf(AccessDeviceRole.Frontend) }
    var selectedEnvironmentKey by remember {
        mutableStateOf(selectableEnvironments.firstOrNull()?.environmentId?.value ?: CustomEnvironmentOptionKey)
    }
    var customEnvironmentId by remember { mutableStateOf("") }
    var expires by remember { mutableStateOf("") }
    var submitted by remember { mutableStateOf(false) }

    LaunchedEffect(selectableEnvironments) {
        if (selectedEnvironmentKey != CustomEnvironmentOptionKey &&
            selectableEnvironments.none { it.environmentId.value == selectedEnvironmentKey }
        ) {
            selectedEnvironmentKey = selectableEnvironments.firstOrNull()?.environmentId?.value ?: CustomEnvironmentOptionKey
        }
    }

    val editable = !state.busy && !state.refreshing
    val dismiss = { if (!state.busy) onDismiss() }
    val days = expires.trim().toIntOrNull()
    val validExpiry = expires.isBlank() || (days != null && days in 1..3650)
    val resolvedEnvironmentId = if (selectedEnvironmentKey == CustomEnvironmentOptionKey) {
        customEnvironmentId.trim()
    } else {
        selectedEnvironmentKey
    }
    val valid = validLabel(label.trim()) && validExpiry &&
        (role == AccessDeviceRole.Frontend || validLabel(resolvedEnvironmentId))
    val submit: () -> Unit = {
        if (editable && valid) {
            submitted = true
            viewModel.createToken(
                CreateAccessDeviceToken(
                    label = label.trim(),
                    role = role,
                    environmentId = resolvedEnvironmentId.takeIf { role == AccessDeviceRole.Agent },
                    expiresInDays = days,
                ),
            ) {
                onDismiss()
            }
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
        fields.Choice(
            fieldKey = "DeviceTokenRole",
            label = "Role",
            options = listOf(
                UiChoiceOption(AccessDeviceRole.Frontend.name, "Frontend (CLI, TUI, App or Web)"),
                UiChoiceOption(AccessDeviceRole.Agent.name, "Agent (execution daemon)"),
            ),
            selectedKey = role.name,
            onSelect = { role = AccessDeviceRole.valueOf(it) },
            enabled = editable,
            supportingText = null,
        )
        if (role == AccessDeviceRole.Agent) {
            val envOptions = buildList {
                selectableEnvironments.forEach { env ->
                    add(UiChoiceOption(env.environmentId.value, env.settingsDisplayLabel()))
                }
                add(UiChoiceOption(CustomEnvironmentOptionKey, "Custom environment ID…"))
            }
            fields.Choice(
                fieldKey = "DeviceTokenEnvironment",
                label = "Environment",
                options = envOptions,
                selectedKey = selectedEnvironmentKey,
                onSelect = { selectedEnvironmentKey = it },
                enabled = editable,
                supportingText = if (selectableEnvironments.isEmpty()) {
                    "No active environments available. Enter a custom environment ID below."
                } else {
                    "Binds this agent token to the selected environment's stable ID."
                },
            )
            if (selectedEnvironmentKey == CustomEnvironmentOptionKey) {
                fields.TextField(
                    token = "modal-custom-environment-id",
                    label = "Custom environment ID",
                    value = customEnvironmentId,
                    autoFocus = false,
                    enabled = editable,
                    onSubmit = submit,
                    onChange = { customEnvironmentId = it },
                )
            }
        }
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
        if (submitted) state.error?.let { UiProse(it, UiTextRole.Error) }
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
    data object CreateToken : AccessDialog
    data object Password : AccessDialog
    class InspectEnvironmentId(val tokenLabel: String, val environmentId: String) : AccessDialog
    class Confirm(val title: String, val message: String, val confirmLabel: String, val confirm: () -> Unit) : AccessDialog
}

private const val CustomEnvironmentOptionKey: String = "__custom_environment_id__"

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
