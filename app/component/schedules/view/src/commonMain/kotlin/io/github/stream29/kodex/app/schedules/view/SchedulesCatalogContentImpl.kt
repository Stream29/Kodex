package io.github.stream29.kodex.app.schedules.view

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel

@Composable
public actual fun SchedulesCatalogContent(
    viewModel: SchedulesCatalogViewModel,
    render: @Composable (SchedulesCatalogState, SchedulesCatalogViewModel) -> Unit,
) {
    key(viewModel) { render(viewModel.state.collectAsState().value, viewModel) }
}
