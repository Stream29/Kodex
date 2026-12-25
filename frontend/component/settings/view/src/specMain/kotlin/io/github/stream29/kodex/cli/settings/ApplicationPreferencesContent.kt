package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.applicationpreferences.ApplicationPreferencesViewModel
import io.github.stream29.kodex.frontend.component.widgets.ui.SettingsRenderer

/** Client-local sidebar widths in Profile. */
@Composable
public expect fun ApplicationPreferencesContent(
    viewModel: ApplicationPreferencesViewModel,
    renderer: SettingsRenderer,
    showSidebarWidths: Boolean = true,
): Unit
