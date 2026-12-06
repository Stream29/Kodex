package io.github.stream29.kodex.app.schedules.view

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.schedules.SchedulesCatalogState
import io.github.stream29.kodex.app.schedules.SchedulesCatalogViewModel

/** Collects state without owning or closing the catalog. */
@Composable
public expect fun SchedulesCatalogContent(
    viewModel: SchedulesCatalogViewModel,
    render: @Composable (SchedulesCatalogState, SchedulesCatalogViewModel) -> Unit,
)
