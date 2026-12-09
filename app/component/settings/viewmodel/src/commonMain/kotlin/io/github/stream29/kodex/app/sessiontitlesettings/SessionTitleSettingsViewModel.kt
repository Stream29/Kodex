package io.github.stream29.kodex.app.sessiontitlesettings

import io.github.stream29.kodex.app.settings.admitBooleanWrite
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

public actual fun createSessionTitleSettingsViewModel(
    dependencies: SessionTitleSettingsDependencies,
    ownerScope: CoroutineScope,
): SessionTitleSettingsViewModel = DefaultSessionTitleSettingsViewModel(dependencies, ownerScope)

private class DefaultSessionTitleSettingsViewModel(
    private val dependencies: SessionTitleSettingsDependencies,
    ownerScope: CoroutineScope,
) : SessionTitleSettingsViewModel {
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private val mutable = MutableStateFlow(project())
    override val state: StateFlow<SessionTitleSettingsState> = mutable.asStateFlow()
    private val active: Boolean get() = owner.isActive && !mutable.value.closed

    init {
        scope.launch {
            combine(
                dependencies.settings,
                dependencies.providerCatalogs,
                dependencies.operationFailure,
            ) { _, _, _ -> Unit }
                .collect { if (active) mutable.value = project() }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    private fun project(): SessionTitleSettingsState {
        val settings = dependencies.settings.value
        val effective = settings.model ?: dependencies.defaultModel
        val llmEntries = dependencies.providerCatalogs.value
            .filter { ProviderCapability.Llm in it.provider.capabilities }
        val selectedEntry = if (settings.providerId != null) {
            llmEntries.firstOrNull { it.provider.id == settings.providerId }
        } else {
            llmEntries.firstOrNull()
        }
        return SessionTitleSettingsState(
            enabled = settings.enabled,
            providerId = settings.providerId,
            providerOptions = llmEntries.map { it.provider },
            selectedProviderUnavailable = settings.providerId != null && selectedEntry == null,
            effectiveModel = effective,
            modelOptions = (selectedEntry?.models.orEmpty().map { it.slug } + effective).distinct(),
            reasoningEffort = settings.reasoningEffort,
            operationFailure = dependencies.operationFailure.value,
        )
    }

    override fun setEnabled(enabled: Boolean) {
        if (!active) return
        val expected = dependencies.settings.value.enabled
        admitBooleanWrite(dependencies::reportFailure, "Session title admission rejected.") {
            dependencies.setEnabled(expected, enabled)
        }
    }

    override fun setProviderId(providerId: String?) {
        if (!active) return
        val normalized = providerId?.trim()?.takeIf(String::isNotEmpty)
        val current = dependencies.settings.value
        val expected = current.providerId
        admitBooleanWrite(dependencies::reportFailure, "Session title admission rejected.") {
            val admitted = dependencies.setProviderId(expected, normalized)
            if (admitted && normalized != null) {
                val targetModels = dependencies.providerCatalogs.value
                    .firstOrNull { it.provider.id == normalized && ProviderCapability.Llm in it.provider.capabilities }
                    ?.models
                    .orEmpty()
                val effective = current.model ?: dependencies.defaultModel
                if (targetModels.isNotEmpty() && targetModels.none { it.slug == effective }) {
                    dependencies.setModel(current.model, targetModels.first().slug)
                }
            }
            admitted
        }
    }

    override fun setModel(model: OpenAiModelId?) {
        if (!active) return
        val expected = dependencies.settings.value.model
        admitBooleanWrite(dependencies::reportFailure, "Session title admission rejected.") {
            dependencies.setModel(expected, model)
        }
    }

    override fun setReasoningEffort(reasoningEffort: ReasoningEffort) {
        if (!active) return
        val expected = dependencies.settings.value.reasoningEffort
        admitBooleanWrite(dependencies::reportFailure, "Session title admission rejected.") {
            dependencies.setReasoningEffort(expected, reasoningEffort)
        }
    }

    override fun dismissFailure() {
        if (active) dependencies.dismissFailure()
    }

    override fun close() {
        if (mutable.value.closed) return
        mutable.value = mutable.value.copy(closed = true)
        owner.cancel()
    }
}
