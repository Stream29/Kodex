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
    isReadOnly: () -> Boolean,
    onDraftChange: ((McpEditorDraft) -> McpEditorDraft) -> Unit, onDismiss: () -> Unit, onSave: () -> Unit,
    frame: McpFooterDialogFrameSlot,
) {
    @Composable
    fun Field(label: String, value: String, autoFocus: Boolean = false, onChange: (String) -> Unit) {
        UiTextInput(
            text = value, onChange = onChange, label = label, autoFocus = autoFocus,
            readOnly = editor.saving, isReadOnly = isReadOnly,
        )
    }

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
            Field("Server name", draft.name, autoFocus = true) { value ->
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
                Field("Command (shell)", draft.command) { value ->
                    onDraftChange { it.copy(command = value) }
                }
            } else {
                Field("URL", draft.httpUrl) { value ->
                    onDraftChange { it.copy(httpUrl = value) }
                }
            }
            Field("Description", draft.description) { value ->
                onDraftChange { it.copy(description = value) }
            }
            if (transport == McpTransportKind.StreamableHttp) {
                UiProse(
                    "One pair per header. Enter values only in the value field. " +
                        "Use <keep> to retain the stored value. A blank value sets an empty string. " +
                        "Clear both fields to remove the header.",
                    UiTextRole.Supporting,
                )
                draft.headers.forEachIndexed { index, header ->
                    Field("Header ${index + 1} name", header.name) { name ->
                        onDraftChange { it.updateHeader(index) { row -> row.copy(name = name) } }
                    }
                    Field("Header ${index + 1} value", header.value) { value ->
                        onDraftChange { it.updateHeader(index) { row -> row.copy(value = value) } }
                    }
                }
                UiActions {
                    UiAction("Add header", enabled = !editor.saving, onClick = {
                        onDraftChange { it.copy(headers = it.headers + McpHeaderDraft()) }
                    })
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
                        Field("OAuth client id (blank for dynamic registration)", draft.oauthClientId) { value ->
                            onDraftChange { it.copy(oauthClientId = value) }
                        }
                        renderer.PasswordField(
                            editor.token, "OAuth client secret (blank for none; <keep> retains)", draft.oauthClientSecret,
                            autoFocus = false, readOnly = editor.saving, isReadOnly = isReadOnly,
                        ) { value ->
                            onDraftChange { it.copy(oauthClientSecret = value) }
                        }
                        Field("OAuth redirect URI", draft.oauthRedirect) { value ->
                            onDraftChange { it.copy(oauthRedirect = value) }
                        }
                        Field("Authorization endpoint (blank for discovery)", draft.oauthAuthorizationEndpoint) { value ->
                            onDraftChange { it.copy(oauthAuthorizationEndpoint = value) }
                        }
                        Field("Token endpoint (blank for discovery)", draft.oauthTokenEndpoint) { value ->
                            onDraftChange { it.copy(oauthTokenEndpoint = value) }
                        }
                        Field("Resource (optional)", draft.oauthResource) { value ->
                            onDraftChange { it.copy(oauthResource = value) }
                        }
                        Field("Scopes (comma separated)", draft.oauthScopes) { value ->
                            onDraftChange { it.copy(oauthScopes = value) }
                        }
                    }
                }
            }
            editor.error?.let { UiProse(it, UiTextRole.Error) }
        }
    }
}

private fun McpEditorDraft.updateHeader(index: Int, update: (McpHeaderDraft) -> McpHeaderDraft): McpEditorDraft =
    copy(headers = headers.mapIndexed { position, row -> if (position == index) update(row) else row })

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
