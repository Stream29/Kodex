package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd

import kotlin.uuid.Uuid
import io.github.stream29.kodex.agentruntime.contract.AgentResumeNotAdmittedException
import kotlinx.coroutines.ensureActive
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentruntime.contract.AgentResponseRetryLimitExceededException
import io.github.stream29.kodex.agentruntime.contract.AgentLlmProviderRegistry
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AgentStopEvent
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserver
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserverContext
import io.github.stream29.kodex.agentruntime.contract.ConcurrentAgentRuntimeResumeException
import io.github.stream29.kodex.agentruntime.contract.PendingAwaitDeadline
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.ReconfigureExecutionResult
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.canAppendUserMessage
import io.github.stream29.kodex.agentstate.contract.clearPending
import io.github.stream29.kodex.agentstate.contract.canCompact
import io.github.stream29.kodex.agentstate.contract.canRequestResponseApi
import io.github.stream29.kodex.agentstate.contract.installControlOwner
import io.github.stream29.kodex.agentstate.contract.isStableState
import io.github.stream29.kodex.agentstate.contract.requireControlCommandStorage
import io.github.stream29.kodex.agentstate.contract.submitControl
import io.github.stream29.kodex.agentstate.contract.withTerminalControl
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTurnAborted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.callId
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageOwnerFence
import io.github.stream29.kodex.agentstorage.contract.StorageOwnerMismatchException
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.withOwnerFence
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.agentturn.contract.TurnHasPendingControlsException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnReleaseResult
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.ControlRejection
import io.github.stream29.kodex.agentturn.contract.PendingClearPartiallyCommittedCode
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentstate.impl.TurnExecutionObservation
import io.github.stream29.kodex.agentstate.impl.TurnExecutionObserver
import io.github.stream29.kodex.agentstate.impl.observeTurnWork
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.contextWindowTokenStatus
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.awaitevent.AwaitEventTrigger
import io.github.stream29.kodex.tool.contract.Tool
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecClient
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecProcessSession
import io.github.stream29.kodex.utils.logging.agent
import io.github.stream29.kodex.utils.logging.global
import io.github.stream29.kodex.utils.logging.session
import io.github.stream29.kodex.utils.logging.tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.retry
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.AtomicInt
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.concurrent.atomics.decrementAndFetch
import kotlin.concurrent.atomics.incrementAndFetch
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

private data class SamplingBoundary(
    val continuation: Boolean,
    val hasSteer: Boolean,
    val resumeReason: ResumeReason?,
)
private const val MAX_CONSECUTIVE_NO_PROGRESS_CONTINUATIONS = 8
private val SemanticProgressCommitTypes =
    AgentCommitType.All - AgentCommitType.LlmRequestMetaTypes - AgentCommitType.SettingsTypes

/**
 * Builds the Agent runtime with tools supplied by the execution environment bridge.
 *
 * With [recoverInterruptedTurns], cancellation hands the lease back to the Watchdog unless
 * an explicit Stop was recorded in the TurnStore. Local runtimes keep their cancellation behavior.
 */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
public fun KodexAgentState.buildMasterAgentRuntime(
    dependencies: KodexAgentDependencies,
    admitTurn: suspend (() -> Unit) -> Unit = { claim -> claim() },
    turnStore: TurnStore = this.turnStore,
    recoverInterruptedTurns: Boolean = false,
    awaitLifecycleObserver: AwaitLifecycleObserver? = coroutineContext[AwaitLifecycleObserverContext]?.observer,
    responsesProvider: AgentLlmProvider? = null,
): AgentRuntime {
    val sessionLogger = RuntimeLogger.session(storage.agentId?.value)
    return try {
        val logger = sessionLogger.agent()
        val runtime = try {
            val invocationId = Uuid.random().toString()
            val fixedTools = fixedTools(dependencies, invocationId)
            fixedTools.tools.closeOnFailure {
                composeRuntime(
                    dependencies, fixedTools, logger, invocationId, admitTurn, turnStore,
                    recoverInterruptedTurns, awaitLifecycleObserver, responsesProvider,
                ).also {
                    coroutineContext.job.invokeOnCompletion { fixedTools.tools.closeAll(logger) }
                }
            }
        } catch (failure: Throwable) {
            logger.error(failure) { "Agent runtime failed to open." }
            throw failure
        }.also {
            logger.info { "Agent runtime opened." }
            coroutineContext.job.invokeOnCompletion { failure ->
                logger.logClosed(
                    failure = failure,
                    closedMessage = "Agent runtime closed.",
                    failedMessage = "Agent runtime closed after a failure.",
                )
            }
        }
        sessionLogger.info { "Session opened." }
        coroutineContext.job.invokeOnCompletion { failure ->
            sessionLogger.logClosed(
                failure = failure,
                closedMessage = "Session closed.",
                failedMessage = "Session closed after a failure.",
            )
        }
        runtime
    } catch (failure: Throwable) {
        sessionLogger.error(failure) { "Session failed to open." }
        throw failure
    }
}

internal fun KodexAgentState.composeRuntime(
    dependencies: KodexAgentDependencies,
    fixedTools: KodexAgentFixedTools,
    logger: KLogger,
    invocationId: String,
    admitTurn: suspend (() -> Unit) -> Unit = { it() },
    turnStore: TurnStore = this.turnStore,
    recoverInterruptedTurns: Boolean = false,
    awaitLifecycleObserver: AwaitLifecycleObserver? = null,
    responsesProvider: AgentLlmProvider? = null,
): AgentRuntime = AgentRuntimeImpl(
    delegate = this,
    unifiedExecToolClient = fixedTools.unifiedExecToolClient,
    tools = fixedTools.tools,
    providers = ResidentLlmProviders(this, dependencies, responsesProvider ?: (this as? AgentLlmProvider)
        ?: LegacyResponsesProvider(this), logger),
    dependencies = dependencies,
    logger = logger,
    invocationId = invocationId,
    admitTurn = admitTurn,
    turnStore = turnStore,
    recoverInterruptedTurns = recoverInterruptedTurns,
    awaitLifecycleObserver = awaitLifecycleObserver,
).also {
    it.observeProviderLifecycle()
    it.observeParkedLifecycleAwaits()
}

private const val TURN_HEARTBEAT_INTERVAL_MS: Long = 1_000L

private interface ActiveTurnLease {
    val turnId: String
    val owner: StorageOwnerFence
    val host: RuntimeProviderHost
    var executing: TurnControl?
    var ranTurn: Boolean
    var parked: Boolean
    suspend fun tryFinishIfIdle(): Boolean
}

private class OwnedRuntimeTurn(val runtime: AgentRuntime, val lease: ActiveTurnLease) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<OwnedRuntimeTurn>
}

@OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class, kotlin.uuid.ExperimentalUuidApi::class)
private class AgentRuntimeImpl(
    private val delegate: KodexAgentState,
    override val unifiedExecToolClient: UnifiedExecClient,
    tools: List<Tool>,
    private val providers: ResidentLlmProviders,
    private val dependencies: KodexAgentDependencies,
    private val logger: KLogger,
    override val invocationId: String,
    private val admitTurn: suspend (() -> Unit) -> Unit,
    override val turnStore: TurnStore,
    private val recoverInterruptedTurns: Boolean,
    private val awaitLifecycleObserver: AwaitLifecycleObserver?,
) : AgentRuntime, KodexAgentState by delegate {
    private val clock = dependencies.clock
    private val toolRuntime = KodexToolRuntime(delegate, tools, logger, ::completeToolCall)
    private val mutableAcpOptions = MutableStateFlow<List<AcpConfigOption>>(emptyList())
    override val acpConfigOptions: StateFlow<List<AcpConfigOption>> = mutableAcpOptions.asStateFlow()
    override val llmProviders: AgentLlmProviderRegistry get() = providers

    fun observeProviderLifecycle() {
        launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                coroutineScope {
                    launch {
                        latestIndex.collect {
                            try {
                                providers.current()
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                logger.warn(failure) { "Could not resolve current provider for configuration observation." }
                            }
                        }
                    }
                    providers.currentProvider.flatMapLatest { provider ->
                        provider?.observeConfigOptions()?.catch { failure ->
                            logger.warn(failure) { "Unable to observe provider configuration options." }
                            emit(emptyList())
                        } ?: flowOf(emptyList())
                    }.collect { mutableAcpOptions.value = it }
                }
            } finally {
                mutableAcpOptions.value = emptyList()
                providers.close()
            }
        }
    }

    override suspend fun setAcpConfigOption(configId: String, value: String): List<AcpConfigOption> =
        inOwnedTurn { lease -> requireCurrentProvider().setConfigOption(lease.host, configId, value) }

    override suspend fun closeAcpBridge() = providers.closeAcp()

    override suspend fun onEnvironmentDisconnected(environmentId: String, generation: Long) =
        providers.onEnvironmentDisconnected(environmentId, generation)

    override suspend fun switchLlm(request: SwitchLlmRequest): SwitchLlmResult = inOwnedTurn { lease ->
        switchAtSafepoint(lease, request) {
            providers.resolve(request.cwd, request.providerConfig)?.switchCodec
        }
    }

    override suspend fun switchLlm(request: SwitchLlmRequest, targetCodec: SwitchCodec): SwitchLlmResult =
        inOwnedTurn { lease -> switchAtSafepoint(lease, request) { targetCodec } }

    private suspend fun switchAtSafepoint(
        lease: ActiveTurnLease,
        request: SwitchLlmRequest,
        resolveCodec: suspend () -> SwitchCodec?,
    ): SwitchLlmResult {
        if (!state.value.isStableState) return SwitchLlmResult.Rejected(SwitchLlmRejection.InvalidState)
        lease.host.requireActiveTurn()
        try {
            val codec = resolveCodec() ?: return SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable)
            val frontier = storage.currentFrontier()
            if (frontier.latestIndex < 0) return SwitchLlmResult.Rejected(SwitchLlmRejection.InvalidState)
            if (request.expectedEpoch != null && request.expectedEpoch != frontier.epoch) {
                return SwitchLlmResult.Rejected(SwitchLlmRejection.StaleEpoch)
            }
            val hasPendingTools = state.value is KodexAgentStateValue.ToolPending ||
                (storage.getSettingsAt(frontier.latestIndex).runner is AgentRunnerSettings.Acp &&
                    !storage.getUnstableAtOrNull(frontier.latestIndex).isNullOrEmpty())
            if (hasPendingTools) {
                // The source only writes failed tool results and their reduced snapshot here.
                // This clears the projected await deadline but must not settle the switch receipt.
                requireCurrentProvider().clearPending(
                    lease.host.forIntermediateWrites(),
                    "execution reconfigured; pending tool call cleared",
                    includeAwaits = true,
                )
            }
            // Read the new tail after clearing; only the epoch is the caller's baseline.
            return delegate.switchLlm(request, codec)
        } finally {
            retireInactiveProviders()
        }
    }

    private suspend fun retireInactiveProviders() {
        try {
            providers.retireInactive()
        } catch (failure: Exception) {
            // A projection/cleanup failure must not replace a durable switch result or its error.
            logger.warn(failure) { "Could not reconcile resident providers after configuration change." }
        }
    }

    private suspend fun <T> inOwnedTurn(block: suspend (ActiveTurnLease) -> T): T {
        val current = currentCoroutineContext()[OwnedRuntimeTurn]
        return if (current?.runtime === this) block(current.lease) else withRunningTurn(block = block)
    }

    override suspend fun reconfigureExecution(
        expectNonce: Long?,
        targetEnvironmentId: String,
        targetCwd: String,
        targetRunner: AgentRunnerSettings,
        advanceWindow: Boolean,
        checkpoint: CompactionCheckpoint?,
    ): ReconfigureExecutionResult = withRunningTurn { _ ->
        try {
            applyExecutionConfiguration(AgentCwd(targetEnvironmentId, targetCwd), targetRunner, advanceWindow, checkpoint, expectNonce)
        } finally {
            needsSubmittedSteerDrain.store(false)
        }
    }
    private val configurationExecutor = AtomicReference<(suspend (TurnControl.ReconfigureExecution) -> ControlResult)?>(null)

    override fun configureControlExecutor(executor: suspend (TurnControl.ReconfigureExecution) -> ControlResult) {
        configurationExecutor.store(executor)
    }

    override suspend fun applyExecutionConfiguration(
        targetCwd: AgentCwd,
        targetRunner: AgentRunnerSettings,
        advanceWindow: Boolean,
        checkpoint: CompactionCheckpoint?,
    ): ReconfigureExecutionResult = applyExecutionConfiguration(
        targetCwd, targetRunner, advanceWindow, checkpoint, storage.currentFrontier().epoch,
    )

    private suspend fun applyExecutionConfiguration(
        targetCwd: AgentCwd,
        targetRunner: AgentRunnerSettings,
        advanceWindow: Boolean,
        checkpoint: CompactionCheckpoint?,
        expectNonce: Long?,
    ): ReconfigureExecutionResult {
        val result = delegate.reconfigureExecution(
            expectNonce, targetCwd.environmentId, targetCwd.path, targetRunner, advanceWindow, checkpoint,
        )
        if (result.matched) retireInactiveProviders()
        return result
    }
    private val turnAgentId: AgentId = delegate.agentId ?: AgentId(0)
    private val runningTurnSlot: MutableStateFlow<Job?> = MutableStateFlow(null)
    // Metadata for the original slot, not another running-state projection or a lease owner.
    private val acquiredLease = MutableStateFlow<Pair<Job, String>?>(null)
    override fun acquiredTurnId(job: Job): String? =
        acquiredLease.value?.takeIf { it.first === job }?.second

    private val needsSubmittedSteerDrain: AtomicBoolean = AtomicBoolean(false)
    private val inFlightExitHandoffs: AtomicInt = AtomicInt(0)
    private val lifecycleMonitor = AtomicReference<Job?>(null)
    private val mutableStopEvents: MutableSharedFlow<AgentStopEvent> = MutableSharedFlow(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    override val runningTurn: StateFlow<Job?> = runningTurnSlot.asStateFlow()
    override val stopEvents: Flow<AgentStopEvent> = mutableStopEvents.asSharedFlow()

    override fun shouldHoldResidency(): Boolean =
        runningTurnSlot.value != null ||
            unifiedExecToolClient.hasActiveResidencyClaim ||
            parkedLifecycleAwaits(delegate.state.value).isNotEmpty() ||
            inFlightExitHandoffs.load() > 0

    override suspend fun getPendingSteer(): List<AgentCommit.Steerable> =
        turnStore.listPendingSteers(turnAgentId)

    override fun subscribePendingSteer(): Flow<List<AgentCommit.Steerable>> =
        turnStore.subscribePendingSteers(turnAgentId)

    override suspend fun resume(): Unit = runAdmittedTurn(continuationRequested = true)

    override suspend fun drainControls(): Unit = runAdmittedTurn()

    override suspend fun drainControls(onLeaseAcquired: () -> Unit): Unit =
        runAdmittedTurn(onLeaseAcquired = onLeaseAcquired)

    override suspend fun resume(onAccepted: () -> Unit): Unit =
        runAdmittedTurn(onAccepted = onAccepted, continuationRequested = true)

    override suspend fun resumeWithFailureObservation(
        onAccepted: (() -> Unit)?,
        onFailureReported: () -> Unit,
    ): Unit = runAdmittedTurn(onAccepted = onAccepted, onFailureReported = onFailureReported, continuationRequested = true)

    override fun requestAwaitDeadlineCheck(expected: PendingAwaitDeadline): Job =
        launchAwaitCheck(AwaitWake.Deadline(expected))

    override fun requestAwaitTerminalCheck(expected: PendingAwait, terminalId: Int): Job {
        inFlightExitHandoffs.incrementAndFetch()
        val job = launchAwaitCheck(AwaitWake.Terminal(expected, terminalId))
        job.invokeOnCompletion { inFlightExitHandoffs.decrementAndFetch() }
        return job
    }

    private fun parkedLifecycleAwaits(state: KodexAgentStateValue): List<PendingAwait> {
        val tools = (state as? KodexAgentStateValue.ToolPending)?.events ?: return emptyList()
        val awaits = tools.filterIsInstance<PendingAwait>()
        return awaits.takeIf { it.size == tools.size && it.any { pending ->
            pending.arguments.terminalIds.isNotEmpty() ||
                pending.arguments.events.any { event -> event is AwaitEventInput.AgentStopped }
        } }.orEmpty()
    }

    fun observeParkedLifecycleAwaits() {
        if (parkedLifecycleAwaits(delegate.state.value).isEmpty()) return
        val monitor = launch(start = CoroutineStart.LAZY) {
            combine(delegate.state, runningTurn) { state, turn ->
                val awaits = parkedLifecycleAwaits(state)
                if (awaits.isEmpty()) null else if (turn != null) emptyList() else awaits
            }.distinctUntilChanged().flatMapLatest { awaits ->
                when {
                    awaits == null -> flowOf(null)
                    awaits.isEmpty() -> emptyFlow()
                    else -> lifecycleObservations(awaits).merge().map { awaits }
                }
            }.conflate().takeWhile { it != null }.filterNotNull().collect { expected ->
                launchAwaitCheck(AwaitWake.Lifecycle(expected)).join()
            }
        }
        lifecycleMonitor.exchange(monitor)?.cancel()
        monitor.start()
    }

    private fun lifecycleObservations(awaits: List<PendingAwait>): List<Flow<Unit>> =
        awaits.flatMap { it.arguments.events }.distinct().mapNotNull { event ->
            when (event) {
                is AwaitEventInput.TerminalExited -> event.terminalId?.let { ref ->
                    val localState = unifiedExecToolClient.activeSessions.map { sessions ->
                        sessions.values.firstOrNull { it.terminalId == ref }
                    }.distinctUntilChanged().flatMapLatest { local ->
                        if (local == null) {
                            flowOf(null)
                        } else {
                            combine(local.exitCode, local.unavailableState) { _, _ -> local.awaitTerminal() }
                        }
                    }
                    val sharedState = awaitLifecycleObserver?.observeTerminal(ref) ?: flowOf(null)
                    combine(localState, sharedState) { local, shared -> terminalLevel(local, shared) }
                        .readyWhen { it?.state != AwaitLifecycleObserver.TerminalState.Running }
                }
                is AwaitEventInput.AgentStopped ->
                    if (event.agentId == agentId?.value) flowOf(Unit)
                    else (awaitLifecycleObserver?.observeAgent(AgentId(event.agentId)) ?: flowOf(null))
                        .readyWhen { it == null || it.hasStopped(event.expectedCacheNonce) }
                else -> null
            }
        }.map { source ->
            source.retry { failure ->
                if (failure is CancellationException) throw failure
                if (failure !is Exception) return@retry false
                logger.warn(failure) { "Await event observation interrupted; will recheck the target." }
                delay(1_000)
                true
            }
        }

    private fun <T> Flow<T>.readyWhen(isReady: (T) -> Boolean): Flow<Unit> =
        distinctUntilChanged().filter(isReady).map { }

    private fun terminalLevel(
        local: AwaitLifecycleObserver.Terminal?,
        shared: AwaitLifecycleObserver.Terminal?,
    ): AwaitLifecycleObserver.Terminal? =
        if (local?.state == AwaitLifecycleObserver.TerminalState.Exited) local
        else if (shared?.state == AwaitLifecycleObserver.TerminalState.Exited) shared
        else if (local?.state == AwaitLifecycleObserver.TerminalState.Disconnected) local
        else shared ?: local

    private fun UnifiedExecProcessSession.awaitTerminal(): AwaitLifecycleObserver.Terminal {
        val code = exitCode.value
        return when {
            code != null -> AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Exited, code)
            isUnavailable -> AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Disconnected)
            else -> AwaitLifecycleObserver.Terminal(AwaitLifecycleObserver.TerminalState.Running)
        }
    }

    private fun launchAwaitCheck(wake: AwaitWake): Job = launch(start = CoroutineStart.UNDISPATCHED) {
        while (isActive) {
            runningTurnSlot.first { it == null }
            try {
                runAdmittedTurn(wake)
                break
            } catch (_: ConcurrentAgentRuntimeResumeException) {
                // A caller took the slot or another runtime owns the durable lease.
                delay(50)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                // The admitted turn logs and publishes failures; the host retains any still-persisted deadline.
                break
            }
        }
    }

    private suspend fun runAdmittedTurn(
        wake: AwaitWake? = null,
        onLeaseAcquired: (() -> Unit)? = null,
        onAccepted: (() -> Unit)? = null,
        onFailureReported: (() -> Unit)? = null,
        continuationRequested: Boolean = false,
    ) {
        var completedNormally = false
        var started = false
        withRunningTurn(
            observeExecution = true,
            continuationWithoutCommand = continuationRequested || wake != null,
            onLeaseAcquired = onLeaseAcquired,
            onStopped = { explicitStop ->
                if (started) {
                    delegate.clearPending()
                    if (explicitStop) commitCancelledIfNonTerminal()
                }
            },
        ) { lease ->
            val before = delegate.latestIndex.value
            val acceptedStart = isAcceptedResumeStart(before)
            if (onAccepted != null) {
                if (!acceptedStart) throw AgentResumeNotAdmittedException()
                currentCoroutineContext().ensureActive()
                onAccepted()
            }
            started = continuationRequested
            try {
                settleStoppedInputs(lease)
                var continuation = continuationRequested
                if (continuationRequested || turnStore.listControls(turnAgentId).any {
                        val resume = it.control as? TurnControl.Resume
                        resume?.interruptedAtIndex != null &&
                            (resume.expectedEpoch == null || resume.expectedEpoch == storage.currentFrontier().epoch)
                    }
                ) {
                    currentCoroutineContext()[TurnExecutionObservation]?.recovery()
                }
                if (continuationRequested) {
                    delegate.healOrphanedPendingRecords("tool execution interrupted before completion")
                }
                if (wake != null) {
                    continuation = resolvePendingAwaitEvents(wake) == AwaitResolution.Completed
                    started = continuation
                }
                logger.info { "Agent turn started." }
                var parkedOnAwaitEvent = false
                var phase = CompactionPhase.PreTurn
                var retries = 0
                var noProgress = 0
                var resumeReason = ResumeReason.UserRequested.takeIf { continuationRequested }
                while (true) {
                    needsSubmittedSteerDrain.store(false)
                    val boundary = advanceControls(lease, continuation, resumeReason)
                    continuation = boundary.continuation
                    resumeReason = boundary.resumeReason
                    if (boundary.hasSteer || (continuation && state.value.canRequestResponseApi)) {
                        started = true
                        parkedOnAwaitEvent = false
                        val provider = requireCurrentProvider()
                        val host = lease.host
                        var beforeInputs = storage.latestIndex()
                        var inputs = if (boundary.hasSteer) consumeLeadingSteer(lease, provider) else emptyList()
                        if (inputs.isEmpty() && !continuation) continue
                        lease.ranTurn = true
                        if (inputs.isNotEmpty()) noProgress = 0
                        if (shouldAutoCompact(provider)) {
                            observeTurnWork {
                                compactOwned(lease, CompactionTrigger.Auto, CompactionReason.ContextLimit, phase,
                                    provider, ProviderTurn(inputs, beforeInputs, resumeReason))
                            }
                            // A non-Steer head still bars input queued during compaction.
                            if (host.hasValidLeadingSteer()) {
                                if (inputs.isEmpty()) beforeInputs = storage.latestIndex()
                                inputs += consumeLeadingSteer(lease, provider)
                            }
                        }
                        val indexBeforeRequest = storage.latestIndex()
                        val finish = requestLlm(lease, provider, ProviderTurn(inputs, beforeInputs, resumeReason), retries)
                        if (finish != RequestFinish.Retryable) resumeReason = null
                        continuation = finish != RequestFinish.Finish || state.value is KodexAgentStateValue.ToolPending
                        phase = CompactionPhase.MidTurn
                        when (finish) {
                            RequestFinish.Finish -> {
                                retries = 0
                                noProgress = 0
                            }
                            RequestFinish.Continue -> {
                                // Providers report a completed preemption as Continue. A live
                                // head steer keeps the current retry budget, just as a cancelled
                                // sampling attempt did before provider dispatch.
                                val leadingSteer = host.hasValidLeadingSteer()
                                if (!leadingSteer) retries = 0
                                if (state.value is KodexAgentStateValue.ToolPending ||
                                    leadingSteer || hasSemanticProgress(indexBeforeRequest)
                                ) {
                                    noProgress = 0
                                } else if (++noProgress >= MAX_CONSECUTIVE_NO_PROGRESS_CONTINUATIONS) {
                                    error("Exceeded maximum consecutive no-progress continuations ($MAX_CONSECUTIVE_NO_PROGRESS_CONTINUATIONS).")
                                }
                            }
                            RequestFinish.Retryable -> {
                                if (retries >= CompactionRetryPolicy.maxRetries) {
                                    logger.error {
                                        "Agent response retry limit exceeded (request=ordinary, " +
                                            "retries=$retries, maxRetries=${CompactionRetryPolicy.maxRetries}, " +
                                            "diagnostic=${delegate.lastResponseFailure})."
                                    }
                                    throw AgentResponseRetryLimitExceededException(CompactionRetryPolicy.maxRetries)
                                }
                                retries++
                            }
                        }
                    }
                    var pending = (state.value as? KodexAgentStateValue.ToolPending)?.takeIf { continuation }
                    if (pending != null) {
                        toolRuntime.handlePendingTools(pending)
                        pending = state.value as? KodexAgentStateValue.ToolPending
                        if (pending == null) continue
                        val unsupported = pending.events.filterNot { it is PendingAwait }
                        if (unsupported.isNotEmpty()) {
                            for (unmatched in unsupported) {
                                val label = unmatched.loggingToolName() ?: unmatched.callId
                                completeToolCall(
                                    unmatched.toFailedToolEvent(
                                        "unsupported tool call: $label",
                                    ),
                                )
                            }
                            continuation = true
                            continue
                        }
                        val awaitEvents = pending.events.filterIsInstance<PendingAwait>()
                        if (awaitEvents.isNotEmpty() && resolvePendingAwaitEvents() != AwaitResolution.Parked) {
                            continuation = true
                            continue
                        }
                        if (awaitEvents.isNotEmpty()) {
                            parkedOnAwaitEvent = true
                            continuation = false
                        }
                    }
                    if (continuation && state.value == KodexAgentStateValue.Empty) continuation = false
                    if (continuation && !state.value.isStableState) state.first { it.isStableState }
                    if (continuation) continue
                    if (!lease.tryFinishIfIdle()) continue
                    break
                }
                if (parkedOnAwaitEvent && state.value is KodexAgentStateValue.ToolPending) {
                    lease.parked = true
                    observeParkedLifecycleAwaits()
                } else {
                    emitStopEventsOnNormalStop(before)
                }
                logger.info { "Agent turn completed." }
                completedNormally = true
            } catch (cancellation: CancellationException) {
                logger.info { "Agent turn cancelled." }
                throw cancellation
            } catch (recoverable: RecoverableTurnInterruptionException) {
                if (recoverInterruptedTurns) {
                    logger.warn(recoverable) { "Agent turn interrupted by recoverable failure; releasing for Watchdog recovery." }
                } else {
                    if (acceptedStart && mutableStopEvents.tryEmit(AgentStopEvent.UnhandledError(recoverable.message))) {
                        onFailureReported?.invoke()
                    }
                    logger.error(recoverable) { "Agent turn failed." }
                }
                throw recoverable
            } catch (failure: Throwable) {
                val diagnostic = currentCoroutineContext()[TurnExecutionObservation]?.failureDiagnosticId()
                val message = when {
                    diagnostic == null -> failure.message
                    failure.message.isNullOrBlank() -> "Diagnostic ID: $diagnostic"
                    else -> "${failure.message}\nDiagnostic ID: $diagnostic"
                }
                if (acceptedStart && mutableStopEvents.tryEmit(AgentStopEvent.UnhandledError(message))) {
                    onFailureReported?.invoke()
                }
                logger.warn { "Agent turn failed (type=${failure::class.simpleName})." }
                throw failure
            }
        }
        if (completedNormally && needsSubmittedSteerDrain.exchange(false)) {
            recheckSubmittedSteerAfterTurnRelease()
        }
    }

    private suspend fun requireCurrentProvider(): AgentLlmProvider =
        checkNotNull(providers.current()) { "No LLM provider is configured for the current execution binding." }

    private suspend fun consumeLeadingSteer(lease: ActiveTurnLease, provider: AgentLlmProvider): List<AgentCommit.Steerable> {
        val caller = currentCoroutineContext()
        lease.host.requireActiveTurn()
        provider.beforeConsumeSteer(lease.host, storage.getSettingsAt(storage.latestIndex()))
        val inputs = withContext(NonCancellable) {
            caller.ensureActive()
            delegate.consumeSteer()
        }
        caller.ensureActive()
        return inputs
    }

    private suspend fun requestLlm(
        lease: ActiveTurnLease,
        provider: AgentLlmProvider,
        turn: ProviderTurn,
        retries: Int,
    ): RequestFinish {
        logger.info { "Agent response request started." }
        return try {
            lease.host.requireActiveTurn()
            provider.requestLlm(lease.host.forSampling(turn.resumeReason), turn, delegate::resolveLlmRequestPrefix).also { finish ->
                if (finish == RequestFinish.Retryable && state.value is KodexAgentStateValue.ToolPending) {
                    provider.clearPending(lease.host, "user interrupt", includeAwaits = true)
                }
                logger.info { "Agent response request finished (reason=$finish)." }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (recoverable: RecoverableTurnInterruptionException) {
            throw recoverable
        } catch (failure: Throwable) {
            // An unsealed failed stream must not expose its trailing tools to dispatch.
            if (state.value is KodexAgentStateValue.ToolPending) {
                withContext(NonCancellable) {
                    runCatching { provider.clearPending(lease.host, "user interrupt", includeAwaits = true) }
                        .onFailure { if (it !== failure) failure.addSuppressed(it) }
                }
            }
            logger.error {
                "Agent response request failed (type=${failure::class.simpleName}, request=ordinary, " +
                    "retries=$retries, diagnostic=${(failure as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic ?: delegate.lastResponseFailure})."
            }
            throw failure
        }
    }

    private suspend fun hasSemanticProgress(before: Int): Boolean {
        val latest = storage.latestIndex()
        return latest > before &&
            storage.getLastCommitsIn((before + 1)..latest, SemanticProgressCommitTypes, limit = 1).isNotEmpty()
    }

    private suspend fun shouldAutoCompact(provider: AgentLlmProvider): Boolean {
        val latest = storage.latestIndex()
        val settings = storage.getSettingsAt(latest)
        if (!state.value.canCompact || !provider.supportsAutoCompaction(settings)) return false
        val config = settings.runner.providerConfig as? AgentProviderConfig.Responses
        if (config != null && !delegate.isAutoCompactionEnabled()) return false
        val tokens = storage.getLlmRequestMetaAtOrNull(latest)?.totalTokens ?: return false
        if (config == null) return settings.autoCompactionTokenLimit?.let { tokens >= it } == true
        val model = dependencies.modelResolver?.invoke(config.providerId, config.model)
            ?: dependencies.modelCatalog.resolve(config.model)
        return model.contextWindowTokenStatus(tokens, settings.autoCompactionTokenLimit).tokensUntilCompaction == 0L
    }

    private suspend fun settleStoppedInputs(lease: ActiveTurnLease) {
        val id = TurnLeaseId(lease.turnId)
        val commands = storage.requireControlCommandStorage()
        while (true) {
            val stopped = turnStore.peekStoppedInput(turnAgentId, id)?.control ?: return
            if (commands.getControlResult(stopped.commandId) == null) {
                delegate.modifyControl { store ->
                    store.settleControl(store.currentFrontier(), lease.owner, stopped, ControlResult.Cancelled)
                }
            }
            turnStore.ackStoppedInput(turnAgentId, id, stopped.commandId)
        }
    }

    private suspend fun advanceControls(
        lease: ActiveTurnLease,
        continuation: Boolean,
        pendingResumeReason: ResumeReason?,
    ): SamplingBoundary {
        val id = TurnLeaseId(lease.turnId)
        val commands = storage.requireControlCommandStorage()
        val observation = currentCoroutineContext()[TurnExecutionObservation]
        var obligation = continuation
        var resumeReason = pendingResumeReason
        fun acceptResume(reason: ResumeReason) {
            obligation = true
            // Do not downgrade recovery into an explicit retry when both commands coalesce.
            if (resumeReason == null || reason == ResumeReason.RecoveryAfterDisconnect) resumeReason = reason
        }
        settleStoppedInputs(lease)
        while (true) {
            val command = turnStore.claimHead(turnAgentId, id)?.control ?: return SamplingBoundary(obligation, false, resumeReason)
            val existing = commands.getControlResult(command.commandId)
            if (existing != null) {
                if (existing is ControlResult.Applied) {
                    when (command) {
                        is TurnControl.Steer -> if (!obligation && hasInterruptedInference(existing.commitIndex)) {
                            observation?.command(command, recovered = true)
                            obligation = true
                        }
                        is TurnControl.Resume -> if (requiresResume(command)) {
                            observation?.command(command, recovered = true)
                            acceptResume(command.reason)
                        }
                        is TurnControl.Revert -> {
                            closeAcpBridge()
                            obligation = false
                            resumeReason = null
                        }
                        else -> Unit
                    }
                }
                turnStore.ackHead(turnAgentId, id, command.commandId)
                continue
            }
            val frontier = commands.currentFrontier()
            var rejection: ControlResult.Rejected? = if (command.expectedEpoch != null && command.expectedEpoch != frontier.epoch) {
                ControlResult.Rejected(ControlRejection.StaleEpoch)
            } else null
            if (rejection == null && command is TurnControl.Steer) {
                if (command.events.isEmpty()) {
                    applyEmptyControl(lease, command)
                    turnStore.ackHead(turnAgentId, id, command.commandId)
                    continue
                }
                if (delegate.state.value is KodexAgentStateValue.ToolPending &&
                    resolvePendingAwaitEvents() == AwaitResolution.Completed
                ) obligation = true
                if (delegate.state.value.canAppendUserMessage && frontier.latestIndex >= 0) {
                    return SamplingBoundary(obligation, true, resumeReason)
                }
                rejection = ControlResult.Rejected(ControlRejection.PreconditionFailed, "Cannot accept input in the current state.")
            }
            lease.executing = command
            var observedEffect = false
            val result = if (rejection != null) rejection else when (command) {
                is TurnControl.Steer -> error("Steer must be accepted at the sampling boundary.")
                is TurnControl.Resume -> {
                    if (command.interruptedAtIndex != null) {
                        observation?.recovery()
                        delegate.healOrphanedPendingRecords("tool execution interrupted before completion")
                    }
                    val pending = delegate.state.value as? KodexAgentStateValue.ToolPending
                    if (pending != null && pending.events.all { it is PendingAwait } &&
                        resolvePendingAwaitEvents() != AwaitResolution.Completed
                    ) {
                        ControlResult.Rejected(ControlRejection.PreconditionFailed, "Await conditions have not been met.")
                    } else if (frontier.latestIndex < 0) {
                        ControlResult.Rejected(ControlRejection.PreconditionFailed, "Agent is not initialized.")
                    } else {
                        if (requiresResume(command)) acceptResume(command.reason)
                        applyEmptyControl(lease, command)
                    }
                }
                is TurnControl.Compact -> {
                    if (!delegate.state.value.canCompact) {
                        ControlResult.Rejected(ControlRejection.PreconditionFailed, "Cannot compact while an operation is pending.")
                    } else {
                        observedEffect = true
                        observation?.command(command)
                        observeTurnWork {
                            executeEffectControl(command) {
                                compactOwned(lease, CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
                                checkNotNull(commands.getControlResult(command.commandId))
                            }
                        }
                    }
                }
                is TurnControl.ReconfigureExecution -> {
                    val executor = configurationExecutor.load()
                    if (!state.value.isStableState) {
                        ControlResult.Rejected(ControlRejection.PreconditionFailed, "Cannot switch while streaming.")
                    } else if (executor == null) {
                        ControlResult.Rejected(ControlRejection.Unsupported, "Execution configuration is unavailable.")
                    } else {
                        // The host validates the queue intent and calls switchLlm in this
                        // owned terminal-control scope (or uses the live option setter).
                        observedEffect = true
                        observation?.command(command)
                        observeTurnWork { executeEffectControl(command) { executor(command) } }
                    }
                }
                is TurnControl.Revert -> {
                    when {
                        command.untilExclusive <= 0 || command.untilExclusive.toLong() > frontier.latestIndex.toLong() + 1L ->
                            ControlResult.Rejected(ControlRejection.InvalidPayload, "Invalid history boundary.")
                        else -> {
                            delegate.modifyControl { store ->
                                store.revertIfAt(store.currentFrontier(), lease.owner, command)
                            }
                            closeAcpBridge()
                            obligation = false
                            resumeReason = null
                            checkNotNull(commands.getControlResult(command.commandId))
                        }
                    }
                }
                is TurnControl.ClearPending -> {
                    // Each completed tool is committed with its reduced pending snapshot. A retry
                    // resumes from that snapshot, and only the final receipt acknowledges cleanup.
                    var committed = false
                    var cleared = false
                    executeEffectControl(
                        command,
                        terminalEffect = false,
                        classifyFailure = {
                            if (committed && !cleared) ControlResult.Rejected(
                                ControlRejection.ExecutionFailed,
                                failureCode = PendingClearPartiallyCommittedCode,
                            ) else null
                        },
                    ) {
                        requireCurrentProvider().clearPending(lease.host, "user interrupt", includeAwaits = true) {
                            committed = true
                        }
                        cleared = true
                        applyEmptyControl(lease, command)
                    }
                }
            }
            if (!observedEffect && result is ControlResult.Applied) {
                observation?.command(command, recovered = command is TurnControl.Resume && command.interruptedAtIndex != null)
            }
            if (commands.getControlResult(command.commandId) == null) {
                if (result is ControlResult.Applied) {
                    applyEmptyControl(lease, command)
                } else {
                    delegate.modifyControl { store ->
                        store.settleControl(store.currentFrontier(), lease.owner, command, result)
                    }
                }
            }
            turnStore.ackHead(turnAgentId, id, command.commandId)
            lease.executing = null
        }
    }

    private suspend fun applyEmptyControl(lease: ActiveTurnLease, command: TurnControl): ControlResult =
        delegate.modifyControl { store ->
            store.commitIfAt(store.currentFrontier(), lease.owner, command, emptyList(), clock.now())
            checkNotNull(store.getControlResult(command.commandId))
        }

    private suspend fun hasInterruptedInference(since: Int): Boolean {
        val latest = storage.latestIndex()
        if (latest < since) return false
        return storage.getLastCommitsIn(since..latest, AgentCommitType.TurnTerminalTypes, limit = 1).isEmpty()
    }

    private suspend fun requiresResume(command: TurnControl.Resume): Boolean =
        command.interruptedAtIndex?.let { hasInterruptedInference(it) } ?: true

    private suspend fun executeEffectControl(
        command: TurnControl,
        terminalEffect: Boolean = true,
        classifyFailure: (() -> ControlResult.Rejected?)? = null,
        effect: suspend () -> ControlResult,
    ): ControlResult = try {
        if (terminalEffect) withTerminalControl(command, effect) else effect()
    } catch (failure: CancellationException) {
        throw failure
    } catch (failure: StorageOwnerMismatchException) {
        throw failure
    } catch (failure: StorageFrontierMismatchException) {
        throw failure
    } catch (failure: RecoverableTurnInterruptionException) {
        throw failure
    } catch (failure: Exception) {
        // The receipt can have committed before a subsequent bridge release failed.
        storage.requireControlCommandStorage().getControlResult(command.commandId) ?: classifyFailure?.invoke() ?: run {
            val diagnostic = (failure as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
            if (diagnostic?.termination == OpenAiFailureTermination.ModerationBlocked) {
                ControlResult.Rejected(
                    ControlRejection.ExecutionFailed,
                    detail = "OpenAI moderation blocked the operation.",
                    failureCode = "OPENAI_MODERATION_BLOCKED:${diagnostic.reason?.name.orEmpty()}",
                )
            } else {
                ControlResult.OutcomeUnknown(failure.message)
            }
        }
    }

    private suspend fun commitCancelledIfNonTerminal() {
        delegate.modify { storage ->
            val frontier = storage.currentFrontier()
            val latest = frontier.latestIndex
            if (latest < 0) return@modify
            val lastType = storage.getLastCommitsIn(0..latest, AgentCommitType.StatePhaseCommitTypes, limit = 1)
                .lastOrNull()
                ?.commit
                ?.commitType
            if (lastType != null && lastType !in AgentCommitType.TurnTerminalTypes) {
                val settings = storage.getSettingsAt(latest)
                val continuation = storage.latestActiveContinuation(frontier.epoch, latest)?.takeIf {
                    val cursor = it.cursor as? ContinuationCursor.Acp ?: return@takeIf false
                    val runner = settings.runner as? AgentRunnerSettings.Acp ?: return@takeIf false
                    cursor.cwd == settings.cwd && cursor.clientConfigId == runner.providerConfig.clientConfigId
                }
                storage.commit(
                    listOfNotNull(
                        StableTurnAborted(
                            reason = TurnAbortReason.Cancelled,
                            message = "Turn cancelled.",
                        ),
                        continuation,
                    ),
                    clock.now(),
                )
            }
        }
    }

    override suspend fun compact(
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int =
        withRunningTurn { lease ->
            try {
                compactOwned(lease, trigger, reason, phase)
            } finally {
                // Per AgentRuntime.compact contract, standalone compaction preserves queued steer
                // without consuming it or automatically launching a resume turn on completion.
                needsSubmittedSteerDrain.store(false)
            }
        }

    private suspend fun compactOwned(
        lease: ActiveTurnLease,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
        provider: AgentLlmProvider? = null,
        turn: ProviderTurn? = null,
    ): Int {
        logger.info { "Agent compaction started (trigger=$trigger, reason=$reason, phase=$phase)." }
        return try {
            lease.host.requireActiveTurn()
            (provider ?: requireCurrentProvider()).compact(
                lease.host, turn ?: ProviderTurn(emptyList(), storage.latestIndex()), trigger, reason, phase,
            ).also {
                logger.info { "Agent compaction completed (trigger=$trigger, reason=$reason, phase=$phase)." }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            val diagnostic = failure as? OpenAiFailureDiagnosticCarrier
            logger.error {
                "Agent compaction failed (trigger=$trigger, reason=$reason, phase=$phase, " +
                    "request=remote_compaction_v2, retries=${diagnostic?.retries}, " +
                    "operation_id=${diagnostic?.operationId}, diagnostic=${diagnostic?.failureDiagnostic})."
            }
            throw failure
        }
    }

    override suspend fun submit(events: List<AgentCommit.Steerable>) {
        if (events.isEmpty()) return
        delegate.submitControl(TurnControl.Steer(
            Uuid.generateV7().toString(), storage.currentFrontier().epoch, events,
        ))
        ensureTurnRunningForSubmittedSteer()
    }

    override suspend fun submitAskUserAnswer(
        askId: AskId,
        response: RequestUserInputResponse,
    ) {
        val answered = delegate.answerAskUser(askId, response)
        if (answered.deliveryMode == AskUserDeliveryMode.SteerTurn) {
            ensureTurnRunningForSubmittedSteer()
        }
    }

    private fun isWakeableStateForSubmittedSteer(): Boolean {
        val currentState = delegate.state.value
        return currentState.canAppendUserMessage ||
            (currentState is KodexAgentStateValue.ToolPending &&
                currentState.events.all { it is PendingAwait })
    }

    private fun ensureTurnRunningForSubmittedSteer() {
        needsSubmittedSteerDrain.store(true)
        if (runningTurnSlot.value == null && isActive) {
            launchBackgroundResume()
        }
    }

    private suspend fun recheckSubmittedSteerAfterTurnRelease() {
        if (runningTurnSlot.value == null && isActive && turnStore.hasPendingControls(turnAgentId)) {
            launchBackgroundResume()
        }
    }

    private fun launchBackgroundResume() {
        launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                drainControls()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: ConcurrentAgentRuntimeResumeException) {
                return@launch
            } catch (_: Throwable) {
                // Logged and published to stopEvents inside resume().
            }
        }
    }

    // Resolve and write inside the AgentState lock: a late observer must not win against clear/revert.
    private suspend fun resolvePendingAwaitEvents(wake: AwaitWake? = null): AwaitResolution = delegate.modify { storage ->
        val latest = storage.latestIndex()
        val indexed = storage.getCommitAtOrBefore(latest, AgentCommitType.UnstableTypes)
            ?: return@modify AwaitResolution.Inactive
        var records = (indexed.commit as UnstableSnapshot).events
        val tools = records.filterIsInstance<PendingToolCall>()
        val awaits = tools.filterIsInstance<PendingAwait>()
        if (awaits.isEmpty() || awaits.size != tools.size) return@modify AwaitResolution.Inactive
        val now = clock.now()
        val activeSessions = unifiedExecToolClient.activeSessions.value
        when (wake) {
            is AwaitWake.Deadline -> {
                val expected = wake.expected
                if (indexed.index != expected.snapshotIndex || expected.timeoutAt > now || agentId == null ||
                    awaits.none { it.callId == expected.callId && it.timeoutAt == expected.timeoutAt && it.armedForAgentId == agentId }
                ) {
                    return@modify AwaitResolution.Inactive
                }
            }
            is AwaitWake.Terminal -> {
                val terminal = activeSessions[wake.terminalId]
                if (wake.expected !in awaits || wake.terminalId !in wake.expected.arguments.legacyTerminalIds ||
                    (terminal != null && terminal.exitCode.value == null && !terminal.isUnavailable)
                ) {
                    return@modify AwaitResolution.Inactive
                }
            }
            is AwaitWake.Lifecycle -> if (wake.expected != awaits) return@modify AwaitResolution.Inactive
            null -> Unit
        }

        val hasSteer = turnStore.peekHead(turnAgentId)?.control.let { it is TurnControl.Steer && it.events.isNotEmpty() }
        val missingByCall = if (hasSteer) emptyMap() else awaits.associate { pending ->
            pending.callId to pending.arguments.legacyTerminalIds.filter { it !in activeSessions }
        }.filterValues { it.isNotEmpty() }
        val unavailableByCall = if (hasSteer) emptyMap() else awaits.associate { pending ->
            pending.callId to pending.arguments.legacyTerminalIds.filter { activeSessions[it]?.isUnavailable == true }
        }.filterValues { it.isNotEmpty() }
        val exited = if (hasSteer || missingByCall.isNotEmpty() || unavailableByCall.isNotEmpty()) emptyList() else {
            awaits.flatMap { it.arguments.legacyTerminalIds }.distinct().mapNotNull { id ->
                val session = activeSessions[id] ?: return@mapNotNull null
                val code = session.exitCode.value ?: return@mapNotNull null
                StableTerminalExitedEvent(id, session.arguments.name, session.arguments.command, code)
            }
        }
        val exitedIds = exited.mapTo(mutableSetOf()) { it.sessionId }
        val lifecycleChecks = if (hasSteer) emptyMap() else awaits.associate { pending ->
            pending.callId to checkLifecycleAwait(pending, activeSessions)
        }
        val due = awaits.any { it.timeoutAt?.let { deadline -> deadline <= now } == true }
        val triggered = lifecycleChecks.values.flatMap { it.triggered }.distinct()
        val completeBatch = hasSteer || missingByCall.isNotEmpty() || unavailableByCall.isNotEmpty() ||
            exited.isNotEmpty() || due || lifecycleChecks.values.any { it.failure != null || it.triggered.isNotEmpty() }
        if (wake is AwaitWake.Lifecycle && !completeBatch) return@modify AwaitResolution.Parked

        if (exited.isNotEmpty()) {
            turnStore.enqueueControl(
                agentId = turnAgentId,
                control = TurnControl.Steer(
                    commandId = Uuid.generateV7().toString(),
                    targetEpoch = storage.cacheNonce(),
                    events = exited,
                ),
            )
        }
        for (pending in awaits) {
            val missing = missingByCall[pending.callId]
            val unavailable = unavailableByCall[pending.callId]
            val terminalIds = pending.arguments.terminalIds
            val legacyTerminalIds = pending.arguments.legacyTerminalIds
            val singleTerminalOnly = pending.arguments.events.all { it is AwaitEventInput.TerminalExited } &&
                terminalIds.size + legacyTerminalIds.size == 1
            val singleTerminalRunning = singleTerminalOnly && when {
                terminalIds.size == 1 -> lifecycleChecks[pending.callId]?.triggered.isNullOrEmpty()
                else -> legacyTerminalIds.none { it in exitedIds } &&
                    legacyTerminalIds.none { activeSessions[it]?.exitCode?.value != null }
            }
            val singleTerminalLabel = when {
                !singleTerminalRunning -> null
                terminalIds.size == 1 -> terminalIds.single().value
                else -> legacyTerminalIds.single().toString()
            }
            val result = when {
                hasSteer -> StableAwaitEventResult.Output(AwaitEventOutput(now))
                missing != null -> StableAwaitEventResult.Failure(
                    "Unknown or expired terminal session ID(s): ${missing.joinToString(", ")}",
                )
                unavailable != null -> StableAwaitEventResult.Failure(
                    "Terminal session(s) became unavailable due to remote disconnect: ${unavailable.joinToString(", ")}",
                )
                lifecycleChecks[pending.callId]?.failure != null ->
                    StableAwaitEventResult.Failure(checkNotNull(lifecycleChecks.getValue(pending.callId).failure))
                singleTerminalLabel != null ->
                    StableAwaitEventResult.Failure(
                        "Awaiting only terminal $singleTerminalLabel can wait indefinitely. Add a timeout event.",
                    )
                completeBatch -> StableAwaitEventResult.Output(
                    AwaitEventOutput(now, triggered, timedOut = due && triggered.isEmpty() && exited.isEmpty()),
                )
                else -> null
            }
            if (result != null) {
                records = records.filterNot { it is PendingToolCall && it.callId == pending.callId }
                storage.commit(
                    listOf(StableAwait(pending.callId, pending.itemId, pending.arguments, result), UnstableSnapshot(records)),
                    now,
                )
                logger.tool("await_event", pending.callId).info { "Tool call completed by host." }
            }
        }

        if (records.none { it is PendingAwait }) return@modify AwaitResolution.Completed
        val armed = records.map { record ->
            if (record is PendingAwait) {
                record.copy(
                    armedForAgentId = agentId?.takeIf { record.timeoutAt != null },
                )
            } else record
        }
        if (armed != records) storage.commit(listOf(UnstableSnapshot(armed)), now)
        AwaitResolution.Parked
    }

    private data class LifecycleAwaitCheck(
        val triggered: List<AwaitEventTrigger> = emptyList(),
        val failure: String? = null,
    )

    private suspend fun checkLifecycleAwait(
        pending: PendingAwait,
        activeSessions: Map<Int, UnifiedExecProcessSession>,
    ): LifecycleAwaitCheck {
        val triggered = mutableListOf<AwaitEventTrigger>()
        for (id in pending.arguments.terminalIds) {
            val local = activeSessions.values.firstOrNull { it.terminalId == id }?.awaitTerminal()
            val terminal = terminalLevel(local, awaitLifecycleObserver?.terminal(id))
                ?: return LifecycleAwaitCheck(failure = "Unknown or expired terminal ID: ${id.value}")
            val status = when (terminal.state) {
                AwaitLifecycleObserver.TerminalState.Running -> null
                AwaitLifecycleObserver.TerminalState.Exited -> AwaitEventTrigger.TerminalExited.Status.Exited
                AwaitLifecycleObserver.TerminalState.Disconnected -> AwaitEventTrigger.TerminalExited.Status.Disconnected
            }
            if (status != null) triggered += AwaitEventTrigger.TerminalExited(id, status, terminal.exitCode)
        }
        for (event in pending.arguments.events.filterIsInstance<AwaitEventInput.AgentStopped>().distinct()) {
            val id = AgentId(event.agentId)
            if (id == agentId) return LifecycleAwaitCheck(failure = "An Agent cannot await its own stop.")
            val target = awaitLifecycleObserver?.agent(id)
                ?: return LifecycleAwaitCheck(failure = "Unknown Agent ID: ${event.agentId}")
            if (target.hasStopped(event.expectedCacheNonce)) {
                triggered += AwaitEventTrigger.AgentStopped(event.agentId, target.cacheNonce)
            }
        }
        return LifecycleAwaitCheck(triggered)
    }

    private enum class AwaitResolution { Inactive, Completed, Parked }

    private sealed interface AwaitWake {
        data class Deadline(val expected: PendingAwaitDeadline) : AwaitWake
        data class Terminal(val expected: PendingAwait, val terminalId: Int) : AwaitWake
        data class Lifecycle(val expected: List<PendingAwait>) : AwaitWake
    }

    private suspend fun isAcceptedResumeStart(beforeIndex: Int): Boolean =
        when (delegate.state.value) {
            KodexAgentStateValue.Empty ->
                beforeIndex >= 0 && getPendingSteer().isNotEmpty()
            KodexAgentStateValue.ExternalWrite,
            KodexAgentStateValue.Compacting,
            is KodexAgentStateValue.RequestResponse,
            -> false
            else -> true
        }

    private suspend fun hasWakeableSteer(): Boolean {
        if (!isWakeableStateForSubmittedSteer()) return false
        val index = delegate.latestIndex.value
        return index >= 0 && getPendingSteer().isNotEmpty()
    }

    private suspend fun emitStopEventsOnNormalStop(before: Int) {
        try {
            when (delegate.state.value) {
                KodexAgentStateValue.AssistantMessage -> {
                    val latest = delegate.latestIndex.value
                    if (latest > before) {
                        val indexed = delegate.storage.getLastCommitsIn(
                            (before + 1)..latest,
                            setOf(
                                AgentCommitType.AssistantMessageCommentary,
                                AgentCommitType.AssistantMessageFinal,
                            ),
                            limit = 1,
                        ).lastOrNull()
                        val message = indexed?.commit as? StableAssistantMessage
                        if (indexed != null && message != null) {
                            mutableStopEvents.tryEmit(AgentStopEvent.AssistantMessage(message, commitIndex = indexed.index))
                        }
                    }
                }

                else -> Unit
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (failure: Throwable) {
            logger.warn(failure) { "Unable to project an AgentStopEvent." }
        }
    }

    private suspend fun <T> withRunningTurn(
        observeExecution: Boolean = false,
        continuationWithoutCommand: Boolean = false,
        onLeaseAcquired: (() -> Unit)? = null,
        onStopped: suspend (explicitStop: Boolean) -> Unit = {},
        block: suspend (ActiveTurnLease) -> T,
    ): T {
        val turn = currentCoroutineContext().job
        var turnId: String? = null
        var installedFence: StorageOwnerFence? = null
        val commandStorage = storage.requireControlCommandStorage()
        var releasedTurnStore = false
        var cancellation: CancellationException? = null
        var recoverableInterruption: RecoverableTurnInterruptionException? = null
        var failed = false
        var explicitlyStopped = false
        var observation: TurnExecutionObservation? = null
        var heartbeatJob: Job? = null
        var cancelWatcherJob: Job? = null
        val lease = object : ActiveTurnLease {
            override val turnId: String
                get() = requireNotNull(turnId)
            override val owner: StorageOwnerFence
                get() = checkNotNull(installedFence)
            override val host: RuntimeProviderHost by lazy {
                RuntimeProviderHost(delegate, turnStore, turnAgentId, owner, turn, clock)
            }
            override var executing: TurnControl? = null
            override var ranTurn: Boolean = false
            override var parked: Boolean = false

            override suspend fun tryFinishIfIdle(): Boolean {
                val id = turnId ?: return true
                return try {
                    val result = turnStore.releaseIfIdle(turnAgentId, TurnLeaseId(id))
                    (result != TurnReleaseResult.PendingWork).also { releasedTurnStore = it }
                } catch (_: TurnHasPendingControlsException) {
                    false
                } catch (cancelling: TurnCancellingException) {
                    throw CancellationException("Turn $id is cancelling.", cancelling)
                } catch (_: TurnInvalidException) {
                    releasedTurnStore = true
                    true
                }
            }
        }
        try {
            admitTurn {
                if (!runningTurnSlot.compareAndSet(null, turn)) {
                    logger.warn { "Rejected concurrent Agent execution." }
                    throw ConcurrentAgentRuntimeResumeException()
                }
            }
            val acquiredTurnId = Uuid.generateV7().toString()
            try {
                turnStore.startTurn(turnAgentId, acquiredTurnId)
            } catch (_: TurnAlreadyActiveException) {
                logger.warn { "Rejected concurrent Agent execution (TurnStore already active)." }
                throw ConcurrentAgentRuntimeResumeException()
            }
            turnId = acquiredTurnId
            acquiredLease.value = turn to acquiredTurnId
            installedFence = withContext(NonCancellable) { delegate.installControlOwner(TurnLeaseId(acquiredTurnId)) }
            cancelWatcherJob = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    turnStore.subscribeTurnState(turnAgentId).collect { turnState ->
                        if (turnState != null && turnState.turnId == acquiredTurnId && turnState.cancelling) {
                            turn.cancel(CancellationException("Turn $acquiredTurnId cancelled via TurnStore."))
                            cancel()
                        }
                    }
                } catch (_: CancellationException) {
                    // Normal teardown.
                } catch (failure: Throwable) {
                    logger.warn(failure) { "TurnLeaseState cancel watcher failed." }
                }
            }
            heartbeatJob = launch(Dispatchers.Default) {
                while (isActive) {
                    delay(TURN_HEARTBEAT_INTERVAL_MS)
                    try {
                        turnStore.heartbeatTurn(turnAgentId, acquiredTurnId)
                    } catch (evicted: TurnInvalidException) {
                        turn.cancel(CancellationException("Turn $acquiredTurnId evicted.", evicted))
                        break
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        logger.warn(failure) { "Turn heartbeat failed." }
                    }
                }
            }
            return commandStorage.withOwnerFence(lease.owner) {
                // Refresh local state after ownership transfer and before reading the head.
                delegate.modify {}
                // Explicit cloud wakeups can run on a worker scope rather than the resident Agent scope.
                val activeObservation = if (observeExecution) {
                    (currentCoroutineContext()[TurnExecutionObserver] ?: coroutineContext[TurnExecutionObserver])
                        ?.start?.invoke(turnAgentId, acquiredTurnId, continuationWithoutCommand)
                } else null
                observation = activeObservation
                val owned = OwnedRuntimeTurn(this, lease)
                withContext(if (activeObservation == null) owned else owned + activeObservation) {
                    currentCoroutineContext().ensureActive()
                    onLeaseAcquired?.invoke()
                    block(lease)
                }
            }
        } catch (cancelling: TurnCancellingException) {
            val cancelled = CancellationException("Turn $turnId is cancelling.", cancelling)
            cancellation = cancelled
            throw cancelled
        } catch (cancelled: CancellationException) {
            cancellation = cancelled
            throw cancelled
        } catch (recoverable: RecoverableTurnInterruptionException) {
            recoverableInterruption = recoverable
            throw recoverable
        } catch (failure: Throwable) {
            failed = true
            throw failure
        } finally {
            withContext(NonCancellable) {
                heartbeatJob?.cancel()
                cancelWatcherJob?.cancel()
                heartbeatJob?.join()
                cancelWatcherJob?.join()
                val id = turnId
                if (id != null && !releasedTurnStore) {
                    try {
                        val fence = installedFence
                        if (fence != null) {
                            commandStorage.withOwnerFence(fence) {
                                finishInterruptedTurn(
                                    id = id,
                                    cancelled = cancellation != null,
                                    recoverableFailure = recoverableInterruption != null,
                                    onStopped = { explicitStop ->
                                        explicitlyStopped = explicitStop
                                        onStopped(explicitStop)
                                        settleStoppedInputs(lease)
                                        lease.executing?.let { command ->
                                            if (commandStorage.getControlResult(command.commandId) == null) {
                                                delegate.modifyControl { store ->
                                                    val result = if (command is TurnControl.ReconfigureExecution &&
                                                        command.intent is ExecutionConfigurationIntent.Patch.AcpOption
                                                    ) ControlResult.OutcomeUnknown("ACP option update interrupted.")
                                                    else ControlResult.Cancelled
                                                    store.settleControl(store.currentFrontier(), fence, command, result)
                                                }
                                            }
                                            turnStore.ackHead(turnAgentId, TurnLeaseId(id), command.commandId)
                                        }
                                    },
                                )
                            }
                        } else {
                            turnStore.releaseAndWake(turnAgentId, TurnLeaseId(id))
                        }
                    } catch (_: TurnInvalidException) {
                        // The lease expired or was deleted. Do not mutate history under another owner.
                    } catch (failure: Throwable) {
                        cancellation?.takeIf { it !== failure }?.addSuppressed(failure)
                        recoverableInterruption?.takeIf { it !== failure }?.addSuppressed(failure)
                        logger.warn(failure) { "Failed to release Agent turn $id." }
                    }
                }
                installedFence?.let { fence ->
                    runCatching { commandStorage.compareAndSetOwnerFence(fence, null) }
                        .onFailure { logger.warn(it) { "Could not retire Agent owner fence." } }
                }
            }
            runningTurnSlot.compareAndSet(turn, null)
            if (turnId != null) acquiredLease.compareAndSet(turn to turnId, null)
            observation?.finish(
                when {
                    explicitlyStopped -> TurnExecutionObservation.Outcome.Cancelled
                    cancellation != null && !recoverInterruptedTurns -> TurnExecutionObservation.Outcome.Cancelled
                    cancellation != null || recoverableInterruption != null -> TurnExecutionObservation.Outcome.Interrupted
                    failed -> TurnExecutionObservation.Outcome.Failure
                    lease.parked -> TurnExecutionObservation.Outcome.Parked
                    else -> TurnExecutionObservation.Outcome.Success
                },
                ranTurn = lease.ranTurn,
            )
        }
    }

    private suspend fun finishInterruptedTurn(
        id: String,
        cancelled: Boolean,
        recoverableFailure: Boolean,
        onStopped: suspend (explicitStop: Boolean) -> Unit,
    ) {
        var explicitStop = false
        if ((cancelled || recoverableFailure) && recoverInterruptedTurns) {
            try {
                turnStore.releaseTurnForRecovery(turnAgentId, id)
                return
            } catch (_: TurnCancellingException) {
                // Stop won the race with teardown or disconnect. Retire the turn instead of scheduling recovery.
                explicitStop = true
            }
        } else if (cancelled || recoverableFailure) {
            val active = turnStore.getTurnState(turnAgentId)
            explicitStop = active?.turnId == id && active.cancelling
        }
        try {
            if (cancelled || explicitStop) onStopped(explicitStop)
        } finally {
            turnStore.releaseAndWake(turnAgentId, TurnLeaseId(id))
        }
    }

    override suspend fun completeToolCall(completed: AgentCommit.CompletedTool): Int {
        suspend fun complete(): Int {
            val lease = currentCoroutineContext()[OwnedRuntimeTurn]?.takeIf { it.runtime === this }?.lease
            return if (lease != null) requireCurrentProvider().completeToolCall(lease.host, completed)
            else delegate.completeToolCall(completed)
        }
        val pending = delegate.pendingToolFor(completed)
            ?: return complete()
        val toolName = pending.loggingToolName()
            ?: return complete()
        val toolLogger = logger.tool(toolName, pending.callId)
        return try {
            complete().also {
                toolLogger.info { "Tool call completed by host." }
            }
        } catch (cancellation: CancellationException) {
            toolLogger.info { "Host tool call completion cancelled." }
            throw cancellation
        } catch (failure: Throwable) {
            toolLogger.error(failure) { "Host tool call completion failed." }
            throw failure
        }
    }
}

private fun List<Tool>.closeAll(logger: KLogger) {
    asReversed().forEach { tool ->
        try {
            tool.close()
        } catch (failure: Throwable) {
            logger.warn(failure) { "Failed to close Agent tool." }
        }
    }
}

private inline fun <Result> List<Tool>.closeOnFailure(
    block: () -> Result,
): Result =
    try {
        block()
    } catch (failure: Throwable) {
        asReversed().forEach { tool ->
            try {
                tool.close()
            } catch (closeFailure: Throwable) {
                failure.addSuppressed(closeFailure)
            }
        }
        throw failure
    }

private fun KLogger.logClosed(
    failure: Throwable?,
    closedMessage: String,
    failedMessage: String,
) {
    if (failure == null || failure is CancellationException) {
        info { closedMessage }
    } else {
        error(failure) { failedMessage }
    }
}

private fun KodexAgentState.pendingToolFor(
    completed: AgentCommit.CompletedTool,
): PendingToolCall? {
    val callId = completed.callId ?: return null
    return (state.value as? KodexAgentStateValue.ToolPending)
        ?.events
        ?.firstOrNull { pending -> pending.callId == callId }
}

internal fun PendingToolCall.loggingToolName(): String? {
    val name = toolName ?: return null
    return toolNamespace?.let { namespace -> "$namespace.$name" } ?: name
}

private val RuntimeLogger: KLogger by lazy {
    KotlinLogging.logger {}.global()
}
