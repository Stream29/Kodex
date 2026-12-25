package io.github.stream29.kodex.app.schedules.view

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.schedules.ScheduleDialogHandle
import io.github.stream29.kodex.app.schedules.ScheduleDialogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState

/**
 * Shared schedule dialog host that reuses [catalogState] from [SchedulesCatalogContent],
 * observes a single in-flight receipt on [handle], and synchronizes dismissal with the caller.
 */
@Composable
public expect fun ScheduleDialogHost(
    handle: ScheduleDialogHandle,
    catalogState: SchedulesCatalogState,
    onClosed: () -> Unit,
    render: @Composable (dialogState: ScheduleDialogState, onDismiss: () -> Unit) -> Unit,
)
