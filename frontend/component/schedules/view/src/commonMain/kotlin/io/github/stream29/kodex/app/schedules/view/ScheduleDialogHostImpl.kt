package io.github.stream29.kodex.app.schedules.view

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import io.github.stream29.kodex.app.schedules.ScheduleDialogHandle
import io.github.stream29.kodex.app.schedules.ScheduleDialogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState

@Composable
public actual fun ScheduleDialogHost(
    handle: ScheduleDialogHandle,
    catalogState: SchedulesCatalogState,
    onClosed: () -> Unit,
    render: @Composable (dialogState: ScheduleDialogState, onDismiss: () -> Unit) -> Unit,
) {
    key(handle) {
        val latestOnClosed = rememberUpdatedState(onClosed)
        val handleState by handle.state.collectAsState()
        val dialogState = remember(handle, catalogState, handleState) {
            handle.project(catalogState, handleState)
        }
        val onDismiss = remember(handle) {
            {
                if (handle.dismiss()) {
                    latestOnClosed.value()
                }
            }
        }
        val pendingAttempt = dialogState.pendingAttempt
        if (pendingAttempt != null) {
            LaunchedEffect(handle, pendingAttempt) {
                if (handle.awaitPending()) {
                    latestOnClosed.value()
                }
            }
        }
        val autoClose = dialogState.shouldAutoDismiss || dialogState.closed
        LaunchedEffect(handle, autoClose) {
            if (autoClose && handle.dismiss()) {
                latestOnClosed.value()
            }
        }
        if (dialogState.visible) {
            render(dialogState, onDismiss)
        }
    }
}
