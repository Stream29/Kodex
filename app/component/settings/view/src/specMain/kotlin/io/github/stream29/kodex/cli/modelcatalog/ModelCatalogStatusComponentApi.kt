package io.github.stream29.kodex.cli.modelcatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.modelcatalog.ModelCatalogSettingsState

/** Pure projection renderer for [ModelCatalogSettingsState]. */
@Composable
public expect fun ModelCatalogStatusContent(
    state: ModelCatalogSettingsState,
    onRefresh: () -> Unit,
): Unit
