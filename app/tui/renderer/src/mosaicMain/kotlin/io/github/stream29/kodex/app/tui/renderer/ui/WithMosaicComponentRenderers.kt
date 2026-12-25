package io.github.stream29.kodex.app.tui.renderer.ui

import io.github.stream29.kodex.frontend.component.widgets.ui.WithUiRenderer

import androidx.compose.runtime.Composable

@Composable
public actual fun WithMosaicComponentRenderers(content: @Composable () -> Unit) {
    WithUiRenderer(MosaicUiRenderer, content)
}
