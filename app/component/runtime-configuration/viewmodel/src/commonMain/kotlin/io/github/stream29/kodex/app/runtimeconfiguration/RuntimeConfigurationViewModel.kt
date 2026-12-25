package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.chooseGemini
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.app.settings.contract.defaultEffort
import io.github.stream29.kodex.app.settings.contract.isLlmCatalogConnected
import io.github.stream29.kodex.app.settings.contract.modelPickerRows
import io.github.stream29.kodex.app.settings.contract.remoteModels
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ServiceTier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

public actual fun createRuntimeConfigurationViewModel(
    dependencies: RuntimeConfigurationDependencies,
    ownerScope: CoroutineScope,
    reportFailure: (Throwable) -> Unit,
): RuntimeConfigurationViewModel = DefaultRuntimeConfigurationViewModel(dependencies, ownerScope, reportFailure)

public actual fun modelPickerBaseLabels(rows: List<ModelInfo>): Map<OpenAiModelId, String> = buildMap {
    rows.forEach { row ->
        put(row.slug, row.displayName.ifBlank { row.slug.value })
    }
    val counts = values.groupingBy { it }.eachCount()
    entries.forEach { entry ->
        val name = entry.value
        if (counts.getValue(name) > 1) entry.setValue("$name (${entry.key.value})")
    }
}

