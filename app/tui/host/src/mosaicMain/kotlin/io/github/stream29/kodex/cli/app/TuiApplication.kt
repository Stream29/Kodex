package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import com.jakewharton.mosaic.runMosaic
import com.jakewharton.mosaic.terminal.MouseTracking
import com.jakewharton.mosaic.terminal.TerminalScreen
import io.github.stream29.kodex.app.application.contract.FrontendToastSeverity
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

public actual suspend fun runTuiApplication(application: KodexApplication) {
    try {
        runMosaic(mouseTracking = MouseTracking.AnyEvents, screen = TerminalScreen.Alternate) {
            LaunchedEffect(application) {
                val reason = application.authenticationExpired.filterNotNull().first()
                application.toastHost.show(
                    "Authentication expired. Run `kodex config login`, then restart this TUI.\n$reason",
                    FrontendToastSeverity.Error, persistent = true, key = "auth-expired",
                )
            }
            // The HTTP frontend reports subscription interruptions through the shared toast host
            // and Agent status, not through a workspace-wide connection state.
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
    } finally {
        resetTerminalTitle()
    }
}
