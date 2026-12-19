package io.github.stream29.kodex.app.ui.browser

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily

/** Adjacent focus strokes contrasting with the surrounding surface and primary fill, respectively. */
public data class BrowserPrimaryFocusColors(public val outer: Color, public val inner: Color)

/** Contrast pair for the current browser theme. */
@Composable
public expect fun browserPrimaryFocusColors(): BrowserPrimaryFocusColors

/** Browser theme with packaged MiSans VF and glyph fallbacks; mounts content only after fonts are ready. */
@Composable
public expect fun BrowserTheme(content: @Composable () -> Unit): Unit

/** Packaged monospace typeface with MiSans VF and symbol fallback once [BrowserTheme] has mounted. */
@Composable
public expect fun browserMonospaceFontFamily(): FontFamily

/** Resolves the bundled MiSans license document URL for the current web host. */
public expect fun browserMiSansLicenseUrl(): String

/** Default Regular `wght` variation axis value of the packaged MiSans VF font (Compose Normal 400 slot). */
public const val MiSansRegularWeight: Int = 330

/**
 * Packaged typefaces registered asynchronously for browser-native input elements after Compose fonts are ready.
 * `'Kodex Browser SC'` maps to the packaged MiSans VF (`wght` 150..700).
 */
public const val BrowserInputFontFamily: String =
    "'Kodex Browser SC', 'Kodex Browser Math', 'Kodex Symbols', 'Kodex Symbols 2', " +
        "'Apple Color Emoji', 'Segoe UI Emoji', 'Noto Color Emoji', 'Kodex Emoji', sans-serif"

/**
 * Packaged monospace input font stack using a dedicated Regular-locked MiSans VF fallback alias
 * (`'Kodex Browser SC Regular'`, registered with `weight: "400"` and `variationSettings: '"wght" 330'`)
 * so monospace editors keep `font-weight: 400; font-variation-settings: normal` without overriding monospace weights.
 */
public const val BrowserMonoInputFontFamily: String =
    "monospace, 'Kodex Browser SC Regular', 'Kodex Browser Math', 'Kodex Symbols', 'Kodex Symbols 2', " +
        "'Apple Color Emoji', 'Segoe UI Emoji', 'Noto Color Emoji', 'Kodex Emoji', sans-serif"
