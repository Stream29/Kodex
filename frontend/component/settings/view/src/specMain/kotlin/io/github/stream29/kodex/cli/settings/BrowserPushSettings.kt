package io.github.stream29.kodex.cli.settings

import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf
import io.github.stream29.kodex.app.settings.contract.BrowserPushSettings

public val LocalBrowserPushSettings: ProvidableCompositionLocal<BrowserPushSettings?> = staticCompositionLocalOf { null }
