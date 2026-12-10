package io.github.stream29.kodex.app.settings

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.app.settings.contract.*
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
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

    private fun project(
        revision: Long,
        value: KodexNewSessionSettings,
        pending: PendingDefaultEnvironment? = null,
    ): NewSessionSettingsState {
        val llmEntries = dependencies.providerCatalogs.value.llmCatalogs()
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
            acpClients = acpProvidersForEnvironment(
                if (pending == null) value.defaultEnvironmentId else pending.environmentId,
                dependencies.acpClients?.value.orEmpty(),
                dependencies.environments?.value.orEmpty(),
            ),
            pendingEnvironment = pending,
        )
    }

    override fun updateDefaultEnvironment(expectedRevision: Long, environmentId: String?) {
        edit(expectedRevision) { snapshot ->
            val current = snapshot.settings
            if (environmentId == snapshot.effectiveEnvironmentId) return@edit
            if (environmentId != null && dependencies.environments?.value?.none {
                    it.environmentId.value == environmentId && it.status != EnvironmentStatus.Revoked
                } != false
            ) return@edit
            if (current.providerConfig is AgentProviderConfig.Acp) {
                setPending(snapshot, if (environmentId == current.defaultEnvironmentId) null else PendingDefaultEnvironment(environmentId))
            } else {
                dependencies.admitExecutionDefaults(current, environmentId, current.providerConfig)
            }
        }
    }

    override fun selectAcpClient(expectedRevision: Long, clientConfigId: String) {
        edit(expectedRevision) { snapshot ->
            val client = snapshot.acpClients.firstOrNull { it.id == clientConfigId && it.online } ?: return@edit
            val current = snapshot.settings.providerConfig as? AgentProviderConfig.Acp
            saveProvider(snapshot, current?.takeIf { it.clientConfigId == client.id }
                ?: AgentProviderConfig.Acp(client.id, client.defaults))
        }
    }

    private fun saveProvider(snapshot: NewSessionSettingsState, provider: AgentProviderSelection) {
        val current = snapshot.settings
        if (snapshot.pendingEnvironment == null && current.providerConfig == provider) return
        if (dependencies.admitExecutionDefaults(current, snapshot.effectiveEnvironmentId, provider)) {
            setPending(snapshot, null)
        }
    }

    private fun setPending(snapshot: NewSessionSettingsState, pending: PendingDefaultEnvironment?) {
        if (snapshot.pendingEnvironment == pending) return
        val canonical = dependencies.defaults.value
        mutableState.value = project(snapshot.revision + 1, canonical, pending.takeIf { canonical == snapshot.settings })
    }

    private fun refresh() {
        val previous = mutableState.value
        val value = dependencies.defaults.value
        val unchanged = value == previous.settings
        mutableState.value = project(
            previous.revision + if (unchanged) 0 else 1,
            value,
            previous.pendingEnvironment.takeIf { unchanged },
        )
    }

    private fun edit(revision: Long, admission: (NewSessionSettingsState) -> Unit) {
        if (!active) return
        // Do not admit against an old projection if a source changed before its collector ran.
        refresh()
        val snapshot = mutableState.value
        if (snapshot.revision != revision) return
        try {
            admission(snapshot)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            dependencies.reportFailure(failure)
        }
    }

    override fun updateProvider(expectedRevision: Long, providerId: String?) {
        edit(expectedRevision) { snapshot ->
            val current = snapshot.settings.providerConfig as? AgentProviderSelection.Responses
            if (providerId == null) {
                if (current != null) saveProvider(snapshot, current.copy(providerId = null))
                return@edit
            }
            val id = providerId.trim().takeIf(String::isNotEmpty) ?: return@edit
            val target = dependencies.providerCatalogs.value.llmCatalogs().firstOrNull { it.provider.id == id } ?: return@edit
            val responses = current ?: KodexNewSessionSettings().providerConfig as AgentProviderSelection.Responses
            saveProvider(snapshot, responses.copy(providerId = id, model = target.compatibleModel(responses.model)))
        }
    }

    override fun updateModel(expectedRevision: Long, model: OpenAiModelId) {
        edit(expectedRevision) { (it.settings.providerConfig as? AgentProviderSelection.Responses)?.let { current -> dependencies.admitModel(current.model, model) } }
    }

    override fun updateReasoningEffort(expectedRevision: Long, reasoningEffort: ReasoningEffort) {
        edit(expectedRevision) { (it.settings.providerConfig as? AgentProviderSelection.Responses)?.let { current -> dependencies.admitReasoningEffort(current.reasoningEffort, reasoningEffort) } }
    }

    override fun updateServiceTier(expectedRevision: Long, serviceTier: ServiceTier) {
        edit(expectedRevision) { (it.settings.providerConfig as? AgentProviderSelection.Responses)?.let { current -> dependencies.admitServiceTier(current.serviceTier, serviceTier) } }
    }

    override fun updateRequestUserInputMode(expectedRevision: Long, mode: RequestUserInputMode) {
        edit(expectedRevision) { dependencies.admitRequestUserInputMode(it.settings.requestUserInputMode, mode) }
    }

    override fun dismissOperationFailure() {
        if (active) dependencies.dismissFailure()
    }

    override fun hidePage() {
        if (active) setPending(mutableState.value, null)
    }

    override fun close() {
        if (closed) return
        closed = true
        setPending(mutableState.value, null)
        mutableState.value = mutableState.value.copy(active = false)
        owner.cancel()
    }
}
