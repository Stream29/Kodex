package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.providerssettings.ProvidersSettingsViewModel
import io.github.stream29.kodex.app.ui.SettingsRenderer

public enum class ProvidersChoiceField {
    WebSearchProvider,
    ImageProvider,
    CompactionStrategy,
    AcpEnvironment,
}

public const val ProvidersAcpDefaultChoicePrefix: String = "AcpDefault:"

public typealias ProvidersDialogFrameSlot =
    @Composable (title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) -> Unit

/**
 * Shared `Settings > Providers` body rendering three sections:
 * 1. Cloud Providers (ChatGPT OAuth and Codex API Relay)
 * 2. ACP clients
 * 3. Tool routing (Web search and Image generation)
 */
@Composable
public expect fun ProvidersSettingsPage(
    viewModel: ProvidersSettingsViewModel,
    renderer: SettingsRenderer,
    loginAvailable: Boolean = true,
): Unit

/**
 * Shared modal host for `Settings > Providers` dialogs (Provider details/edit/delete,
 * ACP client details/edit/delete, and per-provider OAuth usage reset).
 */
@Composable
public expect fun ProvidersSettingsDialogHost(
    viewModel: ProvidersSettingsViewModel,
    renderer: SettingsRenderer,
    loginAvailable: Boolean = true,
    frame: ProvidersDialogFrameSlot,
    usageResetFrame: ProvidersDialogFrameSlot,
): Unit
