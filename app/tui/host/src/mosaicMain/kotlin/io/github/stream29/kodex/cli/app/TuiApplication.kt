package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.jakewharton.mosaic.runMosaic
import com.jakewharton.mosaic.terminal.MouseTracking
import com.jakewharton.mosaic.terminal.TerminalScreen
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

public actual suspend fun runTuiApplication(application: KodexApplication): Unit = coroutineScope {
    var renderFailure: Throwable? = null
    val expiry = launch {
        val reason = application.authenticationExpired.filterNotNull().first()
        error("Authentication expired. Run `kodex config login`, then restart this TUI.\n$reason")
    }
    try {
        runMosaic(mouseTracking = MouseTracking.AnyEvents, screen = TerminalScreen.Alternate) {
            val toasts by application.toasts.collectAsState()
            SessionTreeCliScreen(
                viewModel = application.viewModel,
                newLineKey = application.newLineKey,
                sidebarSettings = application.sidebarSettings,
                onOperationFailure = application.reportUnhandledError,
                toasts = toasts,
                dismissToast = application::dismissToast,
            )
        }
    } catch (failure: Throwable) {
        renderFailure = failure
        throw failure
    } finally {
        expiry.cancel()
        try {
            resetTerminalTitle()
        } catch (cleanupFailure: Throwable) {
            val primary = renderFailure ?: throw cleanupFailure
            if (primary !== cleanupFailure) primary.addSuppressed(cleanupFailure)
        }
    }
}
