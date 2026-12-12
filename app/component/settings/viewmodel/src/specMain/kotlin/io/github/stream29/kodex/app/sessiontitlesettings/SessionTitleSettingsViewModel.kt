package io.github.stream29.kodex.app.sessiontitlesettings

import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import kotlinx.coroutines.flow.StateFlow

/**
 * Read-only independent sources for session title generation settings.
 * Each typed write captures its exact field baseline/payload synchronously into the shared queue
 * (returning true on queue admission, false on rejection), follows existing conflict rules and merges
 * unrelated fields. No title generation/renaming occurs here.
 */
public interface SessionTitleSettingsDependencies {
    public val settings: StateFlow<SessionTitleSettings>
    public val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>

    /**
     * Null disables automatic session titles.
     * @throws Exception Unexpected admission failure.
     */
    public fun setProviderId(expected: String?, providerId: String?)

    /** @throws Exception Unexpected admission failure. */
    public fun setModel(expected: OpenAiModelId, model: OpenAiModelId)

    /** @throws Exception Unexpected admission failure. */
    public fun setReasoningEffort(
        expected: ReasoningEffort,
        reasoningEffort: ReasoningEffort,
    )

    public fun reportFailure(failure: Throwable): Unit
    public fun dismissFailure(): Unit
}

/**
 * Title generation controls: provider, model, and reasoning effort.
 * [modelOptions] dynamically reflects the selected provider's [ProviderCatalogEntry.models] plus [effectiveModel],
 * first-occurrence distinct; unavailable current models remain visible/selectable.
 */
public data class SessionTitleSettingsState(
    public val providerId: String? = null,
    public val providerOptions: List<ProviderSummary> = emptyList(),
    public val selectedProviderUnavailable: Boolean = false,
    public val effectiveModel: OpenAiModelId,
    public val modelOptions: List<OpenAiModelId>,
    public val reasoningEffort: ReasoningEffort,
    public val closed: Boolean = false,
) {
    public val reasoningOptions: List<ReasoningEffort>
        get() = listOf(
            ReasoningEffort.None, ReasoningEffort.Minimal, ReasoningEffort.Low,
            ReasoningEffort.Medium, ReasoningEffort.High, ReasoningEffort.XHigh, ReasoningEffort.Max,
        )
}

/**
 * Dispatcher-confined synchronous commands, no optimistic settings publication.
 */
public interface SessionTitleSettingsViewModel : AutoCloseable {
    public val state: StateFlow<SessionTitleSettingsState>

    /**
     * Null disables generation; switching to a provider whose catalog omits
     * the current effective model also admits that provider's first catalog model.
     * @throws kotlinx.coroutines.CancellationException Admission was cancelled.
     */
    public fun setProviderId(providerId: String?): Unit

    /**
     * The selected model is retained even outside the catalog.
     * @throws kotlinx.coroutines.CancellationException Admission was cancelled.
     */
    public fun setModel(model: OpenAiModelId): Unit

    /**
     * No catalog filtering.
     * @throws kotlinx.coroutines.CancellationException Admission was cancelled.
     */
    public fun setReasoningEffort(reasoningEffort: ReasoningEffort): Unit

    /** Acknowledge shared failure; no-op when closed. */
    public fun dismissFailure(): Unit

    public override fun close(): Unit
}
