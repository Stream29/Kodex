package io.github.stream29.kodex.cli.modelcatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.modelcatalog.ModelCatalogSettingsState
import io.github.stream29.kodex.app.modelcatalog.ModelCatalogSettingsViewModel

/**
 * Model catalog source, verification diagnostics, and manual refresh control rendered inside
 * Settings -> OpenAI -> Account.
 */
@Composable
public expect fun ModelCatalogStatusComponent(viewModel: ModelCatalogSettingsViewModel): Unit

/** Pure projection renderer for [ModelCatalogSettingsState]. */
@Composable
public expect fun ModelCatalogStatusContent(
    state: ModelCatalogSettingsState,
    onRefresh: () -> Unit,
): Unit
