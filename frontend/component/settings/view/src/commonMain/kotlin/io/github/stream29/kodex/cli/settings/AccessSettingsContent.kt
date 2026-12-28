package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.settings.contract.AccountEmailCodeOutcome
import io.github.stream29.kodex.app.settings.contract.AccountEmailConfirmOutcome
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
import io.github.stream29.kodex.rpc.models.EmailDelivery
import io.github.stream29.kodex.rpc.models.LoginIdentity
import io.github.stream29.kodex.rpc.models.parseLoginIdentity
import kotlinx.coroutines.delay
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
    refreshPending: Boolean = state.refreshPending,
) {
    val enabled = !state.busy && !state.refreshing && presentation.dialog == null
    var showRevokedTokens by remember(presentation) { mutableStateOf(false) }
    val agent = presentation.role == AccessDeviceRole.Agent
    val agentPending = agent && (state.refreshing || refreshPending)
    val canMutateNow: () -> Boolean = {
        val live = viewModel.state.value
        presentation.dialog == null && presentation.current() && !live.busy && !live.refreshing
    }
    fields.SectionHeader(if (agent) "Daemon agent tokens" else "Personal access tokens") {
        if (agent) fields.AccessAction(if (state.refreshing) "Refreshing…" else "Refresh", viewModel::refresh, enabled)
        fields.AccessAction(
            label = if (agent) "Create agent token" else "Create personal token",
            onClick = {
                if (if (agent) canMutateNow() else presentation.current()) {
                    presentation.dialog = AccessDialog.CreateToken()
                }
            },
            enabled = enabled,
            role = UiActionRole.Secondary,
        )
    }
    state.tokenError?.messageFor(presentation.revokeKey)?.let { UiProse(it, UiTextRole.Error) }
    if (agent) {
        state.error?.let { UiProse(it, UiTextRole.Error) }
        if (state.refreshing) UiText("Refreshing device tokens…", UiTextRole.Supporting)
        else if (refreshPending) UiText("Environment changed. Refresh the token list.", UiTextRole.Supporting)
    }
    val zone = TimeZone.currentSystemDefault()
    when (val tokens = state.tokens?.filter { token ->
        token.role == presentation.role && token.environmentId == presentation.environmentId?.value
    }) {
        null -> if (!state.refreshing && !agentPending) {
            UiText("Device token metadata is unavailable.", UiTextRole.Supporting)
        }
        else -> if (tokens.isEmpty()) {
            if (!agentPending) UiText("No device tokens.", UiTextRole.Supporting)
        } else {
            val now = Clock.System.now()
            val activeTokens = tokens.filter { it.revokedAt == null }
            val revokedTokens = tokens.filter { it.revokedAt != null }
            if (activeTokens.isEmpty()) {
                if (!agentPending) UiText("No active device tokens.", UiTextRole.Supporting)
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
                            canRequestRevoke = if (agent) canMutateNow else null,
                            onRevoke = {
                                val live = viewModel.state.value
                                if (presentation.current() && (!agent || (!live.busy && !live.refreshing))) {
                                    viewModel.revokeToken(token.id, presentation.revokeKey)
                                }
                            },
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
    viewModel: AccessSettingsViewModel,
    root: SettingsRootRenderer,
    state: AccessSettingsState,
    owner: ResourceOwner,
    environments: Map<String, EnvironmentDescriptor>,
    refreshPending: Boolean = state.refreshPending,
) {
    val fields = root.access.fields
    var expanded by remember(state.mountKey) { mutableStateOf(false) }
    val agents = state.tokens.orEmpty().filter { it.role == AccessDeviceRole.Agent }
    val syncing = agents.count { it.environmentId !in environments }
    val history = agents.filter { environments[it.environmentId]?.showsTokenHistoryFor(owner) == true }
    state.error?.let { UiProse(it, UiTextRole.Error) }
    if (state.refreshing || refreshPending || syncing > 0 || state.error != null || history.isNotEmpty() && expanded) {
        val message = when {
            state.refreshing -> "Refreshing token history…"
            refreshPending -> "Environment changed. Refresh the token list."
            syncing > 0 -> "$syncing agent token(s) are syncing with the environment list."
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
    fields.Section("Email") {
        state.emailNotice?.let { UiProse(it, UiTextRole.Supporting) }
        state.emailError?.let { UiProse(it, UiTextRole.Error) }
        val emailStatus = state.emailStatus
        if (emailStatus == null) {
            if (state.refreshing) {
                UiText("Loading email verification status…", UiTextRole.Supporting)
            } else {
                UiText("Email verification status is unavailable.", UiTextRole.Supporting)
                fields.AccessAction(
                    label = "Refresh email",
                    onClick = { if (presentation.current()) viewModel.refreshEmail() },
                    enabled = enabled,
                )
            }
        } else {
            val boundEmail = emailStatus.email?.takeIf(String::isNotBlank)
            val verifiedAt = emailStatus.verifiedAt
            val label = boundEmail?.let(::safeLabel) ?: "No email address"
            val supporting = when {
                boundEmail == null -> "Not set"
                verifiedAt == null -> "Unverified"
                else -> "Verified ${formatPopupTimestamp(verifiedAt, zone)}"
            }
            fields.Item(label, supporting, enabled) {
                if (emailStatus.enabled) {
                    when {
                        boundEmail == null -> {
                            fields.AccessAction(
                                "Bind email",
                                {
                                    if (presentation.current()) {
                                        presentation.dialog = AccessDialog.Email("", EmailDialogMode.Bind)
                                    }
                                },
                                enabled,
                            )
                        }
                        verifiedAt == null -> {
                            fields.AccessAction(
                                "Verify email",
                                {
                                    if (presentation.current()) {
                                        presentation.dialog = AccessDialog.Email(boundEmail, EmailDialogMode.Verify)
                                    }
                                },
                                enabled,
                            )
                            fields.AccessAction(
                                "Change email",
                                {
                                    if (presentation.current()) {
                                        presentation.dialog = AccessDialog.Email("", EmailDialogMode.Change)
                                    }
                                },
                                enabled,
                                role = UiActionRole.Secondary,
                            )
                        }
                        else -> {
                            fields.AccessAction(
                                "Change email",
                                {
                                    if (presentation.current()) {
                                        presentation.dialog = AccessDialog.Email("", EmailDialogMode.Change)
                                    }
                                },
                                enabled,
                            )
                        }
                    }
                } else {
                    val disabledLabel = when {
                        boundEmail == null -> "Bind email"
                        verifiedAt == null -> "Verify email"
                        else -> "Change email"
                    }
                    fields.AccessAction(disabledLabel, {}, enabled = false)
                }
            }
            if (!emailStatus.enabled) {
                UiText(
                    "Email verification is unavailable on this server. Binding, verifying, or changing your email is disabled.",
                    UiTextRole.Supporting,
                )
            }
            if (state.emailError != null) {
                fields.AccessAction(
                    label = "Refresh email",
                    onClick = { if (presentation.current()) viewModel.refreshEmail() },
                    enabled = enabled,
                )
            }
        }
    }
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
    canRequestRevoke: (() -> Boolean)? = null,
    onRevoke: (() -> Unit)?,
) {
    fields.Item(
        label = safeLabel(token.label),
        supportingText = tokenDescription(token, now, zone, environment),
        enabled = enabled,
    ) {
        if (presentation != null && onRevoke != null && token.revokedAt == null) {
            fields.AccessAction("Revoke", onClick = {
                if (canRequestRevoke == null || canRequestRevoke()) {
                    presentation.dialog = AccessDialog.Confirm(
                        "Revoke device token",
                        "Revoke “${safeLabel(token.label)}” and disconnect clients using it?",
                        "Revoke",
                        onRevoke,
                    )
                }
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
        is AccessDialog.Email -> EmailVerificationModal(viewModel, presentation, dialog, root, fields, dismiss)
        is AccessDialog.Password -> root.Modal(SettingsModalFrame.Access, "Change password", {
            if (!viewModel.state.value.busy) dismiss()
        }) {
            val state by viewModel.state.collectAsState()
            var current by remember(dialog) { mutableStateOf("") }
            var replacement by remember(dialog) { mutableStateOf("") }
            var confirmation by remember(dialog) { mutableStateOf("") }
            var error by remember(dialog) { mutableStateOf<String?>(null) }
            val clearFields = {
                current = ""
                replacement = ""
                confirmation = ""
            }
            DisposableEffect(dialog) {
                onDispose {
                    clearFields()
                    error = null
                }
            }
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
                                clearFields()
                                error = null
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
    val isCurrent = { presentation.dialog === dialog && presentation.current() }
    val submit: () -> Unit = {
        val live = viewModel.state.value
        val canSubmit = if (role == AccessDeviceRole.Agent) {
            isCurrent() && !live.busy && !live.refreshing
        } else {
            editable
        }
        if (canSubmit && valid) {
            viewModel.createToken(
                CreateAccessDeviceToken(
                    label = label.trim(),
                    role = role,
                    environmentId = presentation.environmentId?.value,
                    scope = presentation.scope.takeIf { role == AccessDeviceRole.Agent },
                    expiresInDays = days,
                ),
                requestKey = dialog,
                isCurrent = isCurrent,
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

@Composable
private fun EmailVerificationModal(
    viewModel: AccessSettingsViewModel,
    presentation: AccessPagePresentation,
    dialog: AccessDialog.Email,
    root: SettingsRootRenderer,
    fields: SettingsRenderer,
    onDismiss: () -> Unit,
) {
    val renderer = root.access
    val state by viewModel.state.collectAsState()
    val zone = TimeZone.currentSystemDefault()
    val isCurrent = { presentation.dialog === dialog && presentation.current() }
    var targetEmail by remember(dialog) { mutableStateOf(dialog.initialEmail) }
    var password by remember(dialog) { mutableStateOf("") }
    var code by remember(dialog) { mutableStateOf("") }
    var sendAttempted by remember(dialog) { mutableStateOf(false) }
    var issuedDelivery by remember(dialog) { mutableStateOf<EmailDelivery?>(null) }
    var codeExpiresAt by remember(dialog) { mutableStateOf<Instant?>(null) }
    var sendError by remember(dialog) { mutableStateOf<String?>(null) }
    var confirmError by remember(dialog) { mutableStateOf<String?>(null) }
    var verifiedPendingRefresh by remember(dialog) { mutableStateOf(false) }
    var pendingAction by remember(dialog) { mutableStateOf<EmailModalAction?>(null) }

    val clearEphemeral = {
        targetEmail = ""
        password = ""
        code = ""
        sendAttempted = false
        issuedDelivery = null
        codeExpiresAt = null
        sendError = null
        confirmError = null
        verifiedPendingRefresh = false
        pendingAction = null
    }
    DisposableEffect(dialog) {
        onDispose { clearEphemeral() }
    }
    val closeModal = {
        if (!viewModel.state.value.busy) {
            clearEphemeral()
            onDismiss()
        }
    }

    val cooldownUntil = state.emailCooldownUntil
    var cooldownNow by remember(cooldownUntil) { mutableStateOf(Clock.System.now()) }
    LaunchedEffect(cooldownUntil) {
        if (cooldownUntil == null) return@LaunchedEffect
        while (true) {
            val current = Clock.System.now()
            cooldownNow = current
            val remainingMillis = (cooldownUntil - current).inWholeMilliseconds
            if (remainingMillis <= 0L) break
            val nextTickMillis = (remainingMillis % 1000L).let { if (it == 0L) 1000L else it }
            delay(nextTickMillis.coerceAtLeast(50L))
        }
    }
    val cooldownRemainingSeconds = if (cooldownUntil == null) 0L else {
        val ms = (cooldownUntil - cooldownNow).inWholeMilliseconds
        if (ms <= 0L) 0L else (ms + 999L) / 1000L
    }

    var expiryNow by remember(codeExpiresAt) { mutableStateOf(Clock.System.now()) }
    LaunchedEffect(codeExpiresAt) {
        val expires = codeExpiresAt ?: return@LaunchedEffect
        while (true) {
            val current = Clock.System.now()
            expiryNow = current
            val remainingMillis = (expires - current).inWholeMilliseconds
            if (remainingMillis <= 0L) break
            delay((remainingMillis + 1L).coerceIn(50L, 60_000L))
        }
    }

    val emailStatus = state.emailStatus
    val emailEnabled = emailStatus?.enabled == true
    val editable = !state.busy && !state.refreshing && emailEnabled && !verifiedPendingRefresh
    val isReadOnly = {
        val live = viewModel.state.value
        live.busy || live.refreshing || live.emailStatus?.enabled != true || verifiedPendingRefresh
    }
    val parsedEmail = parseLoginIdentity(targetEmail) as? LoginIdentity.Email
    val normalizedCode = code.trim(' ')
    val validCode = normalizedCode.length == 8 && normalizedCode.all { it in '0'..'9' }
    val canSend = editable && parsedEmail != null && password.isNotEmpty() && cooldownRemainingSeconds <= 0L
    val canConfirm = editable && parsedEmail != null && password.isNotEmpty() && validCode
    val sendingCode = state.busy && pendingAction == EmailModalAction.Send
    val confirming = state.busy && pendingAction == EmailModalAction.Confirm

    val submitSend: () -> Unit = {
        if (isCurrent() && !isReadOnly() && parsedEmail != null && password.isNotEmpty() && cooldownRemainingSeconds <= 0L) {
            sendError = null
            confirmError = null
            pendingAction = EmailModalAction.Send
            viewModel.sendAccountEmailCode(targetEmail, password) { outcome ->
                if (!isCurrent()) return@sendAccountEmailCode
                pendingAction = null
                when (outcome) {
                    is AccountEmailCodeOutcome.Issued -> {
                        sendAttempted = true
                        issuedDelivery = outcome.delivery
                        codeExpiresAt = outcome.expiresAt
                        sendError = null
                    }
                    is AccountEmailCodeOutcome.Failed -> {
                        sendError = outcome.message
                    }
                }
            }
        }
    }

    val submitConfirm: () -> Unit = {
        if (isCurrent() && !isReadOnly() && parsedEmail != null && password.isNotEmpty() && validCode) {
            sendError = null
            confirmError = null
            pendingAction = EmailModalAction.Confirm
            viewModel.confirmAccountEmail(targetEmail, password, normalizedCode) { outcome ->
                if (!isCurrent()) return@confirmAccountEmail
                pendingAction = null
                when (outcome) {
                    AccountEmailConfirmOutcome.Verified -> {
                        clearEphemeral()
                        onDismiss()
                    }
                    is AccountEmailConfirmOutcome.VerifiedRefreshFailed -> {
                        password = ""
                        code = ""
                        issuedDelivery = null
                        codeExpiresAt = null
                        sendError = null
                        verifiedPendingRefresh = true
                        confirmError = outcome.message
                    }
                    is AccountEmailConfirmOutcome.Failed -> {
                        confirmError = outcome.message
                    }
                }
            }
        }
    }

    root.Modal(SettingsModalFrame.Access, dialog.mode.title, closeModal) {
        val boundEmail = emailStatus?.email?.takeIf(String::isNotBlank)
        if (!verifiedPendingRefresh && dialog.mode == EmailDialogMode.Change && boundEmail != null) {
            val statusLabel = if (emailStatus.verifiedAt != null) "verified" else "unverified"
            UiText(
                "Current email: ${safeLabel(boundEmail)} ($statusLabel). It stays unchanged until verification succeeds.",
                UiTextRole.Supporting,
            )
        } else if (!verifiedPendingRefresh && dialog.mode == EmailDialogMode.Verify && boundEmail != null) {
            UiText("Verifying current unverified email: ${safeLabel(boundEmail)}.", UiTextRole.Supporting)
        }
        if (emailStatus != null && !emailEnabled) {
            UiProse("Email verification is currently disabled on this server.", UiTextRole.Error)
        } else if (emailStatus == null && !verifiedPendingRefresh) {
            UiProse("Email verification status is unavailable. Refresh status before continuing.", UiTextRole.Error)
        }
        state.emailError?.takeIf { !verifiedPendingRefresh }?.let { UiProse(it, UiTextRole.Error) }

        if (!verifiedPendingRefresh) {
            fields.TextField(
                token = dialog to "email",
                label = "Email address",
                value = targetEmail,
                autoFocus = dialog.initialEmail.isEmpty(),
                enabled = editable,
                onSubmit = {},
                onChange = { next ->
                    if (!isReadOnly() && next != targetEmail) {
                        targetEmail = next
                        code = ""
                        sendAttempted = false
                        issuedDelivery = null
                        codeExpiresAt = null
                        sendError = null
                        confirmError = null
                    }
                },
            )
            if (targetEmail.isNotEmpty() && parsedEmail == null) {
                UiText("Enter a valid ASCII email address without spaces inside or control characters.", UiTextRole.Error)
            }
            renderer.PasswordField(
                label = "Current password",
                value = password,
                autoFocus = dialog.initialEmail.isNotEmpty(),
                readOnly = !editable,
                isReadOnly = isReadOnly,
            ) { next ->
                if (!isReadOnly()) password = next
            }
            UiActions {
                val sendLabel = when {
                    sendingCode -> "Sending code…"
                    cooldownRemainingSeconds > 0L -> "Resend code (${cooldownRemainingSeconds}s)"
                    sendAttempted -> "Resend code"
                    else -> "Send code"
                }
                fields.AccessAction(sendLabel, submitSend, canSend, role = UiActionRole.Secondary)
            }
            when (issuedDelivery) {
                EmailDelivery.Submitted -> UiProse(
                    "Verification code requested. Enter the 8-digit code if it arrives. Mail server acceptance does not guarantee inbox delivery.",
                    UiTextRole.Supporting,
                )
                EmailDelivery.DeliveryRejected -> UiProse(
                    "A code was issued, but the mail server rejected sending. If you receive a code, you can still enter it below, or wait for the cooldown before resending.",
                    UiTextRole.Error,
                )
                EmailDelivery.DeliveryUnknown -> UiProse(
                    "A code was issued, but mail delivery could not be confirmed. If you receive a code, you can still enter it below, or wait for the cooldown before resending.",
                    UiTextRole.Error,
                )
                null -> Unit
            }
            codeExpiresAt?.let { expires ->
                if (expires <= expiryNow) {
                    UiText("The last issued code has expired. Wait for the cooldown if active, then request a new code.", UiTextRole.Error)
                } else {
                    UiText("Code expires ${formatPopupTimestamp(expires, zone)}.", UiTextRole.Supporting)
                }
            }
            sendError?.let { UiProse(it, UiTextRole.Error) }
            fields.TextField(
                token = dialog to "code",
                label = "Verification code (8 digits)",
                value = code,
                autoFocus = false,
                enabled = editable,
                onSubmit = submitConfirm,
                onChange = { next ->
                    if (!isReadOnly()) {
                        code = next
                        confirmError = null
                    }
                },
            )
            if (code.isNotEmpty() && !validCode) {
                UiText("Enter exactly 8 digits.", UiTextRole.Error)
            }
        }
        if (verifiedPendingRefresh) {
            val refreshedEmail = emailStatus?.email?.takeIf(String::isNotBlank)
            val refreshedVerifiedAt = emailStatus?.verifiedAt
            val refreshedText = when {
                emailStatus == null -> "Email status has not loaded yet."
                refreshedEmail == null -> "Current email: not set."
                refreshedVerifiedAt == null -> "Current email: ${safeLabel(refreshedEmail)} (unverified)."
                else -> "Current email: ${safeLabel(refreshedEmail)} (verified ${formatPopupTimestamp(refreshedVerifiedAt, zone)})."
            }
            when {
                state.refreshing -> UiText("Refreshing email status…", UiTextRole.Supporting)
                state.emailError == null -> UiText("Email address verified.", UiTextRole.Supporting)
                else -> {
                    UiProse(
                        confirmError?.lineSequence()?.firstOrNull()
                            ?: "Email address verified, but could not refresh the current email status. Refresh before closing.",
                        UiTextRole.Error,
                    )
                    state.emailError?.let { UiProse(it, UiTextRole.Error) }
                }
            }
            UiText(refreshedText, UiTextRole.Supporting)
        } else {
            confirmError?.let { UiProse(it, UiTextRole.Error) }
        }
        UiActions {
            fields.AccessAction(if (verifiedPendingRefresh) "Close" else "Cancel", closeModal, enabled = !state.busy)
            fields.AccessAction(
                label = if (state.refreshing) "Refreshing…" else "Refresh status",
                onClick = { if (isCurrent()) viewModel.refreshEmail() },
                enabled = !state.busy && !state.refreshing,
            )
            if (!verifiedPendingRefresh) {
                fields.AccessAction(
                    label = if (confirming) dialog.mode.confirmingLabel else dialog.mode.confirmLabel,
                    onClick = submitConfirm,
                    enabled = canConfirm,
                    role = UiActionRole.Primary,
                )
            }
        }
    }
}

private enum class EmailModalAction { Send, Confirm }

internal enum class EmailDialogMode(val title: String, val confirmLabel: String, val confirmingLabel: String) {
    Bind("Bind email", "Verify and bind", "Verifying…"),
    Verify("Verify email", "Verify email", "Verifying…"),
    Change("Change email", "Verify and change", "Verifying…"),
}

internal sealed interface AccessDialog {
    class CreateToken : AccessDialog
    class Email(val initialEmail: String, val mode: EmailDialogMode) : AccessDialog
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