private class DefaultRuntimeConfigurationViewModel(
    private val dependencies: RuntimeConfigurationDependencies,
    ownerScope: CoroutineScope,
    private val reportFailure: (Throwable) -> Unit,
) : RuntimeConfigurationViewModel {
    private val owner = Job(ownerScope.coroutineContext[Job])
    private val scope = CoroutineScope(ownerScope.coroutineContext + owner)
    private val initial = project(
        dependencies.runner.value, dependencies.providerCatalog.value,
        dependencies.effectiveEnvironmentId.value, dependencies.acpClients.value,
    )
    private val mutableState = MutableStateFlow(initial)
    private val mutableControls = MutableStateFlow(projectRuntimeMenuControls(initial))
    override val state: StateFlow<RuntimeConfigurationState> = mutableState.asStateFlow()
    override val controls: StateFlow<List<RuntimeMenuControl>> = mutableControls.asStateFlow()
    private val waits = mutableSetOf<Job>()
    private val active: Boolean get() = owner.isActive && !mutableState.value.closed

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeRunner() = dependencies.liveAcpConfigOptions?.let { options ->
        val live = combine(dependencies.runner, mutableControls.subscriptionCount) { runner, count ->
            count > 0 && runner is RuntimeRunnerConfiguration.Acp && runner.unavailableReason == null
        }.distinctUntilChanged().flatMapLatest { displayed ->
            if (displayed) options else flowOf(emptyList<AcpConfigOption>())
        }
        combine(dependencies.runner, live) { runner, current ->
            if (runner is RuntimeRunnerConfiguration.Acp) runner.copy(configOptions = current) else runner
        }
    } ?: dependencies.runner

    init {
        scope.launch {
            combine(
                observeRunner(),
                dependencies.providerCatalog,
                dependencies.effectiveEnvironmentId,
                dependencies.acpClients,
                ::project,
            )
                .collect { projected ->
                    if (active && projected != mutableState.value) {
                        mutableState.value = projected
                        mutableControls.value = projectRuntimeMenuControls(projected)
                    }
                }
        }
        owner.invokeOnCompletion { close() }
        if (!owner.isActive) close()
    }

    override val canApplyAndResume: Boolean get() = dependencies.canApplyAndResume

    override fun submit(selection: RuntimeMenuSelection, resume: Boolean) {
        if (!active) return
        scope.launch {
            val failure = try {
                val result = dispatch(selection, resume)
                (result as? RuntimeConfigurationResult.Rejected)?.let { IllegalStateException(it.message) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                failure
            }
            if (active && failure != null) reportFailure(failure)
        }
    }

    override suspend fun select(selection: RuntimeMenuSelection): RuntimeConfigurationResult =
        dispatch(selection, resume = false)

    private suspend fun dispatch(
        selection: RuntimeMenuSelection,
        resume: Boolean,
    ): RuntimeConfigurationResult = withOwnerWait {
        if (resume && !dependencies.canApplyAndResume) {
            throw UnsupportedOperationException("Continuing is not available for this configuration owner.")
        }
        when (selection) {
            is RuntimeMenuSelection.ResponsesModel -> dependencies.updateModelConfiguration(
                selection.providerId,
                selection.model,
                selection.effort,
                selection.tier,
                resume,
            )
            is RuntimeMenuSelection.GeminiModel ->
                dependencies.selectGeminiConfiguration(selection.providerId, selection.model, selection.reasoningEffort, resume)
            is RuntimeMenuSelection.AcpConfiguration ->
                dependencies.selectAcpConfiguration(selection.clientConfigId, selection.configOverrides, resume)
            is RuntimeMenuSelection.AcpOption ->
                dependencies.applyAcpConfigOption(selection.configId, selection.value, resume)
            RuntimeMenuSelection.RetryAcpProbe -> {
                check(!resume) { "Retrying a draft probe cannot resume an Agent." }
                dependencies.retryAcpProbe()
                RuntimeConfigurationResult.Applied
            }
        }
    }

    override suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        effort: ReasoningEffort,
        tier: ServiceTier,
    ): RuntimeConfigurationResult =
        select(RuntimeMenuSelection.ResponsesModel(providerId, model, effort, tier))

    override suspend fun updateAcpConfigOption(configId: String, value: String) {
        select(RuntimeMenuSelection.AcpOption(configId, value))
    }

    // This scope is a child of the caller. Close cancels only the local wait.
    private suspend fun withOwnerWait(action: suspend () -> RuntimeConfigurationResult): RuntimeConfigurationResult {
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
    effectiveEnvironmentId: String,
    acpClients: List<AcpClientConfig>,
): RuntimeConfigurationState {
    val providerOptions = providerCatalog
        .filter { ProviderCapability.Llm in it.provider.capabilities }
        .distinctBy { it.provider.id }
        .map { entry ->
            val rows = entry.modelPickerRows()
            val labels = modelPickerBaseLabels(rows.map { it.row.model })
            val models = rows.mapNotNull { candidate ->
                if (!candidate.selectable) return@mapNotNull null
                val slug = candidate.row.model.slug
                RuntimeConfigurationModelOption(
                    model = slug,
                    efforts = candidate.efforts,
                    tiers = candidate.tiers,
                    defaultEffort = candidate.defaultEffort,
                    label = labels.getValue(slug),
                    source = candidate.row.source,
                )
            }
            RuntimeConfigurationProviderOption(
                providerId = entry.provider.id,
                label = entry.provider.label,
                protocol = entry.provider.protocol,
                models = models,
                defaultModel = entry.chooseGemini()?.model ?: entry.chooseResponses()?.model,
                emptyReason = if (models.isEmpty()) entry.runtimeEmptyReason() else null,
            )
        }
    return RuntimeConfigurationState(
        runner = runner,
        providerOptions = providerOptions,
        effectiveEnvironmentId = effectiveEnvironmentId,
        acpClients = acpClients,
    )
}

private fun ProviderCatalogEntry.runtimeEmptyReason(): String {
    val gemini = provider.protocol == ProviderProtocol.GeminiInteractions
    if (!isLlmCatalogConnected) return "not connected"
    if (catalogStatus.source != ModelCatalogSource.Remote) {
        return when {
            catalogStatus.refreshing -> "loading catalog"
            catalogStatus.lastAttempt?.succeeded == false -> "refresh failed"
            else -> "catalog not loaded"
        }
    }
    if (remoteModels.isEmpty()) return if (gemini) "no remote candidates" else "no remote models"
    return if (gemini) "no eligible candidates" else "no eligible models"
}
