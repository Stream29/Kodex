@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.cli.authenticationsettings

import androidx.compose.runtime.*
import io.github.stream29.kodex.app.authenticationsettings.AuthenticationSettingsState
import io.github.stream29.kodex.app.authenticationsettings.AuthenticationSettingsViewModel
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialStatus
import io.github.stream29.kodex.app.settings.contract.CloudOpenAiCredentialSummary
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationOperation
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationOperationState
import io.github.stream29.kodex.app.settings.contract.SettingsAuthenticationState
import io.github.stream29.kodex.app.ui.*
import io.github.stream29.kodex.openai.OpenAiAuthState

@Composable
public actual fun AuthenticationSettingsPage(
    viewModel: AuthenticationSettingsViewModel,
    renderer: SettingsRenderer,
    loginAvailable: Boolean,
) {
    val state by viewModel.state.collectAsState()
    key(viewModel) {
        AuthenticationSettingsBody(
            state = state,
            renderer = renderer,
            onAddCredential = viewModel::requestAddCredential,
            onRelogin = viewModel::requestRelogin,
            onRenameCredential = viewModel::renameCredential,
            onSelectCredential = viewModel::selectCredential,
            onRequestDelete = viewModel::requestLogout,
            onDismissFailure = viewModel::dismissFailure,
            loginAvailable = loginAvailable,
        ) { enabled ->
            val options = if (state.credentials.isEmpty()) {
                listOf(UiChoiceOption("", "None"))
            } else {
                listOf(UiChoiceOption("", "None (unselected)")) +
                    state.credentials.map { cred ->
                        val identity = cred.email ?: cred.accountId ?: cred.authMode
                        UiChoiceOption(cred.id, "${cred.label} ($identity)")
                    }
            }
            renderer.Choice(
                fieldKey = "ActiveOpenAiCredential",
                label = "Active credential",
                options = options,
                selectedKey = state.activeCredentialId.orEmpty(),
                onSelect = { key -> viewModel.selectCredential(key.takeIf(String::isNotBlank)) },
                enabled = enabled && state.credentials.isNotEmpty(),
                supportingText = "Explicitly selects which cloud credential OpenAI API calls use.",
            )
        }
    }
}

@Composable
public actual fun AuthenticationSettingsBody(
    state: AuthenticationSettingsState,
    renderer: SettingsRenderer,
    onAddCredential: (label: String?) -> Unit,
    onRelogin: (credentialId: String) -> Unit,
    onRenameCredential: (id: String, label: String) -> Unit,
    onSelectCredential: (credentialId: String) -> Unit,
    onRequestDelete: (credentialId: String, label: String) -> Unit,
    onDismissFailure: () -> Unit,
    loginAvailable: Boolean,
    activeSelector: @Composable (enabled: Boolean) -> Unit,
) {
    if (state.closed) return
    val isBusy = state.operation == SettingsAuthenticationOperationState.SigningOut ||
        state.operation == SettingsAuthenticationOperationState.Renaming
    val enabled = !isBusy
    var showNewLabelInput by remember { mutableStateOf(false) }
    var newLabelDraft by remember { mutableStateOf("") }
    var renamingId by remember { mutableStateOf<String?>(null) }
    var renameDraft by remember { mutableStateOf("") }

    UiColumn {
        activeSelector(enabled)
        UiText("OpenAI account", UiTextRole.Title)
        UiText(state.authentication.summary(), UiTextRole.Supporting)

        renderer.Item(
            label = "Add OpenAI credential",
            supportingText = "Sign in with ChatGPT device code authentication and store credentials in Postgres.",
            enabled = enabled && loginAvailable,
        ) {
            UiActions {
                UiAction(
                    label = if (showNewLabelInput) "Hide label" else "Set label",
                    enabled = enabled && loginAvailable,
                    onClick = {
                        if (showNewLabelInput) newLabelDraft = ""
                        showNewLabelInput = !showNewLabelInput
                    },
                )
                UiAction(
                    label = "Add credential",
                    enabled = enabled && loginAvailable,
                    role = UiActionRole.Primary,
                    onClick = {
                        val label = newLabelDraft.trim().takeIf(String::isNotEmpty)
                        onAddCredential(label)
                    },
                )
            }
        }
        if (showNewLabelInput) {
            renderer.TextField(
                token = "new-openai-credential-label",
                label = "Label (optional)",
                value = newLabelDraft,
                autoFocus = true,
                onChange = { newLabelDraft = it },
            )
        }

        if (!loginAvailable) {
            UiText("Provider sign-in is unavailable in this host. Sign in using the Native client.", UiTextRole.Supporting)
        }

        UiText("Cloud credentials (${state.credentials.size})", UiTextRole.Title)
        if (state.credentials.isEmpty()) {
            UiText("No OpenAI credentials stored yet. Add one above to authenticate.", UiTextRole.Supporting)
        } else {
            for (cred in state.credentials) {
                key(cred.id) {
                    val isActive = cred.id == state.activeCredentialId
                    val isRenamingThis = renamingId == cred.id
                    if (isRenamingThis) {
                        renderer.TextField(
                            token = "rename-credential-${cred.id}",
                            label = "New label for ${cred.label}",
                            value = renameDraft,
                            autoFocus = true,
                            onChange = { renameDraft = it },
                        )
                    }
                    renderer.Item(
                        label = if (isActive) "${cred.label} (Active)" else cred.label,
                        supportingText = cred.supportingSummary(),
                        enabled = enabled,
                    ) {
                        if (isRenamingThis) {
                            UiActions {
                                UiAction("Cancel", enabled = enabled, onClick = { renamingId = null })
                                UiAction(
                                    label = "Save",
                                    enabled = enabled && renameDraft.trim().isNotEmpty(),
                                    role = UiActionRole.Primary,
                                    onClick = {
                                        val trimmed = renameDraft.trim()
                                        if (trimmed.isNotEmpty()) {
                                            onRenameCredential(cred.id, trimmed)
                                            renamingId = null
                                        }
                                    },
                                )
                            }
                        } else {
                            UiActions {
                                if (!isActive) {
                                    UiAction("Use", enabled = enabled, onClick = { onSelectCredential(cred.id) })
                                }
                                UiAction("Rename", enabled = enabled, onClick = {
                                    renamingId = cred.id
                                    renameDraft = cred.label
                                })
                                UiAction("Re-login", enabled = enabled && loginAvailable, onClick = {
                                    onRelogin(cred.id)
                                })
                                UiAction("Delete", enabled = enabled, role = UiActionRole.Destructive, onClick = {
                                    onRequestDelete(cred.id, cred.label)
                                })
                            }
                        }
                    }
                }
            }
        }

        when (val op = state.operation) {
            SettingsAuthenticationOperationState.Idle -> Unit
            SettingsAuthenticationOperationState.SigningOut -> UiText("Deleting credential…")
            SettingsAuthenticationOperationState.Renaming -> UiText("Renaming credential…")
            is SettingsAuthenticationOperationState.Failed -> {
                val message = when (op.operation) {
                    SettingsAuthenticationOperation.Logout -> "Could not delete credential. Refresh and check current credentials."
                    SettingsAuthenticationOperation.Rename -> "Could not rename credential. Make sure the new label is unique."
                }
                UiText(message, UiTextRole.Error)
                UiAction("Dismiss", onClick = onDismissFailure)
            }
        }
    }
}

