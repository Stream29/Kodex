package io.github.stream29.kodex.app.runtimeconfiguration

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.availableServiceTiers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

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
    private val controlsSnapshot = dependencies.controlsSnapshot
    private val appliedRunner = dependencies.appliedRunner
    private val initial = project(
        dependencies.runner.value, dependencies.providerCatalog.value, controlsSnapshot.value,
        dependencies.effectiveEnvironmentId.value, dependencies.acpClients.value,
    )
    private val mutableState = MutableStateFlow(initial)
    private val mutableControls = MutableStateFlow(projectRuntimeMenuControls(initial))
    override val state: StateFlow<RuntimeConfigurationState> = mutableState.asStateFlow()
    override val controls: StateFlow<List<RuntimeMenuControl>> = mutableControls.asStateFlow()
    private val waits = mutableSetOf<Job>()
    private var applying = 0
    private var draft: RuntimeConfigurationDraft? = null
    private var feedback: String? = null
    private val active: Boolean get() = owner.isActive && !mutableState.value.closed

    init {
        scope.launch {
            combine(
                dependencies.runner,
                dependencies.providerCatalog,
                controlsSnapshot,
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
        if (selection is RuntimeMenuSelection.QuestionsMode) {
            submit {
                dependencies.updateRequestUserInputMode(selection.mode)
                RuntimeConfigurationResult.Applied
            }
        } else {
            submit { applyConfiguration(selection) }
        }

    override suspend fun updateModelConfiguration(
        providerId: String?,
        model: OpenAiModelId,
        effort: ReasoningEffort,
        tier: ServiceTier,
    ): RuntimeConfigurationResult =
        select(RuntimeMenuSelection.ResponsesModel(providerId, model, effort, tier))

    override suspend fun updateRequestUserInputMode(mode: RequestUserInputMode) {
        select(RuntimeMenuSelection.QuestionsMode(mode))
    }

    override suspend fun updateAcpConfigOption(configId: String, value: String) {
        select(RuntimeMenuSelection.AcpOption(configId, value))
    }

    private fun publish(state: RuntimeConfigurationState) {
        val queued = controlsSnapshot.value.hasQueuedConfiguration()
        val projected = state.copy(
            executionConfigurationQueued = queued,
            configurationDraft = draft,
            configurationFeedback = feedback,
            pendingConfigurationLabel = configurationPendingLabel(queued, applying > 0),
        )
        mutableState.value = projected
        mutableControls.value = projectRuntimeMenuControls(projected)
    }

    // This scope is a child of the caller. Close cancels only the local wait.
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

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun applyConfiguration(selection: RuntimeMenuSelection): RuntimeConfigurationResult = coroutineScope {
        val submitted = RuntimeConfigurationDraft(Uuid.generateV7().toString(), selection)
        val baselineVersion = controlsSnapshot.value?.version
        val baselineRunner = appliedRunner.value
        draft = submitted
        feedback = null
        applying++
        publish(state.value)
        // Rejection can arrive even before the HTTP admission reply.
        val rejection = CompletableDeferred<TurnError>()
        val errors = launch(start = CoroutineStart.UNDISPATCHED) {
            dependencies.turnErrors.collect { if (it.commandId == submitted.commandId) rejection.complete(it) }
        }
        try {
            val result = when (val submission = dependencies.submitConfiguration(submitted.commandId, selection)) {
                is RuntimeConfigurationSubmission.Immediate -> submission.result
                is RuntimeConfigurationSubmission.Accepted -> {
                    check(submission.receipt.commandId == submitted.commandId) { "Configuration admission ID did not match the request." }
                    awaitOutcome(submitted, baselineVersion, baselineRunner, rejection)
                }
            }
            if (active && draft === submitted) {
                if (result == RuntimeConfigurationResult.Applied) draft = null
                feedback = result.configurationMessage()
            }
            result
        } finally {
            errors.cancel()
            applying--
            if (active) publish(state.value)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun awaitOutcome(
        submitted: RuntimeConfigurationDraft,
        baselineVersion: Long?,
        baselineRunner: RuntimeRunnerConfiguration?,
        rejection: CompletableDeferred<TurnError>,
    ): RuntimeConfigurationResult = coroutineScope {
        val observed = async {
            var observedInQueue = false
            var awaitingResnapshot = false
            combine(appliedRunner, controlsSnapshot) { runner, snapshot ->
                val queued = snapshot?.commands?.any { it.commandId == submitted.commandId } == true
                observedInQueue = observedInQueue || queued
                awaitingResnapshot = awaitingResnapshot || snapshot == null
                when {
                    runner == null -> Evidence.Waiting
                    submitted.selection.matches(runner, baselineRunner) -> Evidence.Applied
                    snapshot == null || queued -> Evidence.Waiting
                    observedInQueue || awaitingResnapshot || baselineVersion == null -> Evidence.Dequeued
                    // Enqueue and claim each advance the version, even if StateFlow conflates
                    // the intermediate snapshot containing this command.
                    snapshot.version < baselineVersion || snapshot.version - baselineVersion >= 2 -> Evidence.Dequeued
                    else -> Evidence.Waiting
                }
            }.distinctUntilChanged().transformLatest {
                when (it) {
                    Evidence.Waiting -> Unit
                    Evidence.Applied -> emit(RuntimeConfigurationResult.Applied)
                    Evidence.Dequeued -> {
                        // Claim removes the entry before execution. Settings and TurnErrors
                        // arrive independently; allow both to catch up before reporting uncertainty.
                        delay(dequeueEvidenceWindow)
                        emit(RuntimeConfigurationResult.OutcomeUnknown(submitted.commandId))
                    }
                }
            }.first()
        }
        try {
            select {
                rejection.onAwait { RuntimeConfigurationResult.TurnRejected(it) }
                observed.onAwait { it }
            }
        } finally {
            observed.cancel()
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

private enum class Evidence { Waiting, Applied, Dequeued }

private val dequeueEvidenceWindow = 2.seconds

private fun ControlsSnapshot?.hasQueuedConfiguration(): Boolean =
    this?.commands?.any { it is TurnControl.ReconfigureExecution } == true

private fun RuntimeMenuSelection.matches(
    runner: RuntimeRunnerConfiguration,
    baseline: RuntimeRunnerConfiguration?,
): Boolean = when (this) {
    is RuntimeMenuSelection.ResponsesModel -> {
        val expectedProvider = providerId ?: (baseline as? RuntimeRunnerConfiguration.Responses)?.providerId
        runner is RuntimeRunnerConfiguration.Responses &&
            (expectedProvider == null || runner.providerId == expectedProvider) &&
            runner.model == model && runner.reasoning == effort && runner.tier == tier
    }
    is RuntimeMenuSelection.AcpConfiguration ->
        runner is RuntimeRunnerConfiguration.Acp &&
            runner.clientConfigId == clientConfigId && runner.configOverrides == configOverrides
    is RuntimeMenuSelection.AcpOption ->
        runner is RuntimeRunnerConfiguration.Acp &&
            runner.clientConfigId == (baseline as? RuntimeRunnerConfiguration.Acp)?.clientConfigId &&
            (runner.configOverrides[configId] == value || runner.configOptions.any { it.id == configId && it.currentValue == value })
    is RuntimeMenuSelection.QuestionsMode -> false
}

private fun project(
    runner: RuntimeRunnerConfiguration,
    providerCatalog: List<ProviderCatalogEntry>,
    controlsSnapshot: ControlsSnapshot?,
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
        executionConfigurationQueued = controlsSnapshot.hasQueuedConfiguration(),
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
