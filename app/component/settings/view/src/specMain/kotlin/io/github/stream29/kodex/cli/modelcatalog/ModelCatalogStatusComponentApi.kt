package io.github.stream29.kodex.cli.modelcatalog

import androidx.compose.runtime.Composable
import io.github.stream29.kodex.app.providerssettings.ProviderModelRefreshState
import io.github.stream29.kodex.openai.ModelCatalogStatus

/** The provider's published catalog status and independent manual refresh feedback. */
@Composable
public expect fun ModelCatalogStatusContent(
    status: ModelCatalogStatus,
    refreshState: ProviderModelRefreshState?,
    gemini: Boolean = false,
    connected: Boolean = true,
    activeExtraModelCount: Int = 0,
    onRefresh: () -> Unit,
): Unit
