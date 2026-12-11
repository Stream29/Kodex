package io.github.stream29.kodex.app.modelcatalog

import io.github.stream29.kodex.openai.ModelCatalogRefreshOutcome
import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogStatus
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

/** Host-owned model catalog status and refresh ports for the OpenAI Account settings section. */
public interface ModelCatalogSettingsDependencies {
    /** Reads the backend's current single-account model catalog diagnostics without triggering upstream work. */
    public suspend fun getStatus(): ModelCatalogStatus

    /** Requests an explicit model catalog refresh for the backend's currently selected OpenAI account. */
    public suspend fun refresh(): ModelCatalogRefreshResult

    /** Reports an unexpected transport or backend failure to the shared operation failure authority. */
    public fun reportFailure(failure: Throwable): Unit

    /** Acknowledges the shared failure without mutating catalog state. */
    public fun dismissFailure(): Unit
}

/** Read-only UI projection for the OpenAI Account model catalog section. */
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
    /** Disable manual refresh while closed or while a refresh request is already in flight. */
    public val refreshEnabled: Boolean
        get() = !closed && !loadingStatus && !refreshing && status?.refreshing != true
}

/**
 * Child ViewModel for the OpenAI Account model catalog diagnostics and manual refresh button.
 *
 * Opening or re-entering the OpenAI settings page calls [loadStatus] (read-only) and never
 * triggers [refresh]. Manual [refresh] calls ignore overlapping clicks while a refresh request
 * is in flight so a single button interaction dispatches one POST.
 */
public interface ModelCatalogSettingsViewModel : AutoCloseable {
    /** Current diagnostic and refresh UI state. */
    public val state: StateFlow<ModelCatalogSettingsState>

    /** Reads diagnostic status via `GET /api/models/status` without triggering an upstream fetch. */
    public fun loadStatus(): Unit

    /** Dispatches one explicit `POST /api/models/refresh` when idle. */
    public fun refresh(): Unit

    /** Idempotently closes this child and cancels in-flight UI waits without closing backend state. */
    override fun close(): Unit
}
