package io.github.stream29.kodex.app.web.renderer.ui

import io.github.stream29.kodex.frontend.component.widgets.ui.WithUiRenderer

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.ui.compose.DirectionalFocusBoundary

@Composable
public actual fun WithBrowserComponentRenderers(content: @Composable () -> Unit) {
    WithUiRenderer(BrowserUiRenderer) {
        DirectionalFocusBoundary(content)
    }
}
