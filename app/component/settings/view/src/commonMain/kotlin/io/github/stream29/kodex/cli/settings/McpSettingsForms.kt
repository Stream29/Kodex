package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsStatus
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.mcp.contract.*

@Composable
public actual fun McpEditorContent(
    editor: McpSettingsDialog.Editing, renderer: PasswordSettingsRenderer,
    environments: List<EnvironmentDescriptor>,
    onDraftChange: ((McpEditorDraft) -> McpEditorDraft) -> Unit, onDismiss: () -> Unit, onSave: () -> Unit,
    frame: McpDialogFrameSlot,
) {
    key(editor.token) {
        val draft = editor.draft
        val transport = draft.transport
        frame(if (editor.originalName == null) "Add MCP server" else "Edit MCP server", { if (!editor.saving) onDismiss() }) {
            renderer.TextField(editor.token, "Server name", draft.name, autoFocus = true) { value ->
                onDraftChange { it.copy(name = value) }
            }
            renderer.Choice(
                McpChoiceField.Transport.name, "Transport",
                McpTransportKind.entries.map { UiChoiceOption(it.name, if (it == McpTransportKind.StreamableHttp) "HTTP" else "stdio") },
                transport.name,
                onSelect = { selected -> McpTransportKind.entries.firstOrNull { it.name == selected }?.let { kind ->
                    onDraftChange { it.copy(transport = kind) }
                } }, enabled = !editor.saving, supportingText = null,
            )
            if (transport == McpTransportKind.Stdio) {
                val options = environments.filter { it.status != EnvironmentStatus.Revoked }.map { environment ->
                    UiChoiceOption(environment.environmentId.value, environment.settingsDisplayLabel())
                }
                val selected = draft.stdioEnvironmentId
                renderer.Choice(
                    McpChoiceField.TargetEnvironment.name, "Target environment", options,
                    selectedKey = when {
                        selected == null -> "Select an environment"
                        options.any { it.key == selected } -> selected
                        else -> environments.firstOrNull { it.environmentId.value == selected }?.settingsDisplayLabel()
                            ?: "$selected (unavailable)"
                    },
                    onSelect = { value -> onDraftChange { it.copy(stdioEnvironmentId = value) } },
                    enabled = !editor.saving && options.isNotEmpty(),
                    supportingText = if (options.isEmpty()) "No registered environments are available." else null,
                )
            }
            renderer.TextField(
                editor.token,
                if (transport == McpTransportKind.Stdio) "Command (shell)" else "URL",
                if (transport == McpTransportKind.Stdio) draft.command else draft.httpUrl,
                autoFocus = false,
            ) { value ->
                onDraftChange { current ->
                    if (transport == McpTransportKind.Stdio) current.copy(command = value) else current.copy(httpUrl = value)
                }
            }
            renderer.TextField(editor.token, "Description", draft.description, autoFocus = false) { value ->
                onDraftChange { it.copy(description = value) }
            }
            if (transport == McpTransportKind.StreamableHttp) {
                renderer.TextField(editor.token, "Headers (KEY=value; use <keep> for stored values)", draft.headers, autoFocus = false) { value ->
                    onDraftChange { it.copy(headers = value) }
                }
                renderer.Toggle("OAuth", draft.oauthEnabled, { enabled -> onDraftChange { it.copy(oauthEnabled = enabled) } },
                    enabled = !editor.saving, supportingText = null)
                if (draft.oauthEnabled) {
                    renderer.TextField(editor.token, "OAuth client id (blank for dynamic registration)", draft.oauthClientId, autoFocus = false) { value ->
                        onDraftChange { it.copy(oauthClientId = value) }
                    }
                    renderer.PasswordField(editor.token, "OAuth client secret (blank for none; <keep> retains)", draft.oauthClientSecret) { value ->
                        onDraftChange { it.copy(oauthClientSecret = value) }
                    }
                    renderer.TextField(editor.token, "OAuth redirect URI", draft.oauthRedirect, autoFocus = false) { value ->
                        onDraftChange { it.copy(oauthRedirect = value) }
                    }
                    renderer.TextField(editor.token, "Authorization endpoint (blank for discovery)", draft.oauthAuthorizationEndpoint, autoFocus = false) { value ->
                        onDraftChange { it.copy(oauthAuthorizationEndpoint = value) }
                    }
                    renderer.TextField(editor.token, "Token endpoint (blank for discovery)", draft.oauthTokenEndpoint, autoFocus = false) { value ->
                        onDraftChange { it.copy(oauthTokenEndpoint = value) }
                    }
                    renderer.TextField(editor.token, "Resource (optional)", draft.oauthResource, autoFocus = false) { value ->
                        onDraftChange { it.copy(oauthResource = value) }
                    }
                    renderer.TextField(editor.token, "Scopes (comma separated)", draft.oauthScopes, autoFocus = false) { value ->
                        onDraftChange { it.copy(oauthScopes = value) }
                    }
                }
            }
            editor.error?.let { UiProse(it, UiTextRole.Error) }
            UiActions {
                UiAction("Cancel", onClick = onDismiss, enabled = !editor.saving)
                UiAction(if (editor.saving) "Saving…" else "Save", onClick = onSave,
                    enabled = !editor.saving, role = UiActionRole.Primary)
            }
        }
    }
}

