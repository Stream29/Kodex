package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.applicationpreferences.ApplicationPreferencesViewModel
import io.github.stream29.kodex.app.ui.SettingsRenderer

/** Stable renderer field key; the underlying preference is still NewLineKey. */
public enum class PreferencesChoiceField { InputKeys }

/**
 * Shared General page: terminal sidebar widths where supported, and the canonical input key pair.
 * The renderer owns fields/menus only. No implicit resize, refresh, child close or key-write mirror.
 */
@Composable
public expect fun ApplicationPreferencesContent(
    viewModel: ApplicationPreferencesViewModel,
    renderer: SettingsRenderer,
    showSidebarWidths: Boolean = true,
    onRequestClearLocalBrowserData: (() -> Unit)? = null,
): Unit
