package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Called synchronously once after each agent-count title write returns normally.
 * This does not confirm that the terminal accepted the title. Providers must keep
 * the callback stable for the run and must not throw. Writes proceed without a
 * provider. Notifications are never replayed and clearing the title emits none.
 */
public val LocalOnTerminalTitleIssued: ProvidableCompositionLocal<(() -> Unit)?> =
    staticCompositionLocalOf { null }

/** Writes an empty title without restoring the previous title. */
public expect fun resetTerminalTitle(): Unit
