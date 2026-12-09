package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.openai.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

public actual fun createNewSessionDefaultsViewModel(
    dependencies: NewSessionDefaultsDependencies,
    ownerScope: CoroutineScope,
): NewSessionSettingsViewModel = DefaultNewSessionSettingsViewModel(dependencies, ownerScope)

private class DefaultNewSessionSettingsViewModel(
    private val dependencies: NewSessionDefaultsDependencies,
    ownerScope: CoroutineScope,
) : NewSessionSettingsViewModel {
    private val owner = SupervisorJob(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private var closed = false
    private val active get() = !closed && owner.isActive
    private val mutableState = MutableStateFlow(project(0, dependencies.defaults.value))
    override val state = mutableState.asStateFlow()
    override val operationFailure: StateFlow<Boolean> = dependencies.operationFailure

    init {
        scope.launch {
            combine(dependencies.defaults, dependencies.providerCatalogs) { _, _ -> Unit }.collect {
                if (active) refresh()
            }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    private fun project(revision: Long, value: KodexNewSessionSettings): NewSessionSettingsState {
        val llmEntries = dependencies.providerCatalogs.value
            .filter { ProviderCapability.Llm in it.provider.capabilities }
        val selectedEntry = if (value.providerId != null) {
            llmEntries.firstOrNull { it.provider.id == value.providerId }
        } else {
            llmEntries.firstOrNull()
        }
        val modelOptions = (selectedEntry?.models.orEmpty().map { it.slug } + value.model).distinct()
        return NewSessionSettingsState(
            revision = revision,
            settings = value,
            providerOptions = llmEntries.map { it.provider },
            modelOptions = modelOptions,
            selectedProviderUnavailable = value.providerId != null && selectedEntry == null,
        )
    }

    private fun refresh() {
        val previous = mutableState.value
        val value = dependencies.defaults.value
        mutableState.value = project(previous.revision + if (value == previous.settings) 0 else 1, value)
    }

    private fun edit(revision: Long, admission: (KodexNewSessionSettings) -> Boolean) {
        if (!active) return
        // Do not admit against an old projection if a source changed before its collector ran.
        refresh()
        val snapshot = mutableState.value
        if (snapshot.revision != revision) return
        try {
            admission(snapshot.settings)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            dependencies.reportFailure(failure)
        }
    }

    override fun updateProvider(expectedRevision: Long, providerId: String?) {
        val normalized = providerId?.trim()?.takeIf(String::isNotEmpty)
        edit(expectedRevision) { current ->
            val admitted = dependencies.admitProvider(current.providerId, normalized)
            if (admitted && normalized != null) {
                val targetModels = dependencies.providerCatalogs.value
                    .firstOrNull { it.provider.id == normalized && ProviderCapability.Llm in it.provider.capabilities }
                    ?.models
                    .orEmpty()
                if (targetModels.isNotEmpty() && targetModels.none { it.slug == current.model }) {
                    dependencies.admitModel(current.model, targetModels.first().slug)
                }
            }
            admitted
        }
    }

    override fun updateModel(expectedRevision: Long, model: OpenAiModelId) {
        edit(expectedRevision) { dependencies.admitModel(it.model, model) }
    }

    override fun updateReasoningEffort(expectedRevision: Long, reasoningEffort: ReasoningEffort) {
        edit(expectedRevision) { dependencies.admitReasoningEffort(it.reasoningEffort, reasoningEffort) }
    }

    override fun updateServiceTier(expectedRevision: Long, serviceTier: ServiceTier) {
        edit(expectedRevision) { dependencies.admitServiceTier(it.serviceTier, serviceTier) }
    }

    override fun updateRequestUserInputMode(expectedRevision: Long, mode: RequestUserInputMode) {
        edit(expectedRevision) { dependencies.admitRequestUserInputMode(it.requestUserInputMode, mode) }
    }

    override fun dismissOperationFailure() {
        if (active) dependencies.dismissFailure()
    }

    override fun close() {
        if (closed) return
        closed = true
        mutableState.value = mutableState.value.copy(active = false)
        owner.cancel()
    }
}
