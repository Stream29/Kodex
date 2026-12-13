package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost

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
import io.github.stream29.kodex.agentstate.contract.ProviderHost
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
import io.github.stream29.kodex.agentstate.contract.isLatestStateTurnAborted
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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExecutionFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.stateFrontierKind
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.completionScopeKey
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TerminalCompletionPreemptedException
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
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
import io.github.stream29.kodex.openai.compactionThreshold
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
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

private val ProgressCommitTypes: Set<AgentCommitType> =
    AgentCommitType.All -
        AgentCommitType.entries.filter { !it.track.invalidatesDisplayStream }.toSet() -
        AgentCommitType.ContinuationTypes

internal fun composeMasterAgentRuntime(
    storage: MutableKodexAgentStorage,
    answerAskUser: suspend (AskId, RequestUserInputResponse) -> AskUserEntry,
    dependencies: KodexAgentDependencies,
    turnStore: TurnStore,
    recoverInterruptedTurns: Boolean,
    acpBridgeRegistry: AcpBridgeRegistry?,
    streamPublisher: TurnStreamPublisher?,
    executionReconfigureHooks: ExecutionReconfigureHooks,
    isSubagent: Boolean,
): AgentRuntime = KodexAgentState(storage, answerAskUser, clock = dependencies.clock).buildMasterAgentRuntime(
    dependencies = dependencies,
    turnStore = turnStore,
    recoverInterruptedTurns = recoverInterruptedTurns,
    acpBridgeRegistry = acpBridgeRegistry,
    streamPublisher = streamPublisher,
    executionReconfigureHooks = executionReconfigureHooks,
    isSubagent = isSubagent,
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
    isSubagent: Boolean = false,
): AgentRuntime = ComposedRuntime(
    this, dependencies, turnStore, recoverInterruptedTurns,
    responsesProvider, acpBridgeRegistry, streamPublisher, defaultResponsesProviderId, executionReconfigureHooks,
    isSubagent,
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
    private val isSubagent: Boolean,
    override val invocationId: String,
) : AgentRuntime, KodexAgentState by state {
    private val mutableStorage = state.storage as? MutableKodexAgentStorage
        ?: error("Turn composition requires mutable storage.")
    override val agentId: AgentId = checkNotNull(storage.agentId) { "Turn composition requires an Agent ID." }

    // Tool definitions and the borrowed client are not execution owners. State-bound tools use
    // this facade, which routes completions through the coroutine-local provider host.
    private val fixedTools by lazy { fixedTools(dependencies, invocationId) }
    override val spawnTerminalClient: SpawnTerminalClient get() = fixedTools.spawnTerminalClient

    private val prefixResolver = AgentContextPrefixResolver(
        dependencies.contextSettings,
        dependencies.remoteContextProvider?.let { remote ->
            { id, path, sources ->
                val frontier = storage.currentMainTrackFrontier()
                val cwd = storage.getSettingsAt(frontier.mainTrackIndex).cwd
                if (id == null) null else remote(id, cwd.copy(path = path), sources)
            }
        },
        agentPathProvider = dependencies.loadAgentPath,
    )

    override val llmProviders: AgentLlmProviderRegistry = AgentLlmProviderRegistry { id, cwd, config ->
        when (config) {
            is AgentProviderConfig.Acp -> dependencies.acpProviderFactory?.create(id, cwd, config, dependencies)
            is AgentProviderConfig.Responses -> responsesOverride ?: ResponsesLlmProvider(
                client = dependencies.client,
                toolSpecs = fixedTools.tools.map { it.spec } + dependencies.additionalToolSpecs,
                providerResolver = dependencies.providerResolver,
                environmentNames = dependencies.registeredEnvironmentNames,
                contextBudgetTokens = { config, sessionLimit ->
                    (dependencies.modelResolver?.invoke(config.providerId, config.model) ?: dependencies.modelCatalog.resolve(config.model))
                        .compactionThreshold(sessionLimit)
                },
                replayPrefix = { prefixResolver.resolve(it, id).render() },
                clock = dependencies.clock,
            )
        }
    }

    override suspend fun drainControls(onLeaseAcquired: () -> Unit) {
        withTurn(onLeaseAcquired, failOnUnhandledError = true) { run() }
    }

    override suspend fun consumeSteer(events: List<AgentCommit.Steerable>): Int =
        ownedRunner().domainWithoutProvider().consumeSteer(events)

    override suspend fun completeToolCall(completed: AgentCommit.CompletedTool): Int =
        ownedRunner().domain().completeToolCall(completed)

    override suspend fun clearPending(includeAwaits: Boolean, onCommitted: (Int) -> Unit): Int =
        inTurn { domain().clearPending(includeAwaits, onCommitted) }

    override suspend fun clearPendingMatching(
        includeAwaits: Boolean,
        shouldClear: (PendingRecord) -> Boolean,
        onCommitted: (Int) -> Unit,
    ): Int = inTurn { domain().clearPendingMatching(includeAwaits, shouldClear, onCommitted) }

    override suspend fun compact(trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase): Int =
        inTurn { compactAt(trigger, reason, phase) }

    override suspend fun switchLlm(request: SwitchLlmRequest): SwitchLlmResult = inTurn { switch(request) }

    override suspend fun switchLlm(request: SwitchLlmRequest, targetCodec: SwitchCodec): SwitchLlmResult =
        inTurn { switch(request, targetCodec) }

    private suspend fun ownedRunner(): TurnRunner =
        currentCoroutineContext()[OwnedTurn]?.takeIf { it.runtime === this }?.runner ?: throw TurnOwnershipLost()

    private suspend fun <T> inTurn(action: suspend TurnRunner.() -> T): T {
        val active = currentCoroutineContext()[OwnedTurn]
        return if (active?.runtime === this) action(active.runner) else withTurn({}, action = action)
    }

    private suspend fun <T> withTurn(
        onLeaseAcquired: () -> Unit,
        failOnUnhandledError: Boolean = false,
        action: suspend TurnRunner.() -> T,
    ): T = supervisorScope {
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
                        active.phase == TurnPhase.Cancelling && !release.suppressStopCancel -> worker.cancel(TurnStopRequested())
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
                                val terminalFailure = failure?.takeIf { failOnUnhandledError }?.takeUnless {
                                    it is CancellationException || it is RecoverableTurnInterruptionException ||
                                        it is TurnInvalidException || it is TurnCancellingException ||
                                        it.isProviderWriteOwnershipLost()
                                }
                                if (live.phase == TurnPhase.Cancelling) {
                                    // Level 1: Stop won before durable turnClock bound to the lease.
                                    // Never confuse `null == null` with settlement; retain Cancelling lease for Watchdog.
                                    if (live.turnClock != null) {
                                        var cleanupFailure: Throwable? = null
                                        try {
                                            val stopSettled = storage.lastErrorTurnClock() == live.turnClock
                                            if (stopSettled) {
                                                // Level 2: StableError already committed for this turnClock.
                                                // Never write a duplicate StableError; best-effort publishHead before releaseAndWake.
                                                try {
                                                    store.publishHead(agentId, mutableStorage.currentHead())
                                                } catch (cancelled: CancellationException) {
                                                    throw cancelled
                                                } catch (publishFailure: Exception) {
                                                    logger.warn(publishFailure) {
                                                        "Failed to publish head after settled Stop for agent $agentId."
                                                    }
                                                }
                                            } else {
                                                // Level 3: Stop not yet settled in PG; commit via strict-CAS cleanup.
                                                val frontier = storage.currentMainTrackFrontier()
                                                if (live.turnClock != frontier.turnClock) throw TurnOwnershipLost()
                                                val host = RuntimeProviderHost(
                                                    mutableStorage, store, agentId, leaseId, frontier, worker, controls,
                                                    dependencies.clock, streamPublisher,
                                                ).pendingCleanupHost()
                                                failActiveTurn(host, leaseId.value, "stop", "CANCELLED", "Turn cancelled.")
                                            }
                                        } catch (e: Throwable) {
                                            cleanupFailure = e
                                            throw e
                                        } finally {
                                            if (cleanupFailure == null) {
                                                try {
                                                    store.releaseAndWake(agentId, leaseId)
                                                    release.released = true
                                                } catch (_: TurnInvalidException) {
                                                    // Watchdog owns eviction.
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    var pendingCleanupFailure: Throwable? = null
                                    try {
                                        val frontier = storage.currentMainTrackFrontier()
                                        if (terminalFailure != null) {
                                            // If PG is unreachable here, releaseAndWake lets Watchdog perform disconnect recovery.
                                            if (live.turnClock != frontier.turnClock) throw TurnOwnershipLost()
                                            val host = RuntimeProviderHost(
                                                mutableStorage, store, agentId, leaseId, frontier, worker, controls,
                                                dependencies.clock, streamPublisher,
                                            ).pendingCleanupHost()
                                            failActiveTurn(
                                                host, leaseId.value, "turn", "EXECUTION_FAILED",
                                                terminalFailure.failureMessage(),
                                            )
                                        } else if (storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex) is AgentState.ToolPending) {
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
                                    } catch (e: Throwable) {
                                        pendingCleanupFailure = e
                                        throw e
                                    } finally {
                                        // A storage/provider failure must not strand a non-Cancelling owned lease and its queue.
                                        try {
                                            store.releaseAndWake(agentId, leaseId)
                                            release.released = true
                                        } catch (_: TurnInvalidException) {
                                            // Watchdog owns eviction.
                                        } catch (releaseFailure: Throwable) {
                                            val primary = pendingCleanupFailure
                                            if (primary == null) throw releaseFailure
                                            if (primary !== releaseFailure) primary.addSuppressed(releaseFailure)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (cleanup: Throwable) {
                    val primary = failure
                    if (primary == null) throw cleanup
                    if (primary !== cleanup) primary.addSuppressed(cleanup)
                } finally {
                    observation?.finish(outcome, ranTurn)
                }
            }
        }
    }

    private class TurnRelease {
        @Volatile var finishing = false
        @Volatile var suppressStopCancel = false
        var released = false
        var parked = false
    }

    private suspend fun resolveProvider(frontier: MainTrackFrontier): AgentLlmProvider {
        val settings = storage.getSettingsAt(frontier.mainTrackIndex)
        return llmProviders.resolve(agentId, settings.cwd, settings.runner.providerConfig)
            ?: throw RejectedControl("TARGET_UNAVAILABLE", "No provider is configured for the current binding.")
    }

    private suspend fun failActiveTurn(
        host: ProviderHost,
        commandId: String,
        kind: String,
        code: String,
        message: String,
    ) {
        val frontier = host.currentFrontier()
        val pending = if (frontier.mainTrackIndex >= 0) {
            (storage.getLastCommitsIn(
                0..frontier.mainTrackIndex, AgentCommitType.UnstableTypes, 1, frontier.revertClock,
            ).lastOrNull()?.commit as? UnstableSnapshot)?.events.orEmpty()
        } else {
            emptyList()
        }
        val failedToolCommits = pending.mapNotNull {
            it.toFailedCommitOrNull("tool execution interrupted before completion")
        }
        val preservedAcpContinuation = if (
            frontier.mainTrackIndex >= 0 &&
            failedToolCommits.any { it.commitType in AgentCommitType.ContinuationInvalidatingTypes }
        ) {
            storage.getSettingsAtOrNull(frontier.mainTrackIndex)?.let { settings ->
                storage.activeAcpContinuationWithIndex(settings, frontier)?.let { active ->
                    StableContinuation(active.cursor, frontier.revertClock.value)
                }
            }
        } else {
            null
        }
        val commits = buildList {
            if (pending.isNotEmpty()) {
                add(UnstableSnapshot(emptyList()))
                addAll(failedToolCommits)
            }
            if (preservedAcpContinuation != null) {
                add(preservedAcpContinuation)
            }
            add(StableError(message))
        }
        host.commit(frontier, commits)

        // Disabling exit notifications for cleared non-notify terminal awaits is best-effort outside PG.
        for (record in pending) {
            if (record is PendingSpawnTerminalAwait && !record.arguments.notifyOnExit) {
                try {
                    spawnTerminalClient.disableExitNotification(record.terminalId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    logger.warn(failure) {
                        "Could not disable exit notifications for interrupted terminal ${record.terminalId.value}."
                    }
                }
            }
        }

        if (acpBridgeRegistry != null && isCompleted()) closeCompletedBridge()
        try {
            store.publishTurnError(agentId, TurnError(commandId, kind, code, message))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Failed to publish live turn error for agent $agentId after durable StableError." }
        }
    }

    private suspend fun isCompleted(): Boolean = dependencies.readCompletionStatus?.invoke(agentId) != null

    private suspend fun closeCompletedBridge() {
        try {
            acpBridgeRegistry?.closeAgent(agentId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Could not retire the completed ACP bridge for agent $agentId." }
        }
    }

    private fun Throwable.failureMessage(): String =
        message?.takeIf { it.isNotEmpty() } ?: openAiFailureSummary(this)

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

        fun domainWithoutProvider(): KodexAgentState =
            KodexAgentState(mutableStorage, state::answerAskUser, AgentStateExecution(provider = null, host = host), dependencies.clock)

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
            drain()
        }

        private suspend fun predecessorKindBeforeTrailingErrors(frontier: MainTrackFrontier): ExecutionFrontierKind {
            if (frontier.mainTrackIndex < 0) return ExecutionFrontierKind.Empty
            val latestNonError = storage.getLastCommitsIn(
                0..frontier.mainTrackIndex,
                AgentCommitType.StateHistoryTypes - AgentCommitType.Error,
                limit = 1,
                expectedRevertClock = frontier.revertClock,
            ).lastOrNull()?.commit?.commitType
            return stateFrontierKind(latestNonError)
        }

        private suspend fun requireResumeReplay(phase: AgentState, frontier: MainTrackFrontier) {
            if (phase == AgentState.Error && !predecessorKindBeforeTrailingErrors(frontier).canRequestLlm) {
                throw RejectedControl("PRECONDITION_FAILED", "Cannot resume after an error without a resumable predecessor state.")
            }
        }

        private suspend fun requireCompactReplay(phase: AgentState, frontier: MainTrackFrontier) {
            if (phase == AgentState.Error && !predecessorKindBeforeTrailingErrors(frontier).canCompact) {
                throw RejectedControl("PRECONDITION_FAILED", "Cannot compact after an error without replayable history.")
            }
        }

        private suspend fun clearStalePendingUnderError(phase: AgentState, frontier: MainTrackFrontier): MainTrackFrontier {
            if (phase != AgentState.Error || frontier.mainTrackIndex < 0) return frontier
            if (pendingAt(frontier).isEmpty()) return frontier
            val commits = buildList<AgentCommit> {
                add(UnstableSnapshot(emptyList()))
                if (storage.latestActiveContinuation(frontier.revertClock.value, frontier.mainTrackIndex) != null) {
                    add(StableContinuationInvalid("clear_stale_pending_under_error"))
                }
            }
            host.commit(frontier, commits)
            return host.currentFrontier()
        }

        private suspend fun drain() {
            var resumeReason: ResumeReason? = null
            var completedLlmFinish = false
            var continuation = false
            var dispatchTools = false
            var noProgress = 0
            var completionCleanupClaimed = false
            fun stopContinuation() {
                dispatchTools = false
                continuation = false
                resumeReason = null
                completedLlmFinish = false
            }
            while (true) {
                val frontier = host.currentFrontier()
                val phase = storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)
                val snapshot = controls.current()
                val head = snapshot.commands.firstOrNull()
                val inspectCompletion = isSubagent || completionCleanupClaimed ||
                    head is TurnControl.AwaitTimeout || head.isBackgroundSteer()
                val selection = if (phase is AgentState.ToolPending &&
                    (head is TurnControl.Steer || head is TurnControl.AwaitTimeout) &&
                    (!inspectCompletion || !isCompleted())
                )
                    ControlSelection.ResumeBehindSteers else ControlSelection.Head
                val candidate = snapshot.commands.getOrNull(snapshot.commands.candidateIndex(selection))
                var inputs = emptyList<AgentCommit.Steerable>()
                var selectedProvider: AgentLlmProvider? = null
                var beforeInputs = frontier.mainTrackIndex
                if (candidate != null) {
                    val command = candidate
                    val validEpoch = command.targetEpoch == null || command.targetEpoch == frontier.revertClock
                    if (command is TurnControl.FailTurn && validEpoch) {
                        var dequeued = false
                        withContext(NonCancellable) {
                            release.suppressStopCancel = true
                            try {
                                dequeued = try {
                                    controls.dequeueFailTurn(snapshot, command)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: TurnInvalidException) {
                                    throw e
                                } catch (e: Exception) {
                                    throw IllegalStateException(
                                        "Dequeue outcome is unknown for control ${command.commandId}: ${openAiFailureSummary(e)}", e,
                                    )
                                }
                                if (!dequeued) {
                                    release.suppressStopCancel = false
                                    return@withContext
                                }
                                observation?.command(command, false)
                                failActiveTurn(
                                    host.pendingCleanupHost(), command.commandId, "fail_turn", "CANCELLED", command.message,
                                )
                                release.finishing = true
                                try {
                                    store.releaseAndWake(agentId, leaseId)
                                    release.released = true
                                } catch (_: TurnInvalidException) {
                                    // Watchdog owns eviction; StableError is already committed.
                                }
                                release.parked = true
                            } catch (e: Throwable) {
                                if (!dequeued) release.suppressStopCancel = false
                                throw e
                            }
                        }
                        if (!dequeued) continue
                        return
                    }
                    val backgroundSteer = command.isBackgroundSteer()
                    val objectiveEventSteer = command.isObjectiveEventSteer()
                    // ACP checks device availability without attaching or consuming user input first.
                    // Objective events (TerminalExited/SubagentCompleted/ScheduleEvent/AskUserEvent)
                    // persist durably without requiring a provider first.
                    var skipSteer = false
                    val unavailable = try {
                        if (validEpoch && command is TurnControl.Steer && command.events.isNotEmpty() && beforeInputs >= 0) {
                            skipSteer = (isSubagent || completionCleanupClaimed || backgroundSteer) && isCompleted()
                            if (!skipSteer && !objectiveEventSteer) {
                                selectedProvider = provider(frontier)
                                selectedProvider.beforeConsumeSteer(host, storage.getSettingsAt(beforeInputs))
                            }
                        }
                        null
                    } catch (e: Exception) {
                        if (e is CancellationException || e is RecoverableTurnInterruptionException ||
                            e is TurnInvalidException || e.isProviderWriteOwnershipLost()
                        ) throw e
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
                                if (skipSteer || (backgroundSteer && phase is AgentState.AwaitPending && isCompleted())) {
                                    stopContinuation()
                                    continue
                                }
                                if (beforeInputs < 0) {
                                    throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
                                }
                                if (!objectiveEventSteer && selectedProvider == null) {
                                    throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
                                }
                                if (phase == AgentState.Error) {
                                    beforeInputs = clearStalePendingUnderError(phase, frontier).mainTrackIndex
                                }
                                val remainingEvents = if (phase is AgentState.AwaitPending) {
                                    val settledTerminalIds = settleAwaits(phase.events, dependencies.clock.now(), backgroundSteer) { false }
                                    if (settledTerminalIds == null) {
                                        stopContinuation()
                                        continue
                                    }
                                    beforeInputs = host.currentFrontier().mainTrackIndex
                                    command.events.filterNot {
                                        it is StableTerminalExitedEvent && it.terminalId in settledTerminalIds
                                    }
                                } else command.events
                                if (remainingEvents.isNotEmpty()) {
                                    domainWithoutProvider().consumeSteer(remainingEvents)
                                    completedLlmFinish = false
                                    resumeReason = null
                                }
                                continuation = true
                                if (remainingEvents.isEmpty()) continue
                                inputs = remainingEvents
                            }
                            is TurnControl.AwaitTimeout -> {
                                check(phase is AgentState.AwaitPending)
                                if (isCompleted()) {
                                    stopContinuation()
                                    continue
                                }
                                val now = dependencies.clock.now()
                                continuation = settleAwaits(phase.events, now, backgroundOrTimeout = true) {
                                    it.callId == command.callId || it.timeoutAt?.let { deadline -> deadline <= now } == true
                                } != null
                                if (!continuation) stopContinuation()
                                continue
                            }
                            is TurnControl.Resume -> {
                                if (frontier.mainTrackIndex < 0) throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
                                if (!stillNeedsResume(command, frontier)) continue
                                if (isSubagent && isCompleted()) {
                                    stopContinuation()
                                    continue
                                }
                                requireResumeReplay(phase, frontier)
                                clearStalePendingUnderError(phase, frontier)
                                if (command.interruptedAtIndex != null) observation?.recovery()
                                if (phase is AgentState.ToolPending) domain().clearPending(includeAwaits = false)
                                continuation = phase !is AgentState.AwaitPending
                                if (resumeReason == null || (command.reason == ResumeReason.RecoveryAfterDisconnect &&
                                        resumeReason != ResumeReason.SubagentCompletionRequired)
                                ) resumeReason = command.reason
                                dispatchTools = false
                                continue
                            }
                            is TurnControl.Compact -> {
                                if (!phase.canCompact) throw RejectedControl("PRECONDITION_FAILED", "Cannot compact with empty history or pending work.")
                                requireCompactReplay(phase, frontier)
                                clearStalePendingUnderError(phase, frontier)
                                compactAt(CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
                                continue
                            }
                            is TurnControl.ClearPending -> {
                                if (command.fromCompletion) {
                                    if (!isCompleted()) {
                                        settleCompletingTerminal(command, forceDisableExitNotification = false)
                                        continue
                                    }
                                    stopContinuation()
                                    completionCleanupClaimed = true
                                    settleCompletingTerminal(command, forceDisableExitNotification = true)
                                    if (isCompleted()) clearCompletionScope(command)
                                } else {
                                    stopContinuation()
                                    if (phase is AgentState.ToolPending || phase is AgentState.AwaitPending) clear(command.includeAwaits)
                                }
                                continue
                            }
                            is TurnControl.FailTurn -> {
                                error("Valid FailTurn must be dequeued via dequeueFailTurn.")
                            }
                            is TurnControl.ReconfigureExecution -> {
                                reconfigure(command, frontier, phase)
                                if (continuation && resumeReason != ResumeReason.SubagentCompletionRequired) {
                                    resumeReason = ResumeReason.ExecutionReconfigured
                                }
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
                        if (command is TurnControl.Steer || command is TurnControl.Resume && rejection.code != "PRECONDITION_FAILED") {
                            failActiveTurn(host, command.commandId, "turn", rejection.code, message)
                            return
                        }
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
                        if (reverted || e is TurnInvalidException || e is TurnCancellingException ||
                            e.isProviderWriteOwnershipLost() || command is TurnControl.FailTurn
                        ) throw e
                        if (command is TurnControl.Steer || command is TurnControl.Resume) {
                            failActiveTurn(host, command.commandId, "turn", "EXECUTION_FAILED", e.failureMessage())
                            return
                        }
                        report(command, "EXECUTION_FAILED", openAiFailureSummary(e), e)
                        continue
                    }
                }

                if (phase is AgentState.ToolPending && dispatchTools) {
                    if (isSubagent && isCompleted()) {
                        stopContinuation()
                        continue
                    }
                    val active = provider(frontier)
                    host.phase(TurnPhase.ExecuteTool)
                    val drained = KodexToolRuntime(
                        host, fixedTools.tools, spawnTerminalClient, dependencies.clock, logger,
                        { active.completeToolCall(host, it) },
                    ).handlePendingTools(phase) { !isSubagent || !isCompleted() }
                    host.phase(TurnPhase.Running)
                    dispatchTools = false
                    continuation = drained
                    if (!drained) stopContinuation()
                    continue
                }
                val completionRequired = resumeReason == ResumeReason.SubagentCompletionRequired
                if (inputs.isNotEmpty() || (continuation &&
                        (phase.canRequestLlm || (phase == AgentState.AssistantFinal && completionRequired)))
                ) {
                    if (isSubagent && isCompleted()) {
                        stopContinuation()
                        continue
                    }
                    if (completionRequired) {
                        if (controls.refresh().commands.isNotEmpty()) continue
                        if (openAsksAtHead(frontier) > 0) {
                            resumeReason = null
                            continuation = false
                            continue
                        }
                    }
                    val active = selectedProvider ?: provider(host.currentFrontier())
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
                    val shouldContinue = result == RequestFinish.Continue || result == RequestFinish.Preempted
                    continuation = shouldContinue || dispatchTools || next is AgentState.AwaitPending
                    if (!(result == RequestFinish.Preempted && completionRequired)) resumeReason = null
                    if (isSubagent && result == RequestFinish.Finish) {
                        completedLlmFinish = next != AgentState.Empty && next != AgentState.Error &&
                            !storage.isLatestStateTurnAborted(after.revertClock, after.mainTrackIndex)
                    }
                    val progress = result == RequestFinish.Continue && after.mainTrackIndex > before.mainTrackIndex &&
                        storage.getLastCommitsIn(
                            (before.mainTrackIndex + 1)..after.mainTrackIndex,
                            ProgressCommitTypes,
                            limit = 1, expectedRevertClock = after.revertClock,
                        ).isNotEmpty()
                    if (result != RequestFinish.Continue || progress || host.hasValidPreemptingControl()) noProgress = 0
                    else check(++noProgress < 8) { "Provider made no progress after repeated continuations." }
                    continue
                }

                if (phase is AgentState.ToolPending && (!isSubagent && !completionCleanupClaimed || !isCompleted())) {
                    // No runnable control owns this batch and no tool dispatch was armed.
                    // Retire interrupted tools before returning to FIFO or publishing idle.
                    domain().clearPending(includeAwaits = false)
                    continuation = false
                    resumeReason = null
                    continue
                }
                if (isSubagent && completedLlmFinish) {
                    if (controls.refresh().commands.isNotEmpty()) continue
                    if (phase != AgentState.Empty && phase !is AgentState.ToolPending && phase !is AgentState.AwaitPending &&
                        phase != AgentState.Error && openAsksAtHead(frontier) == 0 && !isCompleted()
                    ) {
                        completedLlmFinish = false
                        continuation = true
                        resumeReason = ResumeReason.SubagentCompletionRequired
                        continue
                    }
                }
                if (acpBridgeRegistry != null && (isSubagent || completionCleanupClaimed) &&
                    phase !is AgentState.ToolPending && phase !is AgentState.AwaitPending &&
                    isCompleted() && pendingAt(frontier).isEmpty()
                ) {
                    if (controls.refresh().commands.isNotEmpty()) continue
                    host.requireActiveTurn()
                    closeCompletedBridge()
                }
                if (finishIfIdle()) {
                    release.parked = phase is AgentState.AwaitPending || phase == AgentState.Error
                    return
                }
                controls.refresh()
            }
        }

        private fun TurnControl?.isBackgroundSteer(): Boolean = this is TurnControl.Steer && events.all {
            it is StableTerminalExitedEvent || it is StableSubagentCompletedEvent
        }

        private fun TurnControl?.isObjectiveEventSteer(): Boolean = this is TurnControl.Steer && events.isNotEmpty() && events.all {
            it is StableTerminalExitedEvent || it is StableSubagentCompletedEvent ||
                it is StableScheduleEvent || it is StableAskUserEvent
        }

        private suspend fun openAsksAtHead(frontier: MainTrackFrontier): Int {
            val head = storage.currentHead()
            if (head.revertClock != frontier.revertClock) {
                throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
            }
            if (head.headIndex < 0) return 0
            return (storage.getLastCommitsIn(
                0..head.headIndex, AgentCommitType.AskUserTypes, limit = 1, expectedRevertClock = frontier.revertClock,
            ).lastOrNull()?.commit as? AskUserSnapshot)?.entries.orEmpty().count { it.isPending }
        }

        private suspend fun settleAwaits(
            events: List<PendingAwaitRecord>,
            now: Instant,
            backgroundOrTimeout: Boolean,
            timedOut: (PendingAwaitRecord) -> Boolean,
        ): Set<EnvironmentTerminalRef>? {
            val settled = mutableSetOf<EnvironmentTerminalRef>()
            for (pending in events) {
                when (pending) {
                    is PendingAwait -> host.settlePending(pending, StableAwait(
                        pending.callId, pending.itemId, pending.arguments,
                        StableAwaitEventResult.Output(AwaitEventOutput(now, timedOut = timedOut(pending))),
                    ))
                    is PendingSpawnTerminalAwait -> {
                        val terminalId = pending.terminalId
                        val didTimeOut = timedOut(pending)
                        val completionClear = dependencies.hasPendingCompletionForTerminal?.invoke(agentId, terminalId) == true ||
                            controls.refresh().commands.any {
                                it is TurnControl.ClearPending && it.fromCompletion && it.completedByTerminalId == terminalId
                            }
                        val terminal = try {
                            settleSpawnTerminalAwait(
                                pending, didTimeOut, shortWaitForExit = completionClear,
                                forceDisableExitNotification = completionClear && isCompleted(),
                                rejectIfCompleted = backgroundOrTimeout,
                            )
                        } catch (e: TerminalCompletionPreemptedException) {
                            check(e.terminalId == terminalId)
                            val completed = isCompleted()
                            if (backgroundOrTimeout && completed) return null
                            settleSpawnTerminalAwait(
                                pending, didTimeOut, shortWaitForExit = true, forceDisableExitNotification = completed,
                            )
                        }
                        if (terminal) settled.add(terminalId)
                    }
                }
            }
            return settled
        }

        private suspend fun settleSpawnTerminalAwait(
            pending: PendingSpawnTerminalAwait,
            didTimeOut: Boolean,
            shortWaitForExit: Boolean,
            forceDisableExitNotification: Boolean,
            rejectIfCompleted: Boolean = false,
        ): Boolean {
            host.requireActiveTurn()
            val terminalId = pending.terminalId
            val snapshot = if (shortWaitForExit) {
                spawnTerminalClient.awaitTerminalSnapshot(
                    terminalId, pending.arguments.maxOutputTokens, pending.startedAt, didTimeOut, timeoutMs = 1_500L,
                )
            } else {
                spawnTerminalClient.snapshotTerminal(terminalId, pending.arguments.maxOutputTokens, pending.startedAt, didTimeOut)
            }
            val isTerminal = when (snapshot?.status) {
                TerminalExecutionStatus.Exited, TerminalExecutionStatus.Killed, TerminalExecutionStatus.Disconnected -> true
                TerminalExecutionStatus.Running, null -> false
            }
            val completed = StableSpawnTerminal(
                pending.callId, pending.itemId, pending.arguments,
                if (snapshot != null) StableSpawnTerminalResult.Output(snapshot)
                else StableSpawnTerminalResult.Failure(
                    if (shortWaitForExit) "Agent completed via terminal ${terminalId.value}, output snapshot unavailable."
                    else "Terminal ${terminalId.value} is no longer available.",
                ),
            )
            if (shortWaitForExit || isTerminal) host.settlePending(pending, completed)
            else host.settlePendingIfNotCompletedByTerminal(pending, completed, rejectIfCompleted)
            if (forceDisableExitNotification || (!pending.arguments.notifyOnExit && !isTerminal)) {
                try {
                    spawnTerminalClient.disableExitNotification(terminalId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    logger.warn(failure) { "Could not disable exit notifications for terminal ${terminalId.value}." }
                }
            }
            return isTerminal
        }

        private suspend fun pendingAt(frontier: MainTrackFrontier): List<PendingRecord> =
            (storage.getLastCommitsIn(
                0..frontier.mainTrackIndex, AgentCommitType.UnstableTypes, limit = 1,
                expectedRevertClock = frontier.revertClock,
            ).lastOrNull()?.commit as? UnstableSnapshot)?.events.orEmpty()

        private suspend fun settleCompletingTerminal(command: TurnControl.ClearPending, forceDisableExitNotification: Boolean) {
            val terminalId = command.completedByTerminalId ?: return
            val pending = pendingAt(host.currentFrontier()).filterIsInstance<PendingSpawnTerminalAwait>()
                .firstOrNull { it.terminalId == terminalId } ?: return
            settleSpawnTerminalAwait(
                pending, didTimeOut = false, shortWaitForExit = true, forceDisableExitNotification = forceDisableExitNotification,
            )
        }

        private suspend fun clearCompletionScope(command: TurnControl.ClearPending) {
            val allowed = command.allowedPendingKeys.orEmpty().toSet()
            if (allowed.isEmpty()) return
            val latest = host.currentFrontier()
            val remaining = pendingAt(latest)
            if (remaining.isEmpty()) return
            val origin = command.completionHeadIndex
            val history = if (origin != null && origin < latest.mainTrackIndex) storage.getFirstCommitsIn(
                (origin + 1)..latest.mainTrackIndex, AgentCommitType.UnstableTypes,
                expectedRevertClock = latest.revertClock,
            ).map { (it.commit as UnstableSnapshot).events } else emptyList()
            val toClear = remaining.filterTo(mutableSetOf()) { pending ->
                val key = pending.completionScopeKey()
                when {
                    pending is PendingSpawnTerminalAwait && key in allowed -> true
                    origin == null -> false
                    pending is PendingSpawnTerminalAwait && "pending_spawn:${pending.callId}" in allowed ->
                        history.any { frame -> pending in frame } &&
                            history.dropWhile { frame -> frame.any { it is PendingSpawnTerminal && it.callId == pending.callId } }
                                .all { frame -> pending in frame }
                    else -> key in allowed && history.all { frame -> frame.any { it.completionScopeKey() == key } }
                }
            }
            if (toClear.isNotEmpty()) clear(command.includeAwaits, toClear::contains)
        }

        private suspend fun finishIfIdle(): Boolean = withContext(NonCancellable) {
            release.finishing = true
            try {
                store.finishTurnIfIdle(agentId, leaseId).also { release.released = it }
            } finally {
                if (!release.released) release.finishing = false
            }
        }

        private suspend fun clear(includeAwaits: Boolean, shouldClear: ((PendingRecord) -> Boolean)? = null) {
            var committed = false
            try {
                if (shouldClear == null) domain().clearPending(includeAwaits) { committed = true }
                else domain().clearPendingMatching(includeAwaits, shouldClear) { committed = true }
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
