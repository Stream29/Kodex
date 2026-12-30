package io.github.stream29.kodex.cli.app

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import com.jakewharton.mosaic.runMosaic
import com.jakewharton.mosaic.terminal.MouseTracking
import com.jakewharton.mosaic.terminal.TerminalScreen
import io.github.stream29.kodex.cli.settings.LocalClientSignOut
import io.github.stream29.kodex.cli.settings.LocalClientSignOutAction
import io.github.stream29.kodex.cli.settings.LocalClientSignOutState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job

public actual suspend fun runTuiApplication(
    application: KodexApplication,
    localSignInNotice: String?,
    signOut: (suspend () -> TuiSignOutResult)?,
): TuiSignOutResult? {
    val initialIdentity = application.viewModel.identity.value
    var issued = false
    val onIssued: () -> Unit = { issued = true }
    return AutoCloseable { if (issued) resetTerminalTitle() }.use {
        coroutineScope {
            var result: TuiSignOutResult? = null
            lateinit var mosaic: Job
            var signOutJob: Job? = null
            val state = MutableStateFlow(LocalClientSignOutState())
            val action = localSignInNotice?.let { notice ->
                val confirm: (() -> Unit)? = signOut?.let { runSignOut ->
                    {
                        val previous = state.value
                        if (!previous.pending && state.compareAndSet(previous, LocalClientSignOutState(pending = true))) {
                            signOutJob = launch {
                                val completed = try {
                                    runSignOut()
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    state.value = LocalClientSignOutState(
                                        error = "Could not clear the saved login. Check that the local configuration is valid and writable, then retry.",
                                    )
                                    return@launch
                                }
                                result = completed
                                mosaic.cancel()
                            }
                        }
                    }
                }
                LocalClientSignOut(notice, confirm, state)
            }
            val expiry = launch {
                val reason = application.authenticationExpired.filterNotNull().first()
                val current = application.viewModel.identity.value
                val guidance = if (initialIdentity.userId == current.userId && initialIdentity.tenantId == current.tenantId &&
                    initialIdentity.role != current.role
                ) {
                    "Your role changed. Try reopening the workspace with `kodex tui`."
                } else {
                    "The workspace session ended. If your role changed, try reopening it with `kodex tui`."
                }
                error(
                    "$guidance\nIf authentication is still required, update the credentials you use. " +
                        "For a saved login, run `kodex config login`. This won’t replace a token set in the environment.\n$reason",
                )
            }
            try {
                mosaic = launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                    runMosaic(mouseTracking = MouseTracking.AnyEvents, screen = TerminalScreen.Alternate) {
                        val toasts by application.toasts.collectAsState()
                        CompositionLocalProvider(
                            LocalClientSignOutAction provides action,
                            LocalOnTerminalTitleIssued provides onIssued,
                        ) {
                            SessionTreeCliScreen(
                                viewModel = application.viewModel,
                                newLineKey = application.newLineKey,
                                sidebarSettings = application.sidebarSettings,
                                onOperationFailure = application.reportUnhandledError,
                                toasts = toasts,
                                dismissToast = application::dismissToast,
                            )
                        }
                    }
                }
                mosaic.join()
                signOutJob?.join()
            } finally {
                expiry.cancel()
            }
            result
        }
    }
}
