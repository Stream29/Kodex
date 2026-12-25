package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.mcpsettings.*
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsState
import io.github.stream29.kodex.app.settings.contract.McpServerSettingsStatus
import io.github.stream29.kodex.frontend.component.widgets.ui.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.mcp.contract.*

@Composable
public actual fun McpEditorContent(
    editor: McpSettingsDialog.Editing, renderer: PasswordSettingsRenderer,
    environments: List<EnvironmentDescriptor>,
    onDraftChange: ((McpEditorDraft) -> McpEditorDraft) -> Unit, onDismiss: () -> Unit, onSave: () -> Unit,
    frame: McpFooterDialogFrameSlot,
) {
    key(editor.token) {
        val draft = editor.draft
        val transport = draft.transport
        val dismiss = { if (!editor.saving) onDismiss() }
        var oauthAdvancedExpanded by remember(editor.token) { mutableStateOf(false) }
        val hasCustomRedirect = when {
            draft.oauthRedirect.isBlank() -> false
            editor.defaultOAuthRedirectUri != null -> draft.oauthRedirect != editor.defaultOAuthRedirectUri
            else -> !draft.oauthRedirect.endsWith("/oauth/mcp/callback")
        }
        val hasCustomOAuthOverrides = draft.oauthClientId.isNotBlank() ||
            draft.oauthClientSecret.isNotBlank() ||
            hasCustomRedirect ||
            draft.oauthAuthorizationEndpoint.isNotBlank() ||
            draft.oauthTokenEndpoint.isNotBlank() ||
            draft.oauthResource.isNotBlank() ||
            draft.oauthScopes.isNotBlank()
        frame(
            if (editor.originalName == null) "Add MCP server" else "Edit MCP server",
            dismiss,
            {
                UiActions {
                    UiAction("Cancel", onClick = dismiss, enabled = !editor.saving)
                    UiAction(
                        if (editor.saving) "Saving…" else "Save",
                        onClick = onSave,
                        enabled = !editor.saving,
                        role = UiActionRole.Primary,
                    )
                }
            },
        ) {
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
                renderer.Toggle(
                    label = "OAuth",
                    checked = draft.oauthEnabled,
                    onChange = { enabled -> onDraftChange { it.copy(oauthEnabled = enabled) } },
                    enabled = !editor.saving,
                    supportingText = if (draft.oauthEnabled) {
                        if (hasCustomOAuthOverrides) "Custom OAuth overrides configured."
                        else "Uses OAuth discovery and dynamic client registration by default."
                    } else null,
                )
                if (draft.oauthEnabled) {
                    renderer.SectionHeader("OAuth advanced settings") {
                        renderer.Action(
                            label = if (oauthAdvancedExpanded) "Hide" else "Configure",
                            onClick = { oauthAdvancedExpanded = !oauthAdvancedExpanded },
                            enabled = true,
                            autoFocus = false,
                            role = UiActionRole.Normal,
                        )
                    }
                    if (oauthAdvancedExpanded) {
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
            }
            editor.error?.let { UiProse(it, UiTextRole.Error) }
        }
    }
}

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