@Composable
public actual fun McpDetailsContent(
    server: McpServerSettingsState,
    environments: List<EnvironmentDescriptor>,
    operationError: String?,
    settingEnabled: Boolean,
    onDismiss: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit,
    onSetEnabled: () -> Unit, onLogin: () -> Unit, onCancelLogin: () -> Unit, onLogout: () -> Unit, onReconnect: () -> Unit,
    loginAvailable: Boolean,
    manualAuthorization: McpManualAuthorization?,
    frame: McpDialogFrameSlot,
) {
    frame(server.serverName, onDismiss) {
        if (server.description.isNotBlank()) UiProse("Description: ${server.description}", UiTextRole.Supporting)
        Detail("Transport", server.transport.settingsLabel())
        val status = server.status
        if (status !is McpServerSettingsStatus.Healthy) Detail("Status", status.settingsLabel())
        if (server.authentication !in listOf(McpAuthenticationState.Authorized, McpAuthenticationState.NotConfigured)) {
            Detail("Authentication", server.authentication.settingsLabel())
        }
        manualAuthorization?.takeIf { it.isActive() }?.let {
            it.launchDiagnostic?.let { diagnostic -> UiProse("Could not open the browser: $diagnostic", UiTextRole.Error) }
            UiText("Open this address in your browser:", UiTextRole.Supporting)
            UiProse(it.url, UiTextRole.Supporting)
            UiAction("Cancel manual authorization", onClick = it.cancel)
        }
        server.streamableHttpUrl?.let { Detail("URL", it) }
        server.stdioEnvironmentId?.let { id ->
            Detail("Target environment", environments.firstOrNull { it.environmentId.value == id }?.settingsDisplayLabel() ?: id)
        }
        server.stdioCommand?.let { Detail("Command", it) }
        if (server.headerNames.isNotEmpty()) Detail("Headers", "${server.headerNames.joinToString()} (values hidden)")
        server.oauth?.let { oauth ->
            Detail("OAuth client", oauth.clientId ?: "Dynamic registration pending")
            Detail("OAuth client secret", if (oauth.hasClientSecret) "Configured" else "None")
            oauth.resource?.let { Detail("OAuth resource", it) }
            if (oauth.scopes.isNotEmpty()) Detail("OAuth scopes", oauth.scopes.joinToString())
        }
        operationError?.let { UiProse(it, UiTextRole.Error) }
        UiActions {
            UiAction("Close", onClick = onDismiss)
            when (server.authentication) {
                McpAuthenticationState.LoginRequired, McpAuthenticationState.ReauthorizationRequired, is McpAuthenticationState.Failed ->
                    UiAction("Log in", onClick = onLogin, enabled = loginAvailable)
                McpAuthenticationState.Authorized, McpAuthenticationState.Refreshing -> UiAction("Log out", onClick = onLogout)
                McpAuthenticationState.Authorizing -> UiAction("Cancel login", onClick = onCancelLogin)
                McpAuthenticationState.NotConfigured -> Unit
            }
            if (status is McpServerSettingsStatus.Failed) UiAction("Reconnect", onClick = onReconnect)
        }
        UiActions {
            UiAction(if (settingEnabled) "Updating…" else if (server.enabled) "Disable" else "Enable",
                onClick = onSetEnabled, enabled = !settingEnabled)
            UiAction("Edit", onClick = onEdit, enabled = !settingEnabled)
            UiAction("Delete", onClick = onDelete, enabled = !settingEnabled, role = UiActionRole.Destructive)
        }
        if (!loginAvailable) UiText("Provider sign-in is unavailable in this host. Use the Native client.", UiTextRole.Supporting)
        status.connectionFailureDiagnostic()?.takeIf(String::isNotBlank)?.let { diagnostic ->
            // Keep terminal control characters visible as escapes, without dropping the surrounding diagnostic.
            val text = buildString {
                diagnostic.forEach { char ->
                    if (char != '\n' && char != '\t' && char.isISOControl()) {
                        append("\\u").append(char.code.toString(16).padStart(4, '0'))
                    } else append(char)
                }
            }
            UiProse("Failure details: $text", UiTextRole.Error)
        }
    }
}

private fun McpServerSettingsStatus.connectionFailureDiagnostic(): String? = when (this) {
    is McpServerSettingsStatus.Failed -> diagnostic
    is McpServerSettingsStatus.AuthenticationBlocked -> connectionDiagnostic
    else -> null
}

@Composable private fun Detail(label: String, value: String) { UiText("$label: $value", UiTextRole.Supporting) }

@Composable
public actual fun McpDeleteContent(
    server: McpServerSettingsState, error: String?, deleting: Boolean, onDismiss: () -> Unit, onConfirm: () -> Unit,
    frame: McpDialogFrameSlot,
) {
    frame("Delete MCP server", { if (!deleting) onDismiss() }) {
        UiText("Delete '${server.serverName}'?")
        error?.let { UiProse(it, UiTextRole.Error) }
        UiActions {
            UiAction("Cancel", onClick = onDismiss, enabled = !deleting, autoFocus = true)
            UiAction(if (deleting) "Deleting…" else "Delete", onClick = onConfirm,
                enabled = !deleting, role = UiActionRole.Destructive)
        }
    }
}
