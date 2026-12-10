package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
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
            combine(
                dependencies.defaults, dependencies.providerCatalogs,
                dependencies.environments ?: flowOf(emptyList()),
                dependencies.acpClients ?: flowOf(emptyList()),
            ) { _, _, _, _ -> Unit }.collect {
                if (active) refresh()
            }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    private fun project(revision: Long, value: KodexNewSessionSettings): NewSessionSettingsState {
        val llmEntries = dependencies.providerCatalogs.value
            .filter { ProviderCapability.Llm in it.provider.capabilities }
        val responses = value.providerConfig as? AgentProviderSelection.Responses
        val selectedId = responses?.providerId
        val selectedEntry = if (selectedId != null) {
            llmEntries.firstOrNull { it.provider.id == selectedId }
        } else {
            llmEntries.firstOrNull()
        }
        val modelOptions = responses?.let { (selectedEntry?.models.orEmpty().map { model -> model.slug } + it.model).distinct() }.orEmpty()
        return NewSessionSettingsState(
            revision = revision,
            settings = value,
            providerOptions = llmEntries.map { it.provider },
            modelOptions = modelOptions,
            selectedProviderUnavailable = selectedId != null && selectedEntry == null,
            environments = dependencies.environments?.value.orEmpty(),
            acpClients = dependencies.acpClients?.value.orEmpty(),
        )
    }

    override fun updateDefaultEnvironment(expectedRevision: Long, environmentId: String?) {
        edit(expectedRevision) { current ->
            if (current.providerConfig is AgentProviderConfig.Acp) return@edit false
            val id = environmentId?.takeIf(String::isNotBlank)
            if (id != null && dependencies.environments?.value?.none { it.environmentId.value == id } != false) return@edit false
            dependencies.admitExecutionDefaults(current, id, current.providerConfig)
        }
    }

    override fun updateDefaultAcpClient(expectedRevision: Long, clientConfigId: String?) {
        edit(expectedRevision) { current ->
            if (clientConfigId == null) {
                if (current.providerConfig is AgentProviderSelection.Responses) return@edit false
                dependencies.admitExecutionDefaults(current, current.defaultEnvironmentId, KodexNewSessionSettings().providerConfig)
            } else {
                val client = dependencies.acpClients?.value?.firstOrNull { it.id == clientConfigId } ?: return@edit false
                val previous = current.providerConfig as? AgentProviderConfig.Acp
                val next = previous?.takeIf { it.clientConfigId == client.id } ?: AgentProviderConfig.Acp(client.id)
                dependencies.admitExecutionDefaults(current, client.environmentId, next)
            }
        }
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
            val responses = current.providerConfig as? AgentProviderSelection.Responses ?: return@edit false
            val admitted = dependencies.admitProvider(responses.providerId, normalized)
            if (admitted && normalized != null) {
                val targetModels = dependencies.providerCatalogs.value
                    .firstOrNull { it.provider.id == normalized && ProviderCapability.Llm in it.provider.capabilities }
                    ?.models
                    .orEmpty()
                if (targetModels.isNotEmpty() && targetModels.none { it.slug == responses.model }) {
                    dependencies.admitModel(responses.model, targetModels.first().slug)
                }
            }
            admitted
        }
    }

    override fun updateModel(expectedRevision: Long, model: OpenAiModelId) {
        edit(expectedRevision) { (it.providerConfig as? AgentProviderSelection.Responses)?.let { current -> dependencies.admitModel(current.model, model) } == true }
    }

    override fun updateReasoningEffort(expectedRevision: Long, reasoningEffort: ReasoningEffort) {
        edit(expectedRevision) { (it.providerConfig as? AgentProviderSelection.Responses)?.let { current -> dependencies.admitReasoningEffort(current.reasoningEffort, reasoningEffort) } == true }
    }

    override fun updateServiceTier(expectedRevision: Long, serviceTier: ServiceTier) {
        edit(expectedRevision) { (it.providerConfig as? AgentProviderSelection.Responses)?.let { current -> dependencies.admitServiceTier(current.serviceTier, serviceTier) } == true }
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
