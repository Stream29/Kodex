package io.github.stream29.kodex.agentruntime.impl

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.prefix.impl.AgentContextPrefixResolver
import io.github.stream29.kodex.agentcontext.prefix.render.render
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.AgentLlmProviderRegistry
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.canCompact
import io.github.stream29.kodex.agentstate.contract.canRequestLlm
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.impl.AgentStateExecution
import io.github.stream29.kodex.agentstate.impl.KodexAgentState
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstate.impl.TurnExecutionObservation
import io.github.stream29.kodex.agentstate.impl.TurnExecutionObserver
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecutionAction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.PendingClearPartiallyCommittedCode
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.candidateIndex
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.openai.resolvedAutoCompactionTokenLimit
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.unifiedexec.TerminalExecutionStatus
import io.github.stream29.kodex.tool.unifiedexec.UnifiedExecClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Instant
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

internal fun composeMasterAgentRuntime(
    storage: MutableKodexAgentStorage,
    answerAskUser: suspend (AskId, RequestUserInputResponse) -> AskUserEntry,
    dependencies: KodexAgentDependencies,
    turnStore: TurnStore,
    recoverInterruptedTurns: Boolean,
    acpBridgeRegistry: AcpBridgeRegistry?,
    streamPublisher: TurnStreamPublisher?,
    executionReconfigureHooks: ExecutionReconfigureHooks,
): AgentRuntime = KodexAgentState(storage, answerAskUser, clock = dependencies.clock).buildMasterAgentRuntime(
    dependencies = dependencies,
    turnStore = turnStore,
    recoverInterruptedTurns = recoverInterruptedTurns,
    acpBridgeRegistry = acpBridgeRegistry,
    streamPublisher = streamPublisher,
    executionReconfigureHooks = executionReconfigureHooks,
)

/**
 * A disposable entry point for one Agent. Providers and worker coroutines are not retained
 * between turns. Terminal handles and ACP bridges belong to the host's registries.
 */
