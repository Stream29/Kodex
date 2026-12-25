package io.github.stream29.kodex.openai.modelcatalog

import io.github.stream29.kodex.openai.ModelCatalogRefreshResult
import io.github.stream29.kodex.openai.ModelCatalogStatus
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import kotlinx.coroutines.flow.StateFlow

/**
 * Observable model metadata used by Agent composition and configuration.
 *
 * [models] is the current published snapshot; successful provider refreshes
 * replace it. [status] projects read-only diagnostics from the same in-memory
 * single-account catalog state. Callers may [resolve] a requested model
 * against [models] or trigger an explicit [refresh] for the currently selected
 * account. Catalog refresh work is owned by this component, while the injected
 * client remains owned by its caller.
 *
 * An authentication-aware catalog refreshes when authentication changes and
 * cancels obsolete automatic requests. Changing accounts or becoming unavailable
 * discards the previous account's remote metadata and diagnostics before
 * fetching a new catalog. A failed refresh retains a snapshot only for the
 * same account; otherwise the implementation's initial fallback remains
 * available.
 */
public interface OpenAiModelCatalogStore : AutoCloseable {
    /** Latest atomically published model snapshot in provider order. */
    public val models: StateFlow<List<ModelInfo>>

    /** Read-only diagnostic status projected from the same active catalog state. */
    public val status: StateFlow<ModelCatalogStatus>

    /**
     * Triggers or joins a refresh for the currently selected account, respecting
     * manual cooldown and upstream `Retry-After` directives. A `Succeeded` result
     * guarantees the refreshed snapshot is already published in [models].
     */
    public suspend fun refresh(): ModelCatalogRefreshResult

    /**
     * Resolves the exact current remote or configured LLM member, without user overrides.
     * @throws NoSuchElementException if the slug is not an active LLM member.
     */
    public fun resolve(model: OpenAiModelId): ModelInfo

    /** Stops catalog-owned refresh work without closing the injected client. */
    override fun close()
}
