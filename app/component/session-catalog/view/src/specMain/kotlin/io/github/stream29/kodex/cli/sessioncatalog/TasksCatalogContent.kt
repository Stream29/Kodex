package io.github.stream29.kodex.cli.sessioncatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
import io.github.stream29.kodex.app.sessioncatalog.contract.TasksCatalogViewModel

/** Flat Tasks groups with the same menu, exact row identity and filter semantics as Sessions. */
@Composable
public expect fun TasksCatalogContent(
    viewModel: TasksCatalogViewModel,
    selected: SessionRef?,
    renderer: SessionGroupsRenderer,
    onFailure: (Throwable) -> Unit,
)
