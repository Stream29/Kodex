package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.availableServiceTiers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

public actual fun createRuntimeConfigurationViewModel(
    dependencies: RuntimeConfigurationDependencies,
    ownerScope: CoroutineScope,
): RuntimeConfigurationViewModel = DefaultRuntimeConfigurationViewModel(dependencies, ownerScope)

private class DefaultRuntimeConfigurationViewModel(
    private val dependencies: RuntimeConfigurationDependencies,
    ownerScope: CoroutineScope,
) : RuntimeConfigurationViewModel {
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private val initial = project(
        dependencies.runner.value, dependencies.providerCatalog.value, dependencies.executionConfigurationQueued.value,
        dependencies.effectiveEnvironmentId.value, dependencies.acpClients.value,
    )
    private val mutableState = MutableStateFlow(initial)
    private val mutableControls = MutableStateFlow(projectRuntimeMenuControls(initial))
    override val state: StateFlow<RuntimeConfigurationState> = mutableState.asStateFlow()
    override val controls: StateFlow<List<RuntimeMenuControl>> = mutableControls.asStateFlow()
    private val waits = mutableSetOf<Job>()
    private var applying = 0
    private val active: Boolean get() = owner.isActive && !mutableState.value.closed

    init {
        scope.launch {
            combine(
                dependencies.runner,
                dependencies.providerCatalog,
                dependencies.executionConfigurationQueued,
                dependencies.effectiveEnvironmentId,
                dependencies.acpClients,
                ::project,
            )
                .collect { projected -> if (active) publish(projected) }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    override suspend fun select(selection: RuntimeMenuSelection): RuntimeConfigurationResult =
        when (selection) {
            is RuntimeMenuSelection.ResponsesModel -> updateModelConfiguration(
                providerId = selection.providerId,
                model = selection.model,
                effort = selection.effort,
                tier = selection.tier,
            )
            is RuntimeMenuSelection.QuestionsMode -> submit {
                dependencies.updateRequestUserInputMode(selection.mode)
                RuntimeConfigurationResult.Applied
            }
            is RuntimeMenuSelection.AcpOption -> submit(configuration = true) {
                dependencies.applyAcpConfigOption(selection.configId, selection.value)
            }
            is RuntimeMenuSelection.AcpConfiguration -> submit(configuration = true) {
                dependencies.selectAcpConfiguration(selection.clientConfigId, selection.configOverrides)
            }
        }

    override suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        effort: ReasoningEffort,
        tier: ServiceTier,
    ): RuntimeConfigurationResult =
        submit(configuration = true) { dependencies.updateModelConfiguration(providerId, model, effort, tier) }

    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) {
        select(RuntimeMenuSelection.QuestionsMode(mode))
    }

    override suspend fun updateAcpConfigOption(configId: String, value: String) {
        select(RuntimeMenuSelection.AcpOption(configId, value))
    }

    // This scope is a child of the CALLER, not the observation owner. Tracking its job lets close
    // cancel only this local wait, without cancelling the caller's unrelated work or borrowed owner.
    private fun publish(state: RuntimeConfigurationState) {
        val projected = state.copy(
            pendingConfigurationLabel = configurationPendingLabel(state.executionConfigurationQueued, applying > 0),
        )
        mutableState.value = projected
        mutableControls.value = projectRuntimeMenuControls(projected)
    }

    private suspend fun submit(
        configuration: Boolean = false,
        action: suspend () -> RuntimeConfigurationResult,
    ): RuntimeConfigurationResult {
        if (!active) return RuntimeConfigurationResult.Closed
        return coroutineScope {
            currentCoroutineContext().ensureActive()
            val wait = currentCoroutineContext().job
            waits += wait
            if (configuration) {
                applying++
                publish(state.value)
            }
            try {
                if (active) action() else RuntimeConfigurationResult.Closed
            } finally {
                waits -= wait
                if (configuration) {
                    applying--
                    if (active) publish(state.value)
                }
            }
        }
    }

    override fun close() {
        if (mutableState.value.closed) return
        mutableState.value = mutableState.value.copy(closed = true, pendingConfigurationLabel = null)
        mutableControls.value = emptyList()
        waits.toList().forEach { it.cancel() }
        owner.cancel()
    }
}

private fun project(
    runner: RuntimeRunnerConfiguration,
    providerCatalog: List<ProviderCatalogEntry>,
    executionConfigurationQueued: Boolean,
    effectiveEnvironmentId: String,
    acpClients: List<AcpClientConfig>,
): RuntimeConfigurationState {
    val responses = runner as? RuntimeRunnerConfiguration.Responses
    val providerOptions = providerCatalog
        .filter { ProviderCapability.Llm in it.provider.capabilities }
        .distinctBy { it.provider.id }
        .map { entry ->
            RuntimeConfigurationProviderOption(
                providerId = entry.provider.id,
                label = entry.provider.label,
                protocol = entry.provider.protocol,
                models = projectModelOptions(
                    models = entry.models,
                    currentModel = responses?.takeIf { it.providerId == entry.provider.id && entry.models.isNotEmpty() }?.model,
                    fallbackReasoning = responses?.reasoning ?: ReasoningEffort.None,
                ),
                health = entry.provider.health,
            )
        }
    val activeModelOptions = responses?.let {
        providerOptions.firstOrNull { provider -> provider.providerId == it.providerId }?.models?.takeIf { it.isNotEmpty() }
            ?: listOf(RuntimeConfigurationModelOption(it.model, listOf(it.reasoning), listOf(it.tier)))
    }.orEmpty()
    return RuntimeConfigurationState(
        runner = runner,
        providerOptions = providerOptions,
        modelOptions = activeModelOptions,
        executionConfigurationQueued = executionConfigurationQueued,
        effectiveEnvironmentId = effectiveEnvironmentId,
        acpClients = acpClients,
    )
}

private fun projectModelOptions(
    models: List<ModelInfo>,
    currentModel: OpenAiModelId?,
    fallbackReasoning: ReasoningEffort,
): List<RuntimeConfigurationModelOption> {
    val slugs = (models.map(ModelInfo::slug) + listOfNotNull(currentModel)).distinct()
    return slugs.map { slug ->
        val info = models.firstOrNull { it.slug == slug }
        RuntimeConfigurationModelOption(
            model = slug,
            efforts = info?.supportedReasoningLevels?.map { it.effort }.orEmpty()
                .ifEmpty { listOf(fallbackReasoning) },
            tiers = info?.availableServiceTiers().orEmpty().ifEmpty { listOf(ServiceTier.Default) },
        )
    }
}
