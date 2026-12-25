package io.github.stream29.kodex.app.sessiontitlesettings

import io.github.stream29.kodex.app.settings.contract.PendingResponsesChoice
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderSummary
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import kotlinx.coroutines.flow.StateFlow

/**
 * Read-only independent sources for session title generation settings.
 * Each write captures the complete title baseline and replacement synchronously. The host
 * queue merges unrelated settings but never merges two different title bindings.
 */
public interface SessionTitleSettingsDependencies {
    public val settings: StateFlow<SessionTitleSettings>
    public val providerCatalogs: StateFlow<List<ProviderCatalogEntry>>

    public fun setSettings(expected: SessionTitleSettings, requested: SessionTitleSettings): Unit

    public fun reportFailure(failure: Throwable): Unit
    public fun dismissFailure(): Unit
}

/**
 * Title generation controls: provider, model, and reasoning effort.
 * Saved values are display-only if withdrawn. [pendingResponses] is never persisted without
 * a complete valid provider, model, and effort.
 */
public data class SessionTitleSettingsState(
    public val providerId: String? = null,
    public val providerOptions: List<ProviderSummary> = emptyList(),
    public val selectedProviderUnavailable: Boolean = false,
    public val effectiveModel: OpenAiModelId,
    public val modelOptions: List<OpenAiModelId>,
    public val reasoningEffort: ReasoningEffort,
    public val closed: Boolean = false,
    public val reasoningOptions: List<ReasoningEffort> = emptyList(),
    public val pendingResponses: PendingResponsesChoice? = null,
    public val autoBindFirstResponses: Boolean = false,
    public val modelLabels: Map<OpenAiModelId, String> = emptyMap(),
    public val configuredModelIds: Set<OpenAiModelId> = emptySet(),
    public val catalogDiagnostic: String? = null,
    public val configuredModelHint: String? = null,
)

/**
 * Dispatcher-confined synchronous commands, no optimistic settings publication.
 */
public interface SessionTitleSettingsViewModel : AutoCloseable {
    public val state: StateFlow<SessionTitleSettingsState>

    /**
     * Null disables generation. A switch resolves the complete title binding once.
     * @throws kotlinx.coroutines.CancellationException Admission was cancelled.
     */
    public fun setProviderId(providerId: String?): Unit

    /**
     * Selects an exact catalog model and its default effort, or stages it for an explicit effort.
     * @throws kotlinx.coroutines.CancellationException Admission was cancelled.
     */
    public fun setModel(model: OpenAiModelId): Unit

    /**
     * Completes a pending model choice or changes the effort of the current binding.
     * @throws kotlinx.coroutines.CancellationException Admission was cancelled.
     */
    public fun setReasoningEffort(reasoningEffort: ReasoningEffort): Unit

    /** Explicitly discards any staged title model choice without modifying persisted settings. */
    public fun cancelPending(): Unit

    /** Acknowledge shared failure; no-op when closed. */
    public fun dismissFailure(): Unit

    public override fun close(): Unit
}
