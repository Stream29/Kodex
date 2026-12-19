@file:OptIn(kotlin.js.ExperimentalWasmJsInterop::class)

package io.github.stream29.kodex.app.ui

import androidx.compose.runtime.*
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.stream29.kodex.app.ui.browser.BrowserTheme
import kotlin.js.JsAny
import kotlin.js.js

internal enum class BrowserDensity(
    val minHeight: Dp,
    val verticalPadding: Dp,
    val itemSpacing: Dp,
    val fontSizePx: Int,
    val lineHeightPx: Int,
) {
    Desktop(26.dp, 2.dp, 0.dp, 14, 20),
    Relaxed(32.dp, 4.dp, 2.dp, 16, 24),
}

internal val LocalBrowserDensity = compositionLocalOf { BrowserDensity.Desktop }

@Composable
internal fun BrowserUiTheme(content: @Composable () -> Unit): Unit =
    BrowserUiTheme(observeBrowserDensity(), content)

@Composable
internal fun BrowserUiTheme(profile: BrowserDensity, content: @Composable () -> Unit): Unit = BrowserTheme {
    CompositionLocalProvider(LocalBrowserDensity provides profile) {
        WithUiEditorSurface(content)
    }
}

@Composable
private fun observeBrowserDensity(): BrowserDensity {
    val query = remember { densityQuery() }
    var relaxed by remember { mutableStateOf(isRelaxed(query)) }
    DisposableEffect(Unit) {
        val listener: () -> Unit = { relaxed = isRelaxed(query) }
        val registered = listen(query, listener)
        listener()
        onDispose { unlisten(query, registered) }
    }
    return if (relaxed) BrowserDensity.Relaxed else BrowserDensity.Desktop
}

private fun densityQuery(): JsAny? =
    js("globalThis.matchMedia?.('(max-width: 640px), (pointer: coarse)') ?? null")

private fun isRelaxed(query: JsAny?): Boolean = js("""
    !!query?.matches || /iPhone|iPad|iPod/.test(globalThis.navigator?.userAgent ?? '') ||
        (globalThis.navigator?.platform === 'MacIntel' && navigator.maxTouchPoints > 1)
""")

// Keep the JS adapter itself: converting the Kotlin callback twice can produce distinct functions.
private fun listen(query: JsAny?, listener: () -> Unit): JsAny =
    js("(() => { query?.addEventListener('change', listener); return listener; })()")

private fun unlisten(query: JsAny?, listener: JsAny): Unit =
    js("query?.removeEventListener('change', listener)")
