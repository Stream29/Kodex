package io.github.stream29.kodex.app.sessiontitlesettings

import kotlinx.coroutines.CancellationException
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.models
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
            ) { _, _ -> Unit }
                .collect { if (active) mutable.value = project() }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    private fun project(): SessionTitleSettingsState {
        val settings = dependencies.settings.value
        val llmEntries = dependencies.providerCatalogs.value
            .filter { ProviderCapability.Llm in it.provider.capabilities }
        val selectedEntry = settings.providerId?.let { id -> llmEntries.firstOrNull { it.provider.id == id } }
        return SessionTitleSettingsState(
            providerId = settings.providerId,
            providerOptions = llmEntries.map { it.provider },
            selectedProviderUnavailable = settings.providerId != null && selectedEntry == null,
            effectiveModel = settings.model,
            modelOptions = (selectedEntry?.models.orEmpty().map { it.slug } + settings.model).distinct(),
            reasoningEffort = settings.reasoningEffort,
        )
    }

    override fun setProviderId(providerId: String?) {
        if (!active) return
        val normalized = providerId?.trim()?.takeIf(String::isNotEmpty)
        val current = dependencies.settings.value
        val expected = current.providerId
        write {
            dependencies.setProviderId(expected, normalized)
            if (normalized != null) {
                val targetModels = dependencies.providerCatalogs.value
                    .firstOrNull { it.provider.id == normalized && ProviderCapability.Llm in it.provider.capabilities }
                    ?.models
                    .orEmpty()
                if (targetModels.isNotEmpty() && targetModels.none { it.slug == current.model }) {
                    dependencies.setModel(current.model, targetModels.first().slug)
                }
            }
        }
    }

    override fun setModel(model: OpenAiModelId) {
        if (!active) return
        val expected = dependencies.settings.value.model
        write {
            dependencies.setModel(expected, model)
        }
    }

    override fun setReasoningEffort(reasoningEffort: ReasoningEffort) {
        if (!active) return
        val expected = dependencies.settings.value.reasoningEffort
        write {
            dependencies.setReasoningEffort(expected, reasoningEffort)
        }
    }

    private fun write(action: () -> Unit) {
        try {
            action()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            dependencies.reportFailure(failure)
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