@Composable
public actual fun AuthenticationLogoutHost(
    viewModel: AuthenticationSettingsViewModel,
    frame: @Composable (title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) -> Unit,
) {
    val state by viewModel.state.collectAsState()
    if (state.closed) return
    state.confirmation?.let { expected ->
        key(viewModel, expected) {
            val dismiss = { viewModel.cancelLogout(expected) }
            frame("Delete OpenAI credential", dismiss) {
                AuthenticationLogoutContent(expected.label, dismiss) { viewModel.confirmLogout(expected) }
            }
        }
    }
}

@Composable
public actual fun AuthenticationLogoutContent(
    label: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    UiColumn {
        UiText("Delete saved OpenAI credential \"$label\" from Postgres?")
        UiText(
            "Other stored credentials are not affected. Active selection is unchanged and will degrade if this credential was active.",
            UiTextRole.Supporting,
        )
        UiActions {
            UiAction("Cancel", autoFocus = true, onClick = onDismiss)
            UiAction("Delete", role = UiActionRole.Destructive, onClick = onConfirm)
        }
    }
}

private fun CloudOpenAiCredentialSummary.supportingSummary(): String {
    val identity = email ?: accountId ?: authMode
    val plan = planType?.rawValue?.let { "Plan: $it" }
    val statusText = when (status) {
        CloudOpenAiCredentialStatus.Active -> "Active"
        CloudOpenAiCredentialStatus.RefreshFailed -> "Refresh failed" + (lastError?.let { ": $it" } ?: "")
    }
    return listOfNotNull(identity, plan, statusText).joinToString(" · ")
}

private fun SettingsAuthenticationState.summary(): String = when (this) {
    is SettingsAuthenticationState.Authenticated -> {
        val identity = email?.let { "Signed in as $it" }
            ?: accountId?.let { "Signed in as account $it" } ?: "Signed in"
        planType?.let { "$identity Plan: ${it.rawValue}" } ?: identity
    }
    is SettingsAuthenticationState.Unavailable -> "Authentication unavailable: ${reason.description()}"
}

private fun OpenAiAuthState.Unavailable.description(): String = when (this) {
    OpenAiAuthState.Unavailable.NotLoaded -> "Authentication credentials have not been loaded yet."
    OpenAiAuthState.Unavailable.NotSelected -> "No active OpenAI credential is selected."
    OpenAiAuthState.Unavailable.CredentialsNotFound -> "The selected credential could not be found."
    OpenAiAuthState.Unavailable.UnsupportedAuthMode -> "The selected credentials use an unsupported authentication mode."
    OpenAiAuthState.Unavailable.InvalidCredentials -> "The selected credentials are malformed or incomplete."
    OpenAiAuthState.Unavailable.CredentialSourceUnavailable -> "The selected credential source could not be read."
    OpenAiAuthState.Unavailable.RefreshFailed -> "Refreshing the selected credentials failed; try re-logging in."
    OpenAiAuthState.Unavailable.UnexpectedFailure -> "Authentication failed because of an unexpected internal error."
}
