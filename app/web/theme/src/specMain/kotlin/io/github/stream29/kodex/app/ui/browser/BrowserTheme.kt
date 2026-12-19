package io.github.stream29.kodex.app.ui.browser

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily

/** Adjacent focus strokes contrasting with the surrounding surface and primary fill, respectively. */
public data class BrowserPrimaryFocusColors(public val outer: Color, public val inner: Color)

/** Contrast pair for the current browser theme. */
@Composable
public expect fun browserPrimaryFocusColors(): BrowserPrimaryFocusColors

/** Browser theme with packaged Chinese glyph fallback; mounts content only after fonts are ready. */
@Composable
public expect fun BrowserTheme(content: @Composable () -> Unit): Unit

/** Packaged monospace typeface with CJK fallback once [BrowserTheme] has mounted. */
@Composable
public expect fun browserMonospaceFontFamily(): FontFamily

/** Packaged typefaces registered asynchronously for browser-native input elements after Compose fonts are ready. */
public const val BrowserInputFontFamily: String =
    "'Kodex Browser SC', 'Kodex Browser Math', 'Kodex Symbols', 'Kodex Symbols 2', " +
        "'Apple Color Emoji', 'Segoe UI Emoji', 'Noto Color Emoji', 'Kodex Emoji', sans-serif"
