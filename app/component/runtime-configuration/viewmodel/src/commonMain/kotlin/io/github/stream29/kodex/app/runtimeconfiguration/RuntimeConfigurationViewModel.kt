package io.github.stream29.kodex.app.runtimeconfiguration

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
    private val initial = project(dependencies.runner.value, dependencies.providerCatalog.value)
    private val mutableState = MutableStateFlow(initial)
    private val mutableControls = MutableStateFlow(projectRuntimeMenuControls(initial))
    override val state: StateFlow<RuntimeConfigurationState> = mutableState.asStateFlow()
    override val controls: StateFlow<List<RuntimeMenuControl>> = mutableControls.asStateFlow()
    private val waits = mutableSetOf<Job>()
    private val active: Boolean get() = owner.isActive && !mutableState.value.closed

    init {
        scope.launch {
            combine(dependencies.runner, dependencies.providerCatalog, ::project)
                .collect { projected ->
                    if (active) {
                        mutableState.value = projected
                        mutableControls.value = projectRuntimeMenuControls(projected)
                    }
                }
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
            is RuntimeMenuSelection.AcpOption -> submit {
                dependencies.updateAcpConfigOption(selection.configId, selection.value)
                RuntimeConfigurationResult.Applied
            }
        }

    override suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        effort: ReasoningEffort,
        tier: ServiceTier,
    ): RuntimeConfigurationResult =
        submit { dependencies.updateModelConfiguration(providerId, model, effort, tier) }

    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) {
        select(RuntimeMenuSelection.QuestionsMode(mode))
    }

    override suspend fun updateAcpConfigOption(configId: String, value: String) {
        select(RuntimeMenuSelection.AcpOption(configId, value))
    }

    // This scope is a child of the CALLER, not the observation owner. Tracking its job lets close
    // cancel only this local wait, without cancelling the caller's unrelated work or borrowed owner.
    private suspend fun submit(action: suspend () -> RuntimeConfigurationResult): RuntimeConfigurationResult {
        if (!active) return RuntimeConfigurationResult.Closed
        return coroutineScope {
            currentCoroutineContext().ensureActive()
            val wait = currentCoroutineContext().job
            waits += wait
            try {
                if (active) action() else RuntimeConfigurationResult.Closed
            } finally {
                waits -= wait
            }
        }
    }

    override fun close() {
        if (mutableState.value.closed) return
        mutableState.value = mutableState.value.copy(closed = true)
        mutableControls.value = emptyList()
        waits.toList().forEach { it.cancel() }
        owner.cancel()
    }
}

private fun project(
    runner: RuntimeRunnerConfiguration,
    providerCatalog: List<ProviderCatalogEntry>,
): RuntimeConfigurationState = when (runner) {
    is RuntimeRunnerConfiguration.Acp -> RuntimeConfigurationState(
        runner = runner,
        providerOptions = emptyList(),
        modelOptions = emptyList(),
    )
    is RuntimeRunnerConfiguration.Responses -> {
        val llmProviders = providerCatalog
            .filter { ProviderCapability.Llm in it.provider.capabilities }
            .distinctBy { it.provider.id }
        val providerOptions = llmProviders.map { entry ->
            val includeCurrentModel = entry.provider.id == runner.providerId
            RuntimeConfigurationProviderOption(
                providerId = entry.provider.id,
                label = entry.provider.label,
                protocol = entry.provider.protocol,
                models = projectModelOptions(
                    models = entry.models,
                    currentModel = runner.model,
                    currentReasoning = runner.reasoning,
                    includeCurrentModel = includeCurrentModel,
                ),
                health = entry.provider.health,
            )
        }
        val activeModelOptions = providerOptions.firstOrNull { it.providerId == runner.providerId }?.models
            ?: if (runner.providerId == null && llmProviders.isNotEmpty()) {
                projectModelOptions(
                    models = llmProviders.first().models,
                    currentModel = runner.model,
                    currentReasoning = runner.reasoning,
                    includeCurrentModel = true,
                )
            } else {
                listOf(
                    RuntimeConfigurationModelOption(
                        model = runner.model,
                        efforts = listOf(runner.reasoning),
                        tiers = listOf(ServiceTier.Default),
                    ),
                )
            }
        RuntimeConfigurationState(
            runner = runner,
            providerOptions = providerOptions,
            modelOptions = activeModelOptions,
        )
    }
}

private fun projectModelOptions(
    models: List<ModelInfo>,
    currentModel: OpenAiModelId,
    currentReasoning: ReasoningEffort,
    includeCurrentModel: Boolean,
): List<RuntimeConfigurationModelOption> {
    val slugs = if (includeCurrentModel) {
        (models.map(ModelInfo::slug) + currentModel).distinct()
    } else {
        models.map(ModelInfo::slug).distinct()
    }
    return slugs.map { slug ->
        val info = models.firstOrNull { it.slug == slug }
        RuntimeConfigurationModelOption(
            model = slug,
            efforts = info?.supportedReasoningLevels?.map { it.effort }.orEmpty()
                .ifEmpty { listOf(currentReasoning) },
            tiers = info?.availableServiceTiers().orEmpty().ifEmpty { listOf(ServiceTier.Default) },
        )
    }
}