@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
public fun KodexAgentState.buildMasterAgentRuntime(
    dependencies: KodexAgentDependencies,
    turnStore: TurnStore = checkNotNull(dependencies.turnStore),
    recoverInterruptedTurns: Boolean = false,
    responsesProvider: AgentLlmProvider? = null,
    acpBridgeRegistry: AcpBridgeRegistry? = null,
    streamPublisher: TurnStreamPublisher? = null,
    defaultResponsesProviderId: String? = null,
    executionReconfigureHooks: ExecutionReconfigureHooks = ExecutionReconfigureHooks.NoOp,
): AgentRuntime = ComposedRuntime(
    this, dependencies, turnStore, recoverInterruptedTurns,
    responsesProvider, acpBridgeRegistry, streamPublisher, defaultResponsesProviderId, executionReconfigureHooks,
    Uuid.random().toString(),
)

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
private class ComposedRuntime(
    private val state: KodexAgentState,
    private val dependencies: KodexAgentDependencies,
    private val store: TurnStore,
    private val recoverInterruptedTurns: Boolean,
    private val responsesOverride: AgentLlmProvider?,
    private val acpBridgeRegistry: AcpBridgeRegistry?,
    private val streamPublisher: TurnStreamPublisher?,
    private val defaultResponsesProviderId: String?,
    private val executionReconfigureHooks: ExecutionReconfigureHooks,
    override val invocationId: String,
) : AgentRuntime, KodexAgentState by state {
    private val mutableStorage = state.storage as? MutableKodexAgentStorage
        ?: error("Turn composition requires mutable storage.")
    override val agentId: AgentId = checkNotNull(storage.agentId) { "Turn composition requires an Agent ID." }

    // Tool definitions and the borrowed client are not execution owners. State-bound tools use
    // this facade, which routes completions through the coroutine-local provider host.
    private val fixedTools by lazy { fixedTools(dependencies, invocationId) }
    override val unifiedExecToolClient: UnifiedExecClient get() = fixedTools.unifiedExecToolClient

    private val prefixResolver = AgentContextPrefixResolver(
        dependencies.contextSettings,
        dependencies.remoteContextProvider?.let { remote ->
            { id, path, sources ->
                val frontier = storage.currentMainTrackFrontier()
                val cwd = storage.getSettingsAt(frontier.mainTrackIndex).cwd
                if (id == null) null else remote(id, cwd.copy(path = path), sources)
            }
        },
    )

    override val llmProviders: AgentLlmProviderRegistry = AgentLlmProviderRegistry { id, cwd, config ->
        when (config) {
            is AgentProviderConfig.Acp -> dependencies.acpProviderFactory?.create(id, cwd, config, dependencies)
            is AgentProviderConfig.Responses -> responsesOverride ?: ResponsesLlmProvider(
                client = dependencies.client,
                toolSpecs = fixedTools.tools.map { it.spec } + dependencies.additionalToolSpecs,
                providerResolver = dependencies.providerResolver,
                environmentNames = dependencies.registeredEnvironmentNames,
                contextBudgetTokens = {
                    (dependencies.modelResolver?.invoke(it.providerId, it.model) ?: dependencies.modelCatalog.resolve(it.model))
                        .resolvedAutoCompactionTokenLimit(null)
                },
                replayPrefix = { prefixResolver.resolve(it, id).render() },
                clock = dependencies.clock,
            )
        }
    }

    override suspend fun drainControls(onLeaseAcquired: () -> Unit) {
        withTurn(onLeaseAcquired) { run() }
    }

    override suspend fun consumeSteer(events: List<AgentCommit.Steerable>): Int =
        ownedRunner().domain().consumeSteer(events)

    override suspend fun completeToolCall(completed: AgentCommit.CompletedTool): Int =
        ownedRunner().domain().completeToolCall(completed)

    override suspend fun clearPending(includeAwaits: Boolean, onCommitted: (Int) -> Unit): Int =
        inTurn { domain().clearPending(includeAwaits, onCommitted) }

    override suspend fun compact(trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase): Int =
        inTurn { compactAt(trigger, reason, phase) }

    override suspend fun switchLlm(request: SwitchLlmRequest): SwitchLlmResult = inTurn { switch(request) }

    override suspend fun switchLlm(request: SwitchLlmRequest, targetCodec: SwitchCodec): SwitchLlmResult =
        inTurn { switch(request, targetCodec) }

    private suspend fun ownedRunner(): TurnRunner =
        currentCoroutineContext()[OwnedTurn]?.takeIf { it.runtime === this }?.runner ?: throw TurnOwnershipLost()

    private suspend fun <T> inTurn(action: suspend TurnRunner.() -> T): T {
        val active = currentCoroutineContext()[OwnedTurn]
        return if (active?.runtime === this) action(active.runner) else withTurn({}, action)
    }

    private suspend fun <T> withTurn(onLeaseAcquired: () -> Unit, action: suspend TurnRunner.() -> T): T = supervisorScope {
        val leaseId = TurnLeaseId(Uuid.random().toString())
        val lease = store.startTurn(agentId, leaseId)
        val release = TurnRelease()
        val controls = ControlsMirror(store, agentId, leaseId)
        var observation: TurnExecutionObservation? = null
        var outcome = TurnExecutionObservation.Outcome.Failure
        var ranTurn = false
        var failure: Throwable? = null
        val worker = async(start = CoroutineStart.LAZY) {
            val initial = (store.getTurnState(agentId) as? TurnState.Active)
                ?.takeIf { it.leaseId == leaseId } ?: throw TurnOwnershipLost()
            if (initial.phase == TurnPhase.Cancelling) throw TurnStopRequested()
            val (_, frontier) = mutableStorage.beginTurn()
            if (!store.transitionTurnState(agentId, initial, initial.copy(turnClock = frontier.turnClock))) {
                if ((store.getTurnState(agentId) as? TurnState.Active)?.phase == TurnPhase.Cancelling) throw TurnStopRequested()
                throw TurnOwnershipLost()
            }
            onLeaseAcquired()
            controls.refresh()
            val host = RuntimeProviderHost(
                mutableStorage, store, agentId, leaseId, frontier,
                currentCoroutineContext().job, controls, dependencies.clock, streamPublisher,
            )
            val observation = currentCoroutineContext()[TurnExecutionObserver]?.start?.invoke(agentId, leaseId.value, false)
                .also { observation = it }
            val runner = TurnRunner(host, controls, leaseId, release, observation)
            try {
                withContext(OwnedTurn(this@ComposedRuntime, runner) + (observation ?: EmptyCoroutineContext)) { action(runner) }
            } finally {
                ranTurn = runner.ranTurn
            }
        }
        val controlsObserver = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                controls.observe()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                worker.cancel(CancellationException("Control subscription failed.", e))
            }
        }
        val leaseObserver = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                store.subscribeTurnState(agentId).collect { active ->
                    if (!release.finishing) when {
                        active !is TurnState.Active || active.leaseId != leaseId -> worker.cancel(TurnOwnershipLost())
                        active.phase == TurnPhase.Cancelling -> worker.cancel(TurnStopRequested())
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                worker.cancel(CancellationException("Turn subscription failed.", e))
            }
        }
        val heartbeats = launch {
            val interval = ((lease.deadlineEpochMs - dependencies.clock.now().toEpochMilliseconds()) / 3)
                .coerceIn(10L, 1_000L)
            while (true) {
                delay(interval)
                if (release.finishing) continue
                try {
                    store.heartbeatTurn(agentId, leaseId)
                } catch (e: TurnInvalidException) {
                    worker.cancel(TurnOwnershipLost().apply { initCause(e) })
                    break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    worker.cancel(CancellationException("Turn heartbeat failed.", e))
                    break
                }
            }
        }
        try {
            worker.await().also {
                outcome = if (release.parked) TurnExecutionObservation.Outcome.Parked else TurnExecutionObservation.Outcome.Success
            }
        } catch (e: Throwable) {
            failure = e
            outcome = when (e) {
                is TurnStopRequested, is TurnCancellingException -> TurnExecutionObservation.Outcome.Cancelled
                is TurnOwnershipLost, is TurnInvalidException, is RecoverableTurnInterruptionException ->
                    TurnExecutionObservation.Outcome.Interrupted
                is CancellationException -> TurnExecutionObservation.Outcome.Cancelled
                else -> TurnExecutionObservation.Outcome.Failure
            }
            if (e !is CancellationException || e.cause != null) {
                logger.warn(e) { "Turn $leaseId for agent $agentId ended: ${openAiFailureSummary(e)}" }
            }
            throw e
        } finally {
            withContext(NonCancellable) {
                try {
                    // Stop all callbacks before releasing the lease.
                    worker.cancelAndJoin()
                    controlsObserver.cancelAndJoin()
                    leaseObserver.cancelAndJoin()
                    heartbeats.cancelAndJoin()
                    if (!release.released) {
                        val live = store.getTurnState(agentId) as? TurnState.Active
                        if (live?.leaseId == leaseId) {
                            val recover = live.phase != TurnPhase.Cancelling && recoverInterruptedTurns &&
                                (failure is RecoverableTurnInterruptionException || failure is CancellationException)
                            if (!recover) {
                                val frontier = storage.currentMainTrackFrontier()
                                if (storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex) is AgentState.ToolPending) {
                                    // Use the lease's clock, not a newer clock observed in storage.
                                    if (live.turnClock != frontier.turnClock) throw TurnOwnershipLost()
                                    val host = RuntimeProviderHost(
                                        mutableStorage, store, agentId, leaseId, frontier, worker, controls,
                                        dependencies.clock, streamPublisher,
                                    ).pendingCleanupHost()
                                    val current = host.currentFrontier()
                                    val active = resolveProvider(current)
                                    KodexAgentState(
                                        mutableStorage, state::answerAskUser, AgentStateExecution(active, host), dependencies.clock,
                                    ).clearPending(includeAwaits = false)
                                }
                                try {
                                    store.releaseAndWake(agentId, leaseId)
                                    release.released = true
                                } catch (_: TurnInvalidException) {
                                    // Watchdog owns eviction.
                                }
                            }
                        }
                    }
                } catch (cleanup: Exception) {
                    if (failure != null && failure !== cleanup) cleanup.addSuppressed(failure)
                    throw cleanup
                } finally {
                    observation?.finish(outcome, ranTurn)
                }
            }
        }
    }

    private class TurnRelease {
        @Volatile var finishing = false
        var released = false
        var parked = false
    }

    private suspend fun resolveProvider(frontier: MainTrackFrontier): AgentLlmProvider {
        val settings = storage.getSettingsAt(frontier.mainTrackIndex)
        return llmProviders.resolve(agentId, settings.cwd, settings.runner.providerConfig)
            ?: throw RejectedControl("TARGET_UNAVAILABLE", "No provider is configured for the current binding.")
    }

    private inner class TurnRunner(
        private val host: RuntimeProviderHost,
        private val controls: ControlsMirror,
        private val leaseId: TurnLeaseId,
        private val release: TurnRelease,
        private val observation: TurnExecutionObservation?,
    ) {
        var ranTurn = false
            private set

        private suspend fun provider(frontier: MainTrackFrontier? = null): AgentLlmProvider =
            resolveProvider(frontier ?: host.currentFrontier())

        suspend fun domain(active: AgentLlmProvider? = null): KodexAgentState =
            KodexAgentState(mutableStorage, state::answerAskUser, AgentStateExecution(active ?: provider(), host), dependencies.clock)

        suspend fun switch(request: SwitchLlmRequest, codec: SwitchCodec? = null): SwitchLlmResult {
            val target = llmProviders.resolve(agentId, request.cwd, request.providerConfig)
                ?: return SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable)
            return domain(target).switchLlm(request, codec ?: target.switchCodec)
        }

        suspend fun compactAt(trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase): Int {
            host.phase(TurnPhase.Compacting)
            return domain().compact(trigger, reason, phase).also { host.phase(TurnPhase.Running) }
        }

        suspend fun run() {
            var resumeReason: ResumeReason? = null
            var continuation = false
            var dispatchTools = false
            var noProgress = 0
            while (true) {
                val frontier = host.currentFrontier()
                val phase = storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)
                val snapshot = controls.current()
                val head = snapshot.commands.firstOrNull()
                val selection = if (phase is AgentState.ToolPending && (head is TurnControl.Steer || head is TurnControl.AwaitTimeout))
                    ControlSelection.ResumeBehindSteers else ControlSelection.Head
                val candidate = snapshot.commands.getOrNull(snapshot.commands.candidateIndex(selection))
                var inputs = emptyList<AgentCommit.Steerable>()
                var selectedProvider: AgentLlmProvider? = null
                var beforeInputs = frontier.mainTrackIndex
                if (candidate != null) {
                    val command = candidate
                    val validEpoch = command.targetEpoch == null || command.targetEpoch == frontier.revertClock
                    // ACP checks device availability without attaching or consuming the input first.
                    val unavailable = try {
                        if (validEpoch && command is TurnControl.Steer && command.events.isNotEmpty() && beforeInputs >= 0) {
                            selectedProvider = provider(frontier)
                            selectedProvider.beforeConsumeSteer(host, storage.getSettingsAt(beforeInputs))
                        }
                        null
                    } catch (e: RejectedControl) {
                        e
                    }
                    try {
                        if (!controls.dequeue(snapshot, command, selection)) continue
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: TurnInvalidException) {
                        throw e
                    } catch (e: TurnCancellingException) {
                        throw e
                    } catch (e: Exception) {
                        // A failed dequeue receipt does not establish that the command is still queued.
                        throw IllegalStateException(
                            "Dequeue outcome is unknown for control ${command.commandId}: ${openAiFailureSummary(e)}", e,
                        )
                    }
                    if (command is TurnControl.AwaitTimeout) {
                        if (!validEpoch || phase !is AgentState.AwaitPending ||
                            phase.events.none { it.callId == command.callId }
                        ) continue
                    } else if (!validEpoch) {
                        report(command, "STALE_EPOCH",
                            "Timeline epoch mismatch: expected ${command.targetEpoch?.value}, actual ${frontier.revertClock.value}.")
                        continue
                    }
                    observation?.command(command, command is TurnControl.Resume && command.interruptedAtIndex != null)
                    var reverted = false
                    try {
                        if (unavailable != null) throw unavailable
                        when (command) {
                            is TurnControl.Steer -> {
                                if (command.events.isEmpty()) continue
                                val provider = selectedProvider
                                    ?: throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
                                val remainingEvents = if (phase is AgentState.AwaitPending) {
                                    val settledTerminalIds = settleAwaits(phase.events, dependencies.clock.now()) { false }
                                    beforeInputs = host.currentFrontier().mainTrackIndex
                                    command.events.filterNot {
                                        it is StableTerminalExitedEvent && it.terminalId in settledTerminalIds
                                    }
                                } else command.events
                                if (remainingEvents.isNotEmpty()) domain(provider).consumeSteer(remainingEvents)
                                continuation = true
                                if (remainingEvents.isEmpty()) continue
                                inputs = remainingEvents
                            }
                            is TurnControl.AwaitTimeout -> {
                                check(phase is AgentState.AwaitPending)
                                val now = dependencies.clock.now()
                                settleAwaits(phase.events, now) {
                                    it.callId == command.callId || it.timeoutAt?.let { deadline -> deadline <= now } == true
                                }
                                continuation = true
                                continue
                            }
                            is TurnControl.Resume -> {
                                if (frontier.mainTrackIndex < 0) throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
                                if (!stillNeedsResume(command, frontier)) continue
                                if (command.interruptedAtIndex != null) observation?.recovery()
                                if (phase is AgentState.ToolPending) domain().clearPending(includeAwaits = false)
                                continuation = phase !is AgentState.AwaitPending
                                if (resumeReason == null || command.reason == ResumeReason.RecoveryAfterDisconnect) resumeReason = command.reason
                                dispatchTools = false
                                continue
                            }
                            is TurnControl.Compact -> {
                                if (!phase.canCompact) throw RejectedControl("PRECONDITION_FAILED", "Cannot compact with empty history or pending work.")
                                compactAt(CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
                                continue
                            }
                            is TurnControl.ClearPending -> {
                                dispatchTools = false
                                continuation = false
                                resumeReason = null
                                if (phase is AgentState.ToolPending || phase is AgentState.AwaitPending) clear(command.includeAwaits)
                                continue
                            }
                            is TurnControl.ReconfigureExecution -> {
                                reconfigure(command, frontier, phase)
                                if (continuation) resumeReason = ResumeReason.ExecutionReconfigured
                                continue
                            }
                            is TurnControl.Revert -> {
                                val head = storage.currentHead()
                                if (command.untilExclusive < 0 || command.untilExclusive.toLong() > head.headIndex.toLong() + 1) {
                                    throw RejectedControl("INVALID_PAYLOAD", "Invalid history boundary.")
                                }
                                if (frontier.mainTrackIndex >= 0 &&
                                    storage.getSettingsAt(frontier.mainTrackIndex).runner is AgentRunnerSettings.Acp &&
                                    acpBridgeRegistry == null
                                ) throw RejectedControl("UNSUPPORTED", "ACP Revert requires bridge retirement support.")
                                // Storage truncates all tracks and cancels old timeouts in its revert transaction.
                                withContext(NonCancellable) {
                                    val updated = host.revert(command.untilExclusive)
                                    reverted = true
                                    release.parked = true
                                    store.pruneControls(agentId, frontier.revertClock)
                                    var retirementFailure: Exception? = null
                                    try {
                                        acpBridgeRegistry?.closeAgent(agentId)
                                    } catch (e: Exception) {
                                        retirementFailure = e
                                        throw e
                                    } finally {
                                        try {
                                            store.publishHead(agentId, updated)
                                        } catch (e: Exception) {
                                            if (retirementFailure == null) throw e
                                            if (retirementFailure !== e) retirementFailure.addSuppressed(e)
                                        }
                                    }
                                }
                                return
                            }
                        }
                    } catch (rejection: RejectedControl) {
                        val detail = rejection.message?.takeIf { it.isNotBlank() }
                        val message = rejection.cause?.let { listOfNotNull(detail, openAiFailureSummary(it)).joinToString(" ") }
                            ?: detail ?: openAiFailureSummary(rejection)
                        report(command, rejection.code, message, rejection)
                        continue
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: MainTrackFrontierMismatchException) {
                        throw e
                    } catch (e: RevertClockMismatchException) {
                        throw e
                    } catch (e: RecoverableTurnInterruptionException) {
                        throw e
                    } catch (e: Exception) {
                        if (reverted) throw e
                        report(command, "EXECUTION_FAILED", openAiFailureSummary(e), e)
                        continue
                    }
                }

                if (phase is AgentState.ToolPending && dispatchTools) {
                    val active = provider(frontier)
                    host.phase(TurnPhase.ExecuteTool)
                    KodexToolRuntime(
                        host, fixedTools.tools, unifiedExecToolClient, dependencies.clock, logger,
                        { active.completeToolCall(host, it) },
                    ).handlePendingTools(phase)
                    host.phase(TurnPhase.Running)
                    dispatchTools = false
                    continuation = true
                    continue
                }
                if (inputs.isNotEmpty() || (continuation && phase.canRequestLlm)) {
                    val active = selectedProvider ?: provider(frontier)
                    ranTurn = true
                    host.phase(TurnPhase.RequestLlm())
                    val before = host.currentFrontier()
                    val result = active.requestLlm(host, ProviderTurn(inputs, beforeInputs, resumeReason)) {
                        prefixResolver.resolve(it, agentId).render()
                    }
                    host.phase(TurnPhase.Running)
                    val after = host.currentFrontier()
                    val next = storage.getStateAt(after.revertClock, after.mainTrackIndex)
                    dispatchTools = next is AgentState.ToolPending
                    continuation = result != RequestFinish.Finish || dispatchTools || next is AgentState.AwaitPending
                    resumeReason = null
                    val progress = after.mainTrackIndex > before.mainTrackIndex &&
                        storage.getLastCommitsIn(
                            (before.mainTrackIndex + 1)..after.mainTrackIndex,
                            AgentCommitType.All - AgentCommitType.entries.filter { !it.track.invalidatesDisplayStream }.toSet(),
                            limit = 1, expectedRevertClock = after.revertClock,
                        ).isNotEmpty()
                    if (result == RequestFinish.Finish || progress || host.hasValidPreemptingControl()) noProgress = 0
                    else check(++noProgress < 8) { "Provider made no progress after repeated continuations." }
                    continue
                }

                if (phase is AgentState.ToolPending) {
                    // No runnable control owns this batch and no tool dispatch was armed.
                    // Retire interrupted tools before returning to FIFO or publishing idle.
                    domain().clearPending(includeAwaits = false)
                    continuation = false
                    resumeReason = null
                    continue
                }
                if (finishIfIdle()) {
                    release.parked = phase is AgentState.AwaitPending
                    return
                }
                controls.refresh()
            }
        }

        private suspend fun settleAwaits(
            events: List<PendingAwaitRecord>,
            now: Instant,
            timedOut: (PendingAwaitRecord) -> Boolean,
        ): Set<EnvironmentTerminalRef> = buildSet {
            for (pending in events) {
                val completed = when (pending) {
                    is PendingAwait -> StableAwait(
                        pending.callId, pending.itemId, pending.arguments,
                        StableAwaitEventResult.Output(AwaitEventOutput(now, timedOut = timedOut(pending))),
                    )
                    is PendingSpawnTerminalAwait -> {
                        host.requireActiveTurn()
                        val snapshot = unifiedExecToolClient.snapshotTerminal(
                            pending.terminalId, pending.arguments.maxOutputTokens, pending.startedAt, timedOut(pending),
                        )
                        if (snapshot?.status == TerminalExecutionStatus.Exited ||
                            snapshot?.status == TerminalExecutionStatus.Disconnected
                        ) add(pending.terminalId)
                        StableCommandExecution(
                            pending.callId, pending.itemId, StableCommandExecutionAction.SpawnTerminal(pending.arguments),
                            if (snapshot != null) StableCommandExecutionResult.Output(snapshot)
                            else StableCommandExecutionResult.Failure(
                                "Terminal ${pending.terminalId.value} is no longer available.",
                            ),
                        )
                    }
                }
                host.settlePending(pending, completed)
            }
        }

        private suspend fun finishIfIdle(): Boolean = withContext(NonCancellable) {
            release.finishing = true
            try {
                store.finishTurnIfIdle(agentId, leaseId).also { release.released = it }
            } finally {
                if (!release.released) release.finishing = false
            }
        }

        private suspend fun clear(includeAwaits: Boolean) {
            var committed = false
            try {
                domain().clearPending(includeAwaits) { committed = true }
            } catch (e: Exception) {
                if (!committed || e is CancellationException || e is MainTrackFrontierMismatchException ||
                    e is RevertClockMismatchException || e is RecoverableTurnInterruptionException
                ) throw e
                throw RejectedControl(PendingClearPartiallyCommittedCode, "Only some pending calls were cleared.", e)
            }
        }

        private suspend fun stillNeedsResume(command: TurnControl.Resume, frontier: MainTrackFrontier): Boolean {
            val since = command.interruptedAtIndex ?: return true
            if (since > frontier.mainTrackIndex) return false
            return storage.getLastCommitsIn(
                since..frontier.mainTrackIndex, AgentCommitType.TurnTerminalTypes, limit = 1,
                expectedRevertClock = frontier.revertClock,
            ).isEmpty()
        }

        private suspend fun reconfigure(
            command: TurnControl.ReconfigureExecution,
            frontier: MainTrackFrontier,
            phase: AgentState,
        ) {
            if (frontier.mainTrackIndex < 0) throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
            if (phase is AgentState.AwaitPending || phase is AgentState.ToolPending) throw RejectedControl(
                SwitchLlmRejection.PendingTools.name, "Cannot reconfigure execution with pending tools.",
            )
            val previous = storage.getSettingsAt(frontier.mainTrackIndex)
            val request = previous.resolveIntent(command.intent, frontier.revertClock, defaultResponsesProviderId)
                ?: throw RejectedControl("INVALID_PAYLOAD", "Execution intent is not applicable to the current runner.")
            val continuation = storage.latestActiveContinuation(frontier.revertClock.value, frontier.mainTrackIndex)?.cursor
            val accepted = when (val validation = executionReconfigureHooks.validateAndNormalize(
                agentId, previous, request.cwd, request.providerConfig, continuation,
            )) {
                is ExecutionReconfigureHooks.Validation.Accepted -> validation
                is ExecutionReconfigureHooks.Validation.Rejected ->
                    throw RejectedControl(validation.reason.name, validation.detail)
            }
            val result = try {
                val actual = host.currentFrontier()
                if (actual != frontier) {
                    throw MainTrackFrontierMismatchException(frontier.turnClock, frontier.mainTrackIndex, actual)
                }
                switch(request.copy(cwd = accepted.normalizedCwd, providerConfig = accepted.normalizedConfig))
            } finally {
                accepted.releaseGuard?.invoke()
            }
            when (result) {
                is SwitchLlmResult.Applied -> withContext(NonCancellable) {
                    val applied = storage.getSettingsAt(result.commitIndex)
                    executionReconfigureHooks.onReconfigured(agentId, previous, applied, result.continuationReused)
                }
                is SwitchLlmResult.Rejected -> throw RejectedControl(
                    result.replayFailure?.let { "DIRECT_REPLAY:${it.name}" } ?: result.reason.name,
                    result.detail ?: "Execution switch rejected: ${result.reason}.",
                )
            }
        }

        private suspend fun report(command: TurnControl, code: String, message: String, cause: Exception? = null) {
            if (cause?.cause != null || (cause != null && cause !is RejectedControl)) {
                logger.warn(cause) { "Control ${command.commandId} for agent $agentId failed ($code)." }
            }
            try {
                host.requireActiveTurn()
                val kind = TurnControlJson.encodeToJsonElement(TurnControl.serializer(), command).jsonObject
                    .getValue("type").jsonPrimitive.content
                store.publishTurnError(agentId, TurnError(command.commandId, kind, code, message))
            } catch (e: Exception) {
                if (cause != null && cause !== e) e.addSuppressed(cause)
                throw e
            }
        }
    }

    private class OwnedTurn(val runtime: ComposedRuntime, val runner: TurnRunner) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<OwnedTurn>
    }
}
