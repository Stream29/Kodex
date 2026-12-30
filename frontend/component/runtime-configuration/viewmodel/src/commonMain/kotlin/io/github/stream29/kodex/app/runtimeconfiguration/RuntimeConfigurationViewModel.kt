package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.app.settings.contract.LlmAdmission
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.ProviderProtocol
import io.github.stream29.kodex.app.settings.contract.admit
import io.github.stream29.kodex.app.settings.contract.admitLegacyResponses
import io.github.stream29.kodex.app.settings.contract.defaultEffort
import io.github.stream29.kodex.app.settings.contract.isLlmCatalogConnected
import io.github.stream29.kodex.app.settings.contract.modelPickerRows
import io.github.stream29.kodex.app.settings.contract.recommend
import io.github.stream29.kodex.app.settings.contract.remoteModels
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.openai.ModelCatalogSource
import io.github.stream29.kodex.openai.ModelFieldSource
import io.github.stream29.kodex.openai.ModelOverrideClearableField
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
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
import kotlinx.coroutines.flow.map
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
    private val initial = project(dependencies.input.value)
    private val mutableState = MutableStateFlow(initial)
    private val mutableControls = MutableStateFlow(projectRuntimeMenuControls(initial))
    override val state: StateFlow<RuntimeConfigurationState> = mutableState.asStateFlow()
    override val controls: StateFlow<List<RuntimeMenuControl>> = mutableControls.asStateFlow()
    private val waits = mutableSetOf<Job>()
    private val active: Boolean get() = owner.isActive && !mutableState.value.closed

    @OptIn(ExperimentalCoroutinesApi::class)
    private fun observeInput() = dependencies.liveAcpConfigOptions?.let { options ->
        val live = combine(dependencies.input, mutableControls.subscriptionCount) { current, count ->
            val runner = current.runner
            count > 0 && runner is RuntimeRunnerConfiguration.Acp && runner.unavailableReason == null
        }.distinctUntilChanged().flatMapLatest { displayed ->
            if (displayed) options else flowOf(emptyList<AcpConfigOption>())
        }
        combine(dependencies.input, live) { current, currentOptions ->
            val runner = current.runner
            if (runner is RuntimeRunnerConfiguration.Acp) {
                current.copy(runner = runner.copy(configOptions = currentOptions))
            } else {
                current
            }
        }
    } ?: dependencies.input

    init {
        scope.launch {
            observeInput()
                .map(::project)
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
            is RuntimeMenuSelection.Configure ->
                dependencies.select(selection.config, resume)
            RuntimeMenuSelection.RetryAcpProbe -> {
                check(!resume) { "Retrying a draft probe cannot resume an Agent." }
                dependencies.retryAcpProbe()
                RuntimeConfigurationResult.Applied
            }
        }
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

public actual fun ProviderCatalogEntry.toRuntimeProviderOption(
    forTitle: Boolean,
): RuntimeConfigurationProviderOption {
    val rows = modelPickerRows()
    val labels = modelPickerBaseLabels(rows.map { it.row.model })
    val models = rows.mapNotNull { candidate ->
        if (!candidate.selectable) return@mapNotNull null
        val slug = candidate.row.model.slug
        val proj = candidate.row.projection
        val userDefaultEffort = proj?.takeIf {
            it.defaultEffortSource is ModelFieldSource.Rule &&
                ModelOverrideClearableField.DefaultEffort !in it.clearedFields
        }?.defaultEffort
        RuntimeConfigurationModelOption(
            model = slug,
            efforts = candidate.efforts,
            tiers = candidate.tiers,
            defaultEffort = candidate.defaultEffort,
            label = labels.getValue(slug),
            source = candidate.row.source,
            serverDefaultHint = candidate.serverDefaultHint,
            userDefaultEffort = userDefaultEffort,
        )
    }
    return RuntimeConfigurationProviderOption(
        providerId = provider.id,
        label = provider.label,
        protocol = provider.protocol,
        models = models,
        defaultModel = recommend(forTitle)?.model,
        emptyReason = if (models.isEmpty()) runtimeEmptyReason() else null,
    )
}

private fun project(input: RuntimeConfigurationInput): RuntimeConfigurationState {
    val providerCatalog = input.providerCatalog
    val runner = input.runner
    val providerOptions = providerCatalog
        .filter { ProviderCapability.Llm in it.provider.capabilities }
        .distinctBy { it.provider.id }
        .map { it.toRuntimeProviderOption() }
    val runnerAdmission = when (runner) {
        is RuntimeRunnerConfiguration.Responses -> providerCatalog.admit(runner.config)
        is RuntimeRunnerConfiguration.Gemini -> providerCatalog.admit(runner.config)
        is RuntimeRunnerConfiguration.LegacyResponses -> providerCatalog.admitLegacyResponses(runner.legacy)
        is RuntimeRunnerConfiguration.UnresolvedLegacyDefault -> runner.admission
        is RuntimeRunnerConfiguration.Acp, is RuntimeRunnerConfiguration.Unselected -> null
    }
    return RuntimeConfigurationState(
        runner = runner,
        providerOptions = providerOptions,
        effectiveEnvironmentId = input.effectiveEnvironmentId,
        acpClients = input.acpClients,
        runnerAdmission = runnerAdmission,
    )
}

private fun ProviderCatalogEntry.runtimeEmptyReason(): String {
    val gemini = provider.protocol == ProviderProtocol.GeminiInteractions
    if (!isLlmCatalogConnected) return "not connected"
    if (catalogStatus.source != ModelCatalogSource.Remote) {
        val platformRedacted = provider.owner == ResourceOwner.Platform && provider.readOnly
        return when {
            catalogStatus.refreshing || (!platformRedacted && catalogStatus.lastAttempt == null) -> "loading catalog"
            catalogStatus.lastAttempt?.succeeded == false -> "refresh failed"
            platformRedacted -> "catalog status unknown"
            else -> "catalog not loaded"
        }
    }
    if (remoteModels.isEmpty()) return if (gemini) "no remote candidates" else "no remote models"
    return if (gemini) "no eligible candidates" else "no eligible models"
}
