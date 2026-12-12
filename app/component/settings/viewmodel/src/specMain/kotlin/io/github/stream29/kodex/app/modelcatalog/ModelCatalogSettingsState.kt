package io.github.stream29.kodex.app.modelcatalog

import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogStatus
import kotlin.time.Instant

public data class ModelCatalogSettingsState(
    public val status: ModelCatalogStatus? = null,
    public val loadingStatus: Boolean = false,
    public val statusLoadFailed: Boolean = false,
    public val refreshing: Boolean = false,
    public val lastRefreshOutcome: ModelCatalogRefreshOutcome? = null,
    public val retryAfterAt: Instant? = null,
    public val closed: Boolean = false,
    public val statusLoadDiagnostic: String? = null,
) {
    public val refreshEnabled: Boolean
        get() = !closed && !loadingStatus && !refreshing && status?.refreshing != true
}
