package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsViewModel
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer

public enum class ProvidersChoiceField {
    AddProvider,
    CompactionStrategy,
    AcpEnvironment,
}

public const val ProvidersAcpDefaultChoicePrefix: String = "AcpDefault:"

public typealias ProvidersDialogFrameSlot =
    @Composable (title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) -> Unit

public typealias ProvidersFooterDialogFrameSlot =
    @Composable (title: String, onDismiss: () -> Unit, footer: @Composable () -> Unit, content: @Composable () -> Unit) -> Unit

/**
 * Renders the active Providers or ACP clients collection and its in-place detail.
 */
@Composable
public expect fun ProvidersSettingsPage(
    viewModel: ProvidersSettingsViewModel,
    renderer: SettingsRenderer,
    loginAvailable: Boolean = true,
    transferAction: ResourceScopeTransferAction? = null,
): Unit

/**
 * Shared modal host for `Settings > Providers` dialogs (add/edit connection, image model,
 * extra model ID, override rule with live preview, delete provider, unified ACP client editor/probe/delete,
 * and per-provider OAuth usage reset).
 */
@Composable
public expect fun ProvidersSettingsDialogHost(
    viewModel: ProvidersSettingsViewModel,
    renderer: PasswordSettingsRenderer,
    loginAvailable: Boolean = true,
    frame: ProvidersDialogFrameSlot,
    footerFrame: ProvidersFooterDialogFrameSlot,
    usageResetFrame: ProvidersDialogFrameSlot,
): Unit
