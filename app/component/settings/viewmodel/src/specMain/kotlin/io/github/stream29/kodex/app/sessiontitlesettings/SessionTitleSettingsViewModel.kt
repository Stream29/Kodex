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
    public val defaultModel: OpenAiModelId
    public val operationFailure: StateFlow<Boolean>

    /** @throws Exception Unexpected admission failure. */
    public fun setEnabled(expected: Boolean, enabled: Boolean): Boolean

    /**
     * Null means automatic/default provider resolution.
     * @throws Exception Unexpected admission failure.
     */
    public fun setProviderId(expected: String?, providerId: String?): Boolean

    /**
     * Null means canonical default, not a missing/invalid model.
     * @throws Exception Unexpected admission failure.
     */
    public fun setModel(expected: OpenAiModelId?, model: OpenAiModelId?): Boolean

    /** @throws Exception Unexpected admission failure. */
    public fun setReasoningEffort(
        expected: ReasoningEffort,
        reasoningEffort: ReasoningEffort,
    ): Boolean

    public fun reportFailure(failure: Throwable): Unit
    public fun dismissFailure(): Unit
}

/**
 * Render Title generation: Automatic session title, Title provider, Title model, Title reasoning, in that order.
 * [modelOptions] dynamically reflects the selected provider's [ProviderCatalogEntry.models] plus [effectiveModel],
 * first-occurrence distinct; unavailable current models remain visible/selectable.
 */
public data class SessionTitleSettingsState(
    public val enabled: Boolean,
    public val providerId: String? = null,
    public val providerOptions: List<ProviderSummary> = emptyList(),
    public val selectedProviderUnavailable: Boolean = false,
    public val effectiveModel: OpenAiModelId,
    public val modelOptions: List<OpenAiModelId>,
    public val reasoningEffort: ReasoningEffort,
    public val operationFailure: Boolean = false,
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

    /** @throws kotlinx.coroutines.CancellationException Admission was cancelled. */
    public fun setEnabled(enabled: Boolean): Unit

    /**
     * null restores default provider resolution; switching to a provider whose catalog omits
     * the current effective model also admits that provider's first catalog model.
     * @throws kotlinx.coroutines.CancellationException Admission was cancelled.
     */
    public fun setProviderId(providerId: String?): Unit

    /**
     * null restores canonical default; any nonnull model is retained, even outside the catalog.
     * @throws kotlinx.coroutines.CancellationException Admission was cancelled.
     */
    public fun setModel(model: OpenAiModelId?): Unit

    /**
     * No catalog filtering or enabled-state rejection.
     * @throws kotlinx.coroutines.CancellationException Admission was cancelled.
     */
    public fun setReasoningEffort(reasoningEffort: ReasoningEffort): Unit

    /** Acknowledge shared failure; no-op when closed. */
    public fun dismissFailure(): Unit

    public override fun close(): Unit
}
