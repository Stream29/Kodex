package io.github.stream29.kodex.app.web.renderer.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf

internal val LocalAdaptiveEditor = staticCompositionLocalOf { false }
internal val LocalMinimumAdaptiveLines = staticCompositionLocalOf { 1 }
internal val LocalBorderlessEditor = staticCompositionLocalOf { false }
internal val LocalEditorFocusChanged = staticCompositionLocalOf<((Boolean) -> Unit)?> { null }
internal val LocalBrowserEditorError = compositionLocalOf<String?> { null }

@Composable
internal fun WithBrowserEditorError(error: String?, content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalBrowserEditorError provides error, content = content)
}

@Composable
internal fun WithAdaptiveEditor(
    minimumLines: Int = 1,
    borderless: Boolean = false,
    onFocusChanged: ((Boolean) -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(
        LocalAdaptiveEditor provides true,
        LocalMinimumAdaptiveLines provides minimumLines.coerceAtLeast(1),
        LocalBorderlessEditor provides borderless,
        LocalEditorFocusChanged provides onFocusChanged,
        content = content,
    )
}
