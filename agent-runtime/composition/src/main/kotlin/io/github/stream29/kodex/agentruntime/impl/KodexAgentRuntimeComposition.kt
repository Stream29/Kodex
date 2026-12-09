package io.github.stream29.kodex.agentruntime.impl

import kotlin.uuid.Uuid
import io.github.stream29.kodex.agentruntime.contract.AgentResumeNotAdmittedException
import kotlinx.coroutines.ensureActive
import io.github.oshai.kotlinlogging.KLogger
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentruntime.contract.AcpTurnDriver
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AgentStopEvent
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserver
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserverContext
import io.github.stream29.kodex.agentruntime.contract.ConcurrentAgentRuntimeResumeException
import io.github.stream29.kodex.agentruntime.contract.PendingAwaitDeadline
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.ReconfigureExecutionResult
import io.github.stream29.kodex.agentstate.contract.canAppendUserMessage
import io.github.stream29.kodex.agentstate.contract.clearPending
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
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
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlEnvelope
import io.github.stream29.kodex.agentturn.contract.TurnHasPendingControlsException
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.tool.awaitevent.AwaitEventInput
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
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
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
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
import kotlin.time.Clock

internal interface ResumableAgentLayer : KodexAgentState {
    suspend fun resume()
}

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
    environmentId: String,
    recoverInterruptedTurns: Boolean = false,
    awaitLifecycleObserver: AwaitLifecycleObserver? = coroutineContext[AwaitLifecycleObserverContext]?.observer,
): AgentRuntime {
    val sessionLogger = RuntimeLogger.session(storage.agentId?.value)
    return try {
        val logger = sessionLogger.agent()
        val runtime = try {
            val invocationId = Uuid.random().toString()
            val fixedTools = fixedTools(dependencies, invocationId, environmentId)
            val acpTurnDriver = dependencies.acpDriverFactory?.invoke(this, dependencies)
            val delegate = fixedTools.tools.closeOnFailure {
                compactionRuntime(
                    modelCatalog = dependencies.modelCatalog,
                    modelResolver = dependencies.modelResolver,
                    logger = logger,
                )
                    .toolRuntime(
                        tools = fixedTools.tools,
                        logger = logger,
                    )
                    .also {
                        coroutineContext.job.invokeOnCompletion {
                            runCatching { acpTurnDriver?.close() }
                            fixedTools.tools.closeAll(logger)
                        }
                    }
            }
            logger.info { "Agent runtime opened." }
            coroutineContext.job.invokeOnCompletion { failure ->
                logger.logClosed(
                    failure = failure,
                    closedMessage = "Agent runtime closed.",
                    failedMessage = "Agent runtime closed after a failure.",
                )
            }
            AgentRuntimeImpl(
                delegate = delegate,
                unifiedExecToolClient = fixedTools.unifiedExecToolClient,
                acpTurnDriver = acpTurnDriver,
                logger = logger,
                clock = dependencies.clock,
                invocationId = invocationId,
                admitTurn = admitTurn,
                turnStore = turnStore,
                recoverInterruptedTurns = recoverInterruptedTurns,
                awaitLifecycleObserver = awaitLifecycleObserver,
            ).also { it.observeParkedLifecycleAwaits() }
        } catch (failure: Throwable) {
            logger.error(failure) { "Agent runtime failed to open." }
            throw failure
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

private const val TURN_HEARTBEAT_INTERVAL_MS: Long = 1_000L

private interface ActiveTurnLease {
    val turnId: String
    val controlMirror: StateFlow<List<TurnControlEnvelope>>
    suspend fun tryFinishIfIdle(): Boolean
    suspend fun finishAndWake()
}

@OptIn(ExperimentalAtomicApi::class, ExperimentalCoroutinesApi::class, kotlin.uuid.ExperimentalUuidApi::class)
private class AgentRuntimeImpl(
    private val delegate: ResumableAgentLayer,
    override val unifiedExecToolClient: UnifiedExecClient,
    private val acpTurnDriver: AcpTurnDriver?,
    private val logger: KLogger,
    private val clock: Clock,
    override val invocationId: String,
    private val admitTurn: suspend (() -> Unit) -> Unit,
    override val turnStore: TurnStore,
    private val recoverInterruptedTurns: Boolean,
    private val awaitLifecycleObserver: AwaitLifecycleObserver?,
) : AgentRuntime, KodexAgentState by delegate {
    private val emptyAcpOptions = MutableStateFlow<List<AcpConfigOption>>(emptyList())
    override val acpConfigOptions: StateFlow<List<AcpConfigOption>> =
        acpTurnDriver?.liveConfigOptions ?: emptyAcpOptions.asStateFlow()

    override suspend fun setAcpConfigOption(configId: String, value: String): List<AcpConfigOption> {
        val driver = checkNotNull(acpTurnDriver) { "ACP turn driver is not configured for this runtime." }
        return driver.setConfigOption(delegate, configId, value)
    }

    override suspend fun produceAcpHandoffSummary(snapshotIndex: Int): String? =
        acpTurnDriver?.produceHandoffSummary(delegate, snapshotIndex)

    override suspend fun closeAcpBridge() {
        acpTurnDriver?.closeBridge()
    }

    override suspend fun onEnvironmentDisconnected(environmentId: String, generation: Long) {
        acpTurnDriver?.onEnvironmentDisconnected(environmentId, generation)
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
            val result = delegate.reconfigureExecution(
                expectNonce = expectNonce,
                targetEnvironmentId = targetEnvironmentId,
                targetCwd = targetCwd,
                targetRunner = targetRunner,
                advanceWindow = advanceWindow,
                checkpoint = checkpoint,
            )
            if (result.matched) {
                acpTurnDriver?.closeBridge()
            }
            result
        } finally {
            needsSubmittedSteerDrain.store(false)
        }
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

    override suspend fun resume(): Unit = runAdmittedTurn()

    override suspend fun resume(onAccepted: () -> Unit): Unit = runAdmittedTurn(onAccepted = onAccepted)

    override suspend fun resumeWithFailureObservation(
        onAccepted: (() -> Unit)?,
        onFailureReported: () -> Unit,
    ): Unit = runAdmittedTurn(onAccepted = onAccepted, onFailureReported = onFailureReported)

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
        onAccepted: (() -> Unit)? = null,
        onFailureReported: (() -> Unit)? = null,
    ) {
        var completedNormally = false
        var started = false
        withRunningTurn(
            onStopped = {
                if (started) {
                    delegate.clearPending()
                    if (currentRunnerOrNull() is AgentRunnerSettings.Acp) {
                        commitAcpCancelledIfNonTerminal()
                        val queuedUserInputs = turnStore.listControls(turnAgentId).filter { envelope ->
                            (envelope.control as? TurnControl.Steer)?.events?.let { events ->
                                events.isNotEmpty() && events.all { it is StableUserMessage }
                            } == true
                        }
                        turnStore.removeControlsBatch(turnAgentId, queuedUserInputs.map { it.raw })
                    }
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
            started = wake == null
            try {
                // Self-heal any non-PendingAwait ordinary PendingToolCall / PendingAcpToolCall /
                // PendingServerToolSearch left orphaned by a prior crash without replaying side effects.
                delegate.healOrphanedPendingRecords("tool execution interrupted before completion")
                if (wake != null) {
                    if (resolvePendingAwaitEvents(wake) != AwaitResolution.Completed) {
                        completedNormally = true
                        return@withRunningTurn
                    }
                    started = true
                }
                logger.info { "Agent turn started." }
                var parkedOnAwaitEvent = false
                while (true) {
                    needsSubmittedSteerDrain.store(false)
                    parkedOnAwaitEvent = false
                    val resumeControls = lease.controlMirror.value
                        .ifEmpty { turnStore.listControls(turnAgentId) }
                        .filter { it.control is TurnControl.Resume }
                    val hadResumeControl = resumeControls.isNotEmpty()
                    if (hadResumeControl) {
                        turnStore.removeControlsBatch(turnAgentId, resumeControls.map { it.raw })
                    }
                    val currentRunner = currentRunnerOrNull()
                    when (currentRunner) {
                        null, is AgentRunnerSettings.Responses -> delegate.resume()
                        is AgentRunnerSettings.Acp -> {
                            val driver = checkNotNull(acpTurnDriver) {
                                "ACP turn driver is not configured for this runtime."
                            }
                            driver.runTurn(delegate, lease.controlMirror, hadResumeControl)
                            // ACP has one remote prompt per turn. Its output/tools have settled;
                            // queued controls need a new lease, even when the prompt ended naturally.
                            lease.finishAndWake()
                            break
                        }
                    }
                    val pending = delegate.state.value as? KodexAgentStateValue.ToolPending
                    if (pending != null) {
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
                            continue
                        }
                        val awaitEvents = pending.events.filterIsInstance<PendingAwait>()
                        if (awaitEvents.isNotEmpty() && resolvePendingAwaitEvents() != AwaitResolution.Parked) {
                            continue
                        }
                        if (awaitEvents.isNotEmpty()) {
                            parkedOnAwaitEvent = true
                        }
                    }
                    if (!lease.tryFinishIfIdle()) {
                        if (hasWakeableSteer()) {
                            continue
                        }
                    }
                    break
                }
                if (parkedOnAwaitEvent) {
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
                if (acceptedStart && mutableStopEvents.tryEmit(AgentStopEvent.UnhandledError(failure.message))) {
                    onFailureReported?.invoke()
                }
                logger.error(failure) { "Agent turn failed." }
                throw failure
            }
        }
        if (completedNormally && needsSubmittedSteerDrain.exchange(false)) {
            recheckSubmittedSteerAfterTurnRelease()
        }
    }

    private suspend fun currentRunnerOrNull(): AgentRunnerSettings? {
        val latest = delegate.latestIndex.value
        if (latest < 0) return null
        return runCatching { delegate.storage.getSettingsAt(latest).runner }.getOrNull()
    }

    private suspend fun commitAcpCancelledIfNonTerminal() {
        delegate.modify { storage ->
            val latest = storage.latestIndex()
            if (latest < 0) return@modify
            val lastType = storage.getLastCommitsIn(0..latest, AgentCommitType.StatePhaseCommitTypes, limit = 1)
                .lastOrNull()
                ?.commit
                ?.commitType
            if (lastType != null && lastType !in AgentCommitType.TurnTerminalTypes) {
                storage.commit(
                    listOf(
                        StableTurnAborted(
                            reason = TurnAbortReason.Cancelled,
                            message = "ACP turn cancelled.",
                        ),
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
        withRunningTurn { _ ->
            try {
                when (currentRunnerOrNull()) {
                    null, is AgentRunnerSettings.Responses -> delegate.compact(trigger, reason, phase)
                    is AgentRunnerSettings.Acp -> {
                        val driver = checkNotNull(acpTurnDriver) {
                            "ACP turn driver is not configured for this runtime."
                        }
                        driver.compact(delegate, trigger, reason, phase)
                    }
                }
            } finally {
                // Per AgentRuntime.compact contract, standalone compaction preserves queued steer
                // without consuming it or automatically launching a resume turn on completion.
                needsSubmittedSteerDrain.store(false)
            }
        }

    override suspend fun submit(events: List<AgentCommit.Steerable>) {
        if (events.isEmpty()) return
        delegate.steer(events)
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
        if (runningTurnSlot.value == null && isActive && isWakeableStateForSubmittedSteer()) {
            launchBackgroundResume()
        }
    }

    private suspend fun recheckSubmittedSteerAfterTurnRelease() {
        if (runningTurnSlot.value == null && isActive && hasWakeableSteer()) {
            launchBackgroundResume()
        }
    }

    private fun launchBackgroundResume() {
        launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                resume()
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

        val hasSteer = turnStore.listPendingSteers(turnAgentId).isNotEmpty()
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
        onStopped: suspend () -> Unit = {},
        block: suspend (ActiveTurnLease) -> T,
    ): T {
        val turn = currentCoroutineContext().job
        var turnId: String? = null
        var releasedTurnStore = false
        var cancellation: CancellationException? = null
        var recoverableInterruption: RecoverableTurnInterruptionException? = null
        var heartbeatJob: Job? = null
        var cancelWatcherJob: Job? = null
        var controlMirrorJob: Job? = null
        val mutableControlMirror = MutableStateFlow<List<TurnControlEnvelope>>(emptyList())
        val lease = object : ActiveTurnLease {
            override val turnId: String
                get() = requireNotNull(turnId)
            override val controlMirror: StateFlow<List<TurnControlEnvelope>> = mutableControlMirror.asStateFlow()

            override suspend fun finishAndWake() = withContext(NonCancellable) {
                val id = requireNotNull(turnId)
                try {
                    turnStore.finishTurnAndWake(turnAgentId, id)
                    releasedTurnStore = true
                } catch (cancelling: TurnCancellingException) {
                    throw CancellationException("Turn $id is cancelling.", cancelling)
                } catch (_: TurnInvalidException) {
                    releasedTurnStore = true
                }
            }

            override suspend fun tryFinishIfIdle(): Boolean {
                val id = turnId ?: return true
                return try {
                    turnStore.finishTurn(turnAgentId, id, force = false)
                    releasedTurnStore = true
                    true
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
            mutableControlMirror.value = turnStore.listControls(turnAgentId)
            controlMirrorJob = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    turnStore.subscribeControls(turnAgentId).collect { controls ->
                        mutableControlMirror.value = controls
                    }
                } catch (_: CancellationException) {
                    // Normal teardown.
                } catch (failure: Throwable) {
                    logger.warn(failure) { "Turn controlMirror subscription failed." }
                }
            }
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
            return block(lease)
        } catch (cancelled: CancellationException) {
            cancellation = cancelled
            throw cancelled
        } catch (recoverable: RecoverableTurnInterruptionException) {
            recoverableInterruption = recoverable
            throw recoverable
        } finally {
            withContext(NonCancellable) {
                heartbeatJob?.cancel()
                cancelWatcherJob?.cancel()
                controlMirrorJob?.cancel()
                heartbeatJob?.join()
                cancelWatcherJob?.join()
                controlMirrorJob?.join()
                val id = turnId
                if (id != null && !releasedTurnStore) {
                    try {
                        finishInterruptedTurn(
                            id = id,
                            cancelled = cancellation != null,
                            recoverableFailure = recoverableInterruption != null,
                            onStopped = onStopped,
                        )
                    } catch (_: TurnInvalidException) {
                        // The lease expired or was deleted. Do not mutate history under another owner.
                    } catch (failure: Throwable) {
                        cancellation?.takeIf { it !== failure }?.addSuppressed(failure)
                        recoverableInterruption?.takeIf { it !== failure }?.addSuppressed(failure)
                        logger.warn(failure) { "Failed to release Agent turn $id." }
                    }
                }
            }
            runningTurnSlot.compareAndSet(turn, null)
            if (turnId != null) acquiredLease.compareAndSet(turn to turnId, null)
        }
    }

    private suspend fun finishInterruptedTurn(
        id: String,
        cancelled: Boolean,
        recoverableFailure: Boolean,
        onStopped: suspend () -> Unit,
    ) {
        var explicitStop = cancelled
        if ((cancelled || recoverableFailure) && recoverInterruptedTurns) {
            try {
                turnStore.releaseTurnForRecovery(turnAgentId, id)
                return
            } catch (_: TurnCancellingException) {
                // Stop won the race with teardown or disconnect. Retire the turn instead of scheduling recovery.
                explicitStop = true
            }
        }
        try {
            if (explicitStop) onStopped()
        } finally {
            turnStore.finishTurn(turnAgentId, id, force = true)
        }
    }

    override suspend fun completeToolCall(completed: AgentCommit.CompletedTool): Int {
        val pending = delegate.pendingToolFor(completed)
            ?: return delegate.completeToolCall(completed)
        val toolName = pending.loggingToolName()
            ?: return delegate.completeToolCall(completed)
        val toolLogger = logger.tool(toolName, pending.callId)
        return try {
            delegate.completeToolCall(completed).also {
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

private fun ResumableAgentLayer.pendingToolFor(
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
