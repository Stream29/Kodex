package io.github.stream29.kodex.cli.authenticationsettings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.authenticationsettings.AuthenticationSettingsState
import io.github.stream29.kodex.app.authenticationsettings.AuthenticationSettingsViewModel
import io.github.stream29.kodex.app.ui.SettingsRenderer

/** Panel only; the host places confirmation overlays outside its scrolling content. */
@Composable
public expect fun AuthenticationSettingsPage(
    viewModel: AuthenticationSettingsViewModel,
    renderer: SettingsRenderer,
    loginAvailable: Boolean = true,
): Unit

/** Multi-credential management body with optional active selector geometry supplied by [activeSelector]. */
@Composable
public expect fun AuthenticationSettingsBody(
    state: AuthenticationSettingsState,
    renderer: SettingsRenderer,
    onAddCredential: (label: String?) -> Unit,
    onRelogin: (credentialId: String) -> Unit,
    onRenameCredential: (id: String, label: String) -> Unit,
    onSelectCredential: (credentialId: String) -> Unit,
    onRequestDelete: (credentialId: String, label: String) -> Unit,
    onDismissFailure: () -> Unit,
    loginAvailable: Boolean = true,
    activeSelector: @Composable (enabled: Boolean) -> Unit,
): Unit

/** Captures the exact confirmation object; delayed callbacks never retarget a deletion. */
@Composable
public expect fun AuthenticationLogoutHost(
    viewModel: AuthenticationSettingsViewModel,
    frame: @Composable (title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) -> Unit,
): Unit

/** Confirmation body; its host renders the heading and modal geometry. */
@Composable
public expect fun AuthenticationLogoutContent(
    label: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
): Unit
