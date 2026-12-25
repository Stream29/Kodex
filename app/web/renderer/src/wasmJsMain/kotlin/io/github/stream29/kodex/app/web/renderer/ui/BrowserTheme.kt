package io.github.stream29.kodex.app.web.renderer.ui

import io.github.stream29.kodex.frontend.component.widgets.ui.WithUiEditorSurface

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.luminance
import io.github.stream29.kodex.app.ui.browser.BrowserTheme

@Composable
internal fun BrowserUiTheme(content: @Composable () -> Unit): Unit = BrowserTheme {
    WithUiEditorSurface(content)
}

internal val ColorScheme.isDarkSurface: Boolean get() = surface.luminance() < 0.5f
