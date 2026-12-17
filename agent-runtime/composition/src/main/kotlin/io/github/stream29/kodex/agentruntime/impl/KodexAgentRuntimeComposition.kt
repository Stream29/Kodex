package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.prefix.impl.AgentContextPrefixResolver
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ContinuationObligation
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchCommitPreparation
import io.github.stream29.kodex.agentstate.contract.SwitchCommitPreparationResult
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.SwitchPendingSettlementPreparer
import io.github.stream29.kodex.agentstate.contract.canCompact
import io.github.stream29.kodex.agentstate.contract.canCompactFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.canRequestLlm
import io.github.stream29.kodex.agentstate.contract.canPark
import io.github.stream29.kodex.agentstate.contract.canResumeFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.errorPredecessorAt
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentReopened
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstate.impl.GeminiLlmProvider
import io.github.stream29.kodex.agentstate.impl.TurnExecutionObservation
import io.github.stream29.kodex.agentstate.impl.TurnExecutionObserver
import io.github.stream29.kodex.agentstate.impl.clearInterruptedPending
import io.github.stream29.kodex.agentstate.impl.compactAtSafePoint
import io.github.stream29.kodex.agentstate.impl.consumeSteer
import io.github.stream29.kodex.agentstate.impl.switchLlm
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ManualCompactionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.DynamicEventAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentturn.contract.ControlSelection
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.PendingClearPartiallyCommittedCode
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.ResumeReason
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.candidateIndex
import io.github.stream29.kodex.agentturn.contract.responsesPatchOrNull
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.openai.compactionThreshold
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Instant
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

internal fun PendingAwaitRecord.matches(command: TurnControl.BuiltinAwaitEvent): Boolean =
    callId == command.callId && awaitId == command.awaitId

internal fun EventOutcome?.awaitOutput(now: Instant): AwaitEventOutput = when (this) {
    is EventOutcome.Occurred -> AwaitEventOutput(
        now, eventId = eventId, occurredAt = occurredAt, payload = TurnControlJson.parseToJsonElement(payloadJson),
    )
    is EventOutcome.TimedOut -> AwaitEventOutput(now, timedOut = true, eventId = eventId, occurredAt = occurredAt)
    is EventOutcome.Retired -> AwaitEventOutput(now, eventId = eventId, retiredReason = reason)
    is EventOutcome.DeliveryFailed -> AwaitEventOutput(now, deliveryFailedReason = reason)
    null -> AwaitEventOutput(now, interrupted = true)
}

private val ProgressCommitTypes: Set<AgentCommitType> =
    AgentCommitType.All -
        AgentCommitType.entries.filter { !it.track.invalidatesDisplayStream }.toSet() -
        AgentCommitType.ContinuationTypes

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal fun composeMasterAgentRuntime(
    storage: MutableKodexAgentStorage,
    dependencies: KodexAgentDependencies,
    turnStore: TurnStore,
    recoverInterruptedTurns: Boolean,
    acpBridgeRegistry: AcpBridgeRegistry?,
    streamPublisher: TurnStreamPublisher?,
    streamSink: TurnStreamSink?,
    turnNotificationCallbacks: TurnNotificationCallbacks?,
    executionReconfigureHooks: ExecutionReconfigureHooks,
    isSubagent: Boolean,
    timeSource: TimeSource,
    responsesProvider: AgentLlmProvider?,
    defaultResponsesProviderId: String?,
): AgentRuntime = ComposedRuntime(
    storage, dependencies, turnStore, recoverInterruptedTurns,
    responsesProvider, acpBridgeRegistry, streamPublisher, streamSink, turnNotificationCallbacks,
    defaultResponsesProviderId, executionReconfigureHooks, isSubagent, timeSource,
    Uuid.random().toString(),
)

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
private class ComposedRuntime(
    private val storage: MutableKodexAgentStorage,
    private val dependencies: KodexAgentDependencies,
    private val store: TurnStore,
    private val recoverInterruptedTurns: Boolean,
    private val responsesOverride: AgentLlmProvider?,
    private val acpBridgeRegistry: AcpBridgeRegistry?,
    private val streamPublisher: TurnStreamPublisher?,
    private val streamSink: TurnStreamSink?,
    private val turnNotificationCallbacks: TurnNotificationCallbacks?,
    private val defaultResponsesProviderId: String?,
    private val executionReconfigureHooks: ExecutionReconfigureHooks,
    private val isSubagent: Boolean,
    private val timeSource: TimeSource,
    invocationId: String,
) : AgentRuntime {
    private val agentId: AgentId = checkNotNull(storage.agentId) { "Turn composition requires an Agent ID." }

    private val fixedTools by lazy { storage.fixedTools(dependencies, invocationId) }
    private val spawnTerminalClient: SpawnTerminalClient get() = fixedTools.spawnTerminalClient

    private val prefixResolver = AgentContextPrefixResolver(
        contextSettings = dependencies.contextSettings,
        remoteContextProvider = dependencies.remoteContextProvider?.let { remote ->
            { id, cwd, sources -> if (id == null) null else remote(id, cwd, sources) }
        },
        agentPathProvider = dependencies.loadAgentPath,
        availableShellsProvider = dependencies.availableShellsProvider,
    )

    private val prefixSource: AgentContextPrefixSource =
        AgentContextPrefixSource { settings, includeWorkspaceDocs ->
            prefixResolver.resolve(settings, agentId, includeWorkspaceDocs)
        }

    private fun responsesProvider(): AgentLlmProvider =
        responsesOverride ?: ResponsesLlmProvider(
            client = dependencies.client,
            toolSpecs = fixedTools.tools.map { it.spec } + dependencies.additionalToolSpecs,
            providerResolver = dependencies.providerResolver,
            contextBudgetTokens = { config, sessionLimit ->
                (dependencies.modelResolver?.invoke(config.providerId, config.model) ?: dependencies.modelCatalog.resolve(config.model))
                    .compactionThreshold(sessionLimit)
            },
            prefixSource = prefixSource,
            clock = dependencies.clock,
        )

    private suspend fun resolveProvider(cwd: AgentCwd, config: AgentProviderConfig): AgentLlmProvider? =
        when (config) {
            is AgentProviderConfig.Acp -> dependencies.acpProviderFactory?.create(agentId, cwd, config, dependencies)
            is AgentProviderConfig.Responses -> responsesProvider()
            is AgentProviderConfig.Gemini -> dependencies.geminiProviderResolver?.let { resolver ->
                GeminiLlmProvider(
                    resolveTarget = resolver,
                    toolSpecs = fixedTools.tools.map { it.spec } + dependencies.additionalToolSpecs,
                    prefixSource = prefixSource,
                    localTools = responsesProvider(),
                    clock = dependencies.clock,
                )
            }
        }

    override suspend fun drainControls(onLeaseAcquired: () -> Unit): Unit = supervisorScope {
        val leaseId = TurnLeaseId(Uuid.random().toString())
        val leaseAcquiredMark = timeSource.markNow()
        val lease = store.startTurn(agentId, leaseId)
        val release = TurnRelease()
        val controls = ControlsMirror(store, agentId, leaseId)
        var observation: TurnExecutionObservation? = null
        var outcome = TurnExecutionObservation.Outcome.Failure
        var ranTurn = false
        var failure: Throwable? = null
        val worker = async(start = CoroutineStart.LAZY) {
            val initial = TurnState.Active(leaseId)
            val previous = storage.currentMainTrackFrontier().turnClock
            check(previous.value < Long.MAX_VALUE) { "Agent $agentId turn clock is exhausted." }
            val proposed = TurnClock(previous.value + 1)
            if (!store.transitionTurnState(agentId, initial, initial.copy(turnClock = proposed))) {
                val live = store.getTurnState(agentId) as? TurnState.Active
                if (live?.leaseId == leaseId && live.phase == TurnPhase.Cancelling) throw TurnStopRequested()
                throw TurnOwnershipLost()
            }
            val (_, frontier) = storage.beginTurn(expectedTurnClock = previous) {
                // PG's short row-locked callback must not outlive the Redis request budget.
                val live = runBlocking { withTimeout(2_000) { store.getTurnState(agentId) } } as? TurnState.Active
                if (live?.leaseId != leaseId || live.turnClock != proposed) throw TurnOwnershipLost()
            }
            release.boundTurnClock = frontier.turnClock
            onLeaseAcquired()
            controls.refresh()
            val host = RuntimeProviderHost(
                storage, store, agentId, leaseId, frontier,
                currentCoroutineContext().job, controls, dependencies.clock, streamPublisher,
                streamSink, turnNotificationCallbacks,
            )
            release.activeHost = host
            val observation = currentCoroutineContext()[TurnExecutionObserver]?.start?.invoke(agentId, leaseId.value, false)
                .also { observation = it }
            val runner = TurnRunner(host, controls, leaseId, release, observation)
            try {
                withContext(observation ?: EmptyCoroutineContext) { runner.drain() }
            } finally {
                try {
                    host.closeTurnSession()
                } catch (closeFailure: Throwable) {
                    logger.warn(closeFailure) { "Failed to close Turn LLM session for agent $agentId lease $leaseId." }
                } finally {
                    release.activeHost = null
                    ranTurn = runner.ranTurn
                }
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
            var currentLease = lease
            var leaseMark = leaseAcquiredMark
            while (true) {
                val targetIntervalMs = (currentLease.ttlMs / 3L).coerceAtLeast(1L)
                val elapsedMs = leaseMark.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
                val sleepMs = (targetIntervalMs - elapsedMs).coerceAtLeast(0L)
                if (sleepMs > 0L) {
                    delay(sleepMs)
                }
                if (release.finishing) {
                    delay(targetIntervalMs.coerceAtMost(50L))
                    continue
                }
                val attemptMark = timeSource.markNow()
                try {
                    currentLease = store.heartbeatTurn(agentId, leaseId)
                    leaseMark = attemptMark
                } catch (e: TurnInvalidException) {
                    worker.cancel(TurnOwnershipLost().apply { initCause(e) })
                    break
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    worker.cancel(CancellationException("Turn heartbeat failed.", e))
                    break
                }
                try {
                    release.activeHost?.renewActiveStream()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    logger.warn(e) { "Failed to renew active display stream for agent $agentId lease $leaseId." }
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
                                val terminalFailure = failure?.takeUnless {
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
                                                    store.publishHead(agentId, storage.currentHead())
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
                                                    storage, store, agentId, leaseId, frontier, worker, controls,
                                                    dependencies.clock, streamPublisher, streamSink, turnNotificationCallbacks,
                                                ).pendingCleanupHost()
                                                failActiveTurn(host, leaseId, leaseId.value, "stop", "CANCELLED", "Turn cancelled.")
                                            }
                                        } catch (e: Throwable) {
                                            cleanupFailure = e
                                            throw e
                                        } finally {
                                            if (cleanupFailure == null) {
                                                try {
                                                    store.releaseAndWake(agentId, leaseId, stopSettled = true)
                                                    release.released = true
                                                    closePgTurnBestEffort(live.turnClock, leaseId)
                                                } catch (_: TurnInvalidException) {
                                                    // Watchdog owns eviction.
                                                }
                                            }
                                        }
                                    }
                                } else {
                                    var pendingCleanupFailure: Throwable? = null
                                    var settledOwnError = false
                                    try {
                                        val frontier = storage.currentMainTrackFrontier()
                                        if (terminalFailure != null) {
                                            // If PG is unreachable here, releaseAndWake lets Watchdog perform disconnect recovery.
                                            if (live.turnClock != frontier.turnClock) throw TurnOwnershipLost()
                                            if (storage.lastErrorTurnClock() != live.turnClock) {
                                                val host = RuntimeProviderHost(
                                                    storage, store, agentId, leaseId, frontier, worker, controls,
                                                    dependencies.clock, streamPublisher, streamSink, turnNotificationCallbacks,
                                                ).pendingCleanupHost()
                                                failActiveTurn(
                                                    host, leaseId, leaseId.value, "turn", "EXECUTION_FAILED",
                                                    terminalFailure.failureMessage(),
                                                )
                                                settledOwnError = true
                                            } else {
                                                settledOwnError = true
                                                try {
                                                    store.publishHead(agentId, storage.currentHead())
                                                } catch (cancelled: CancellationException) {
                                                    throw cancelled
                                                } catch (publishFailure: Exception) {
                                                    logger.warn(publishFailure) {
                                                        "Failed to publish head after settled turn failure for agent $agentId."
                                                    }
                                                }
                                            }
                                        } else if (storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex) is AgentState.ToolPending
                                        ) {
                                            // Use the lease's clock, not a newer clock observed in storage.
                                            if (live.turnClock != frontier.turnClock) throw TurnOwnershipLost()
                                            val host = RuntimeProviderHost(
                                                storage, store, agentId, leaseId, frontier, worker, controls,
                                                dependencies.clock, streamPublisher, streamSink, turnNotificationCallbacks,
                                            ).pendingCleanupHost()
                                            val current = host.currentFrontier()
                                            val active = resolveProvider(current)
                                            host.clearInterruptedPending(active, includeAwaits = false)
                                        }
                                    } catch (e: Throwable) {
                                        pendingCleanupFailure = e
                                        throw e
                                    } finally {
                                        // A storage/provider failure must not strand a non-Cancelling owned lease and its queue.
                                        try {
                                            val releasePhase = store.releaseAndWake(agentId, leaseId, stopSettled = settledOwnError)
                                            release.released = true
                                            closePgTurnBestEffort(live.turnClock ?: release.boundTurnClock, leaseId)
                                            if (releasePhase == TurnReleasePhase.Active && failure == null && pendingCleanupFailure == null) {
                                                release.completedNotified = true
                                                closeStreamBestEffort(leaseId)
                                                notifyTurnCompletedBestEffort(leaseId)
                                            }
                                        } catch (_: TurnCancellingException) {
                                            // Concurrent signalCancel flipped this lease to Cancelling before release;
                                            // settle Stop cleanly if turnClock is bound, else leave Cancelling lease for Watchdog.
                                            val boundClock = live.turnClock
                                            if (boundClock != null) {
                                                try {
                                                    if (storage.lastErrorTurnClock() != boundClock) {
                                                        val frontier = storage.currentMainTrackFrontier()
                                                        if (frontier.turnClock != boundClock) throw TurnOwnershipLost()
                                                        val host = RuntimeProviderHost(
                                                            storage, store, agentId, leaseId, frontier, worker, controls,
                                                            dependencies.clock, streamPublisher, streamSink, turnNotificationCallbacks,
                                                        ).pendingCleanupHost()
                                                        failActiveTurn(host, leaseId, leaseId.value, "stop", "CANCELLED", "Turn cancelled.")
                                                    }
                                                    store.releaseAndWake(agentId, leaseId, stopSettled = true)
                                                    release.released = true
                                                    closePgTurnBestEffort(boundClock, leaseId)
                                                } catch (_: TurnInvalidException) {
                                                    // Watchdog owns eviction.
                                                } catch (stopErr: Throwable) {
                                                    logger.warn(stopErr) { "Failed to settle concurrent cancel during release for agent $agentId." }
                                                }
                                            }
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
                    if (!release.completedNotified) {
                        closeStreamBestEffort(leaseId)
                        notifyTurnTerminatedBestEffort(leaseId)
                    }
                    observation?.finish(outcome, ranTurn)
                }
            }
        }
    }

    private suspend fun closeStreamBestEffort(leaseId: TurnLeaseId) {
        val sink = streamSink ?: return
        try {
            sink.closeStream(agentId, leaseId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Failed to close display stream for agent $agentId lease $leaseId." }
        }
    }

    private fun notifyTurnCompletedBestEffort(leaseId: TurnLeaseId) {
        val callbacks = turnNotificationCallbacks ?: return
        try {
            callbacks.onTurnCompleted(agentId, leaseId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Failed to notify turn completion for agent $agentId lease $leaseId." }
        }
    }

    private fun notifyTurnTerminatedBestEffort(leaseId: TurnLeaseId) {
        val callbacks = turnNotificationCallbacks ?: return
        try {
            callbacks.onTurnTerminated(agentId, leaseId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Failed to notify turn termination for agent $agentId lease $leaseId." }
        }
    }

    private suspend fun closePgTurnBestEffort(turnClock: TurnClock?, leaseId: TurnLeaseId) {
        if (turnClock == null) return
        try {
            storage.stopTurn(turnClock)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) {
                "Failed to settle stop for agent $agentId turnClock=${turnClock.value} lease=$leaseId; deferred to scanner."
            }
        }
    }

    private class TurnRelease {
        @Volatile var finishing = false
        @Volatile var suppressStopCancel = false
        @Volatile var activeHost: RuntimeProviderHost? = null
        @Volatile var boundTurnClock: TurnClock? = null
        var released = false
        var parked = false
        var completedNotified = false
    }

    private suspend fun resolveProvider(frontier: MainTrackFrontier): AgentLlmProvider {
        val settings = storage.getSettingsAt(frontier.mainTrackIndex)
        val config = settings.runner.providerConfig
        return resolveProvider(settings.cwd, config)
            ?: throw RejectedControl("TARGET_UNAVAILABLE", config.unavailableMessage())
    }

    private fun AgentProviderConfig.unavailableMessage(): String = when (this) {
        is AgentProviderConfig.Acp -> "ACP client '$clientConfigId' is unavailable."
        is AgentProviderConfig.Responses -> "Responses provider '$providerId' is unavailable."
        is AgentProviderConfig.Gemini -> "Gemini provider '$providerId' is unavailable."
    }

    private suspend fun failActiveTurn(
        host: ProviderHost,
        leaseId: TurnLeaseId,
        commandId: String,
        kind: String,
        code: String,
        message: String,
        stopCommandId: String? = null,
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
            add(StableError(message, stopCommandId, frontier.turnClock.value, frontier.revertClock.value))
        }
        if (kind == "stop" || kind == "fail_turn") {
            AcpWaitLifecycle(storage, store, agentId, leaseId, dependencies.clock)
                .terminating(frontier.revertClock) { host.commit(frontier, commits) }
        } else {
            host.commit(frontier, commits)
        }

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

        val turnError = TurnError(commandId, kind, code, message)
        try {
            store.publishTurnError(agentId, turnError)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Failed to publish live turn error for agent $agentId after durable StableError." }
        }
        try {
            turnNotificationCallbacks?.onTurnFailed(agentId, leaseId, frontier.revertClock, turnError)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Failed to deliver turn failure notification for agent $agentId." }
        }
    }

    private suspend fun isCompleted(): Boolean = dependencies.readAgentState?.invoke(agentId) is AgentState.Completed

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

        private suspend fun executeSwitch(
            frozenFrontier: MainTrackFrontier,
            request: SwitchLlmRequest,
            unstartedOrdinaryTools: Boolean = false,
            onCommitted: (settledPending: List<PendingRecord>, applied: SwitchLlmResult.Applied) -> Unit = { _, _ -> },
        ): SwitchLlmResult {
            if (frozenFrontier.mainTrackIndex < 0) {
                return SwitchLlmResult.Rejected(
                    SwitchLlmRejection.InvalidState,
                    "Execution switching requires initialized settings.",
                )
            }
            val expectedEpoch = request.expectedRevertClock
            if (expectedEpoch != null && frozenFrontier.revertClock != expectedEpoch) {
                return SwitchLlmResult.Rejected(
                    SwitchLlmRejection.StaleEpoch,
                    "Timeline epoch mismatch: expected ${expectedEpoch.value}, actual ${frozenFrontier.revertClock.value}.",
                )
            }
            val previous = storage.getSettingsAtOrNull(frozenFrontier.mainTrackIndex)
                ?: return SwitchLlmResult.Rejected(
                    SwitchLlmRejection.InvalidState,
                    "Execution switching requires initialized settings.",
                )
            val continuation = storage.latestActiveContinuation(
                frozenFrontier.revertClock.value,
                frozenFrontier.mainTrackIndex,
            )?.cursor
            val accepted = when (val validation = executionReconfigureHooks.validateAndNormalize(
                agentId, previous, request.cwd, request.providerConfig, continuation,
                request.explicit, request.responsesOptions,
            )) {
                is ExecutionReconfigureHooks.Validation.Accepted -> validation
                is ExecutionReconfigureHooks.Validation.Rejected ->
                    return SwitchLlmResult.Rejected(validation.reason, validation.detail)
            }
            var guardReleased = false
            fun releaseGuardOnce() {
                if (!guardReleased) {
                    guardReleased = true
                    accepted.releaseGuard?.invoke()
                }
            }
            var preparedPending: List<PendingRecord> = emptyList()
            val nonNotifyUnfinishedTerminals = mutableListOf<EnvironmentTerminalRef>()
            val result = try {
                val actual = host.currentFrontier()
                if (actual != frozenFrontier) {
                    if (actual.turnClock != frozenFrontier.turnClock) {
                        throw MainTrackFrontierMismatchException(frozenFrontier.turnClock, frozenFrontier.mainTrackIndex, actual)
                    }
                    return SwitchLlmResult.Rejected(
                        SwitchLlmRejection.FrontierChanged,
                        "Main-track frontier mismatch: expected $frozenFrontier, actual $actual.",
                    )
                }
                val normalizedRequest = request.copy(
                    cwd = accepted.normalizedCwd,
                    providerConfig = accepted.normalizedConfig,
                    responsesOptions = accepted.normalizedResponsesOptions,
                )
                val targetProvider = resolveProvider(normalizedRequest.cwd, normalizedRequest.providerConfig)
                    ?: return SwitchLlmResult.Rejected(
                        SwitchLlmRejection.TargetUnavailable, normalizedRequest.providerConfig.unavailableMessage(),
                    )
                val settlementPreparer = SwitchPendingSettlementPreparer { _, pending ->
                    preparedPending = pending
                    nonNotifyUnfinishedTerminals.clear()
                    val ordinaryMessage = if (unstartedOrdinaryTools) {
                        "tool execution interrupted before dispatch due to execution reconfiguration"
                    } else {
                        "tool execution interrupted with unknown outcome due to execution reconfiguration"
                    }
                    pending.mapNotNull { record ->
                        when (record) {
                            is PendingSpawnTerminalAwait -> {
                                val prepared = prepareSpawnTerminalSettlement(record, didTimeOut = false)
                                if (!record.arguments.notifyOnExit && !prepared.isTerminal) {
                                    nonNotifyUnfinishedTerminals += record.terminalId
                                }
                                prepared.commit
                            }
                            is PendingAwait -> record.toFailedCommitOrNull(
                                "await interrupted due to execution reconfiguration",
                            )
                            is PendingAcpToolCall -> record.toFailedCommitOrNull(
                                "tool execution interrupted with unknown outcome due to execution reconfiguration",
                            )
                            is PendingServerToolSearch -> null
                            else -> record.toFailedCommitOrNull(ordinaryMessage)
                        }
                    }
                }
                val commitPreparation = SwitchCommitPreparation { prevSettings, targetSettings, activeCursor, reuse ->
                    when (val reconciled = executionReconfigureHooks.reconcileBeforeCommit(
                        agentId, prevSettings, targetSettings, activeCursor, reuse,
                    )) {
                        is ExecutionReconfigureHooks.ReconcileResult.Ready ->
                            SwitchCommitPreparationResult.Ready(reconciled.onCommitFailed)
                        is ExecutionReconfigureHooks.ReconcileResult.Rejected ->
                            SwitchCommitPreparationResult.Rejected(reconciled.reason, reconciled.detail)
                    }
                }
                host.resetTurnSession()
                host.switchLlm(normalizedRequest, targetProvider.switchCodec, settlementPreparer, commitPreparation)
            } finally {
                withContext(NonCancellable) {
                    releaseGuardOnce()
                }
            }
            if (result is SwitchLlmResult.Applied && result.commitIndex > frozenFrontier.mainTrackIndex) {
                onCommitted(preparedPending, result)
                withContext(NonCancellable) {
                    disableTerminalNotificationsBestEffort(nonNotifyUnfinishedTerminals)
                    try {
                        val applied = storage.getSettingsAt(result.commitIndex)
                        executionReconfigureHooks.onReconfigured(agentId, previous, applied, result.continuationReused)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        throw IllegalStateException(
                            "Execution configuration committed at index ${result.commitIndex}, " +
                                "but post-commit resource handoff failed: ${failure.failureMessage()}",
                            failure,
                        )
                    }
                }
            }
            return result
        }

        private suspend fun compactAt(command: TurnControl.Compact) {
            var commitFrontier: MainTrackFrontier? = null
            var committedIndex: Int? = null
            val manualHost = object : ProviderHost by host {
                override suspend fun commit(
                    expected: MainTrackFrontier,
                    commits: List<AgentCommit>,
                    replayThrough: Int?,
                ): Int {
                    if (commits.none { it is CompactionCheckpoint }) return host.commit(expected, commits, replayThrough)
                    commitFrontier = expected
                    val receipt = StableMessageCommit(
                        "Manual compaction committed.",
                        ManualCompactionResult(command.commandId, ManualCompactionResult.Status.Committed),
                    )
                    return host.commit(expected, commits + receipt, replayThrough).also { committedIndex = it }
                }
            }
            host.resetTurnSession()
            host.phase(TurnPhase.Compacting)
            try {
                manualHost.compactAtSafePoint(
                    provider(), prefixSource, CompactionTrigger.Manual, CompactionReason.UserRequested,
                    CompactionPhase.StandaloneTurn,
                )
            } catch (failure: Exception) {
                if (failure.isProviderWriteOwnershipLost() || failure is TurnInvalidException ||
                    failure is TurnCancellingException
                ) throw failure
                val expected = commitFrontier
                if (committedIndex == null && expected != null && failure !is MainTrackFrontierMismatchException) {
                    // Losing the write receipt does not prove a rollback. The checkpoint and note are atomic.
                    val latest = host.currentFrontier().mainTrackIndex
                    if (latest > expected.mainTrackIndex) {
                        committedIndex = storage.getLastCommitsIn(
                            (expected.mainTrackIndex + 1)..latest,
                            AgentCommitType.MessageCommitTypes, expectedRevertClock = expected.revertClock,
                        ).lastOrNull { (it.commit as? StableMessageCommit)?.compaction?.commandId == command.commandId }?.index
                    }
                }
                if (committedIndex != null) {
                    logger.warn { "Compaction ${command.commandId} committed at $committedIndex despite a subsequent error." }
                } else {
                    val committing = expected != null
                    val diagnostic = generateSequence<Throwable>(failure) { it.cause }
                        .firstNotNullOfOrNull { (it as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic }
                    val reason = when {
                        failure is MainTrackFrontierMismatchException -> "FrontierChanged"
                        failure is ProviderUnavailableException -> "ProviderUnavailable"
                        failure is RejectedControl -> failure.code
                        else -> diagnostic?.reason?.name ?: diagnostic?.termination?.name
                    }
                    val message = when {
                        committing -> "Could not commit the compaction checkpoint. Check the timeline before retrying."
                        diagnostic?.reason == OpenAiFailureReason.ContextLengthExceeded ->
                            "Compaction input exceeds the model context window. Resume or switch to a larger context."
                        diagnostic?.reason == OpenAiFailureReason.InsufficientQuota ||
                            diagnostic?.reason == OpenAiFailureReason.SpendLimitExceeded ->
                            "Compaction provider quota exhausted. Switch to an available provider."
                        else -> "Could not generate a compaction checkpoint. Check the provider and compaction settings."
                    }
                    val status = if (committing) ManualCompactionResult.Status.CommitFailed
                        else ManualCompactionResult.Status.GenerationFailed
                    report(
                        command, if (committing) "COMPACTION_COMMIT_FAILED" else "COMPACTION_GENERATION_FAILED", message,
                        compaction = ManualCompactionResult(command.commandId, status, reason),
                    )
                    if (failure is MainTrackFrontierMismatchException) throw failure
                }
            }
            host.phase(TurnPhase.Running)
        }

        private suspend fun recordCompactionFailure(result: ManualCompactionResult, message: String) {
            try {
                host.append(listOf(StableMessageCommit(message, result)))
            } catch (failure: Exception) {
                if (failure.isProviderWriteOwnershipLost() || failure is TurnInvalidException ||
                    failure is TurnCancellingException || failure is MainTrackFrontierMismatchException
                ) throw failure
                logger.warn { "Could not record compaction ${result.commandId} on agent $agentId (${result.status})." }
            }
        }

        private suspend fun requireResumeReplay(phase: AgentState, frontier: MainTrackFrontier) {
            if (phase is AgentState.Completed.Failure &&
                !storage.errorPredecessorAt(frontier.revertClock, frontier.mainTrackIndex).canResumeFromErrorPredecessor
            ) {
                throw RejectedControl("PRECONDITION_FAILED", "Cannot resume after an error without a resumable predecessor state.")
            }
        }

        private suspend fun requireCompactReplay(phase: AgentState, frontier: MainTrackFrontier) {
            if (phase is AgentState.Completed.Failure &&
                !storage.errorPredecessorAt(frontier.revertClock, frontier.mainTrackIndex).canCompactFromErrorPredecessor
            ) {
                throw RejectedControl("PRECONDITION_FAILED", "Cannot compact after an error without replayable history.")
            }
        }

        private suspend fun clearStalePendingUnderError(phase: AgentState, frontier: MainTrackFrontier): MainTrackFrontier {
            if (phase !is AgentState.Completed.Failure || frontier.mainTrackIndex < 0) return frontier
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

        suspend fun drain() {
            var continuation = false
            var resumeReason: ResumeReason? = null
            var beforeInputs: Int? = null
            var dispatchTools = false
            var obligation = ContinuationObligation.None
            var noProgress = 0
            var lastNoProgressFact: NoProgressFact? = null
            var completedLlmFinish = false
            var completionReminderPending = false

            fun resetObligations(resetNoProgress: Boolean = false) {
                continuation = false
                resumeReason = null
                beforeInputs = null
                dispatchTools = false
                obligation = ContinuationObligation.None
                completedLlmFinish = false
                completionReminderPending = false
                if (resetNoProgress) {
                    noProgress = 0
                    lastNoProgressFact = null
                }
            }

            suspend fun recordNoProgressCheck(
                result: RequestFinish,
                progress: Boolean,
                afterFrontier: MainTrackFrontier,
                afterPhase: AgentState,
                refreshedAfter: RawControlsSnapshot,
            ) {
                if (result == RequestFinish.Finish || result == RequestFinish.Skipped || progress) {
                    noProgress = 0
                    lastNoProgressFact = null
                    return
                }
                val fact = NoProgressFact(refreshedAfter.version, afterFrontier.revertClock, afterFrontier.mainTrackIndex)
                val hasActionable = when (result) {
                    RequestFinish.Deferred ->
                        refreshedAfter.commands.candidateIndex(selectionFor(afterPhase, refreshedAfter)) >= 0
                    RequestFinish.Continue ->
                        storage.hasValidPreemptingHead(refreshedAfter.commands, afterFrontier, knownPhase = afterPhase)
                    RequestFinish.Finish, RequestFinish.Skipped -> false
                }
                if (hasActionable && fact != lastNoProgressFact) {
                    lastNoProgressFact = fact
                    return
                }
                lastNoProgressFact = fact
                check(++noProgress < 8) { "Provider made no progress after repeated continuations." }
            }

            host.acp.recover()
            while (true) {
                val frontier = host.currentFrontier()
                val phase = storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex)

                // Step 0 (§五.1): Isolate any corrupted JSON entry at head without failing the active turn.
                val peekedHead = controls.peekHead(ControlSelection.Head, allowWhileCancelling = true)
                if (peekedHead != null) {
                    when (val headEntry = peekedHead.entry) {
                        is QueuedControlEntry.Corrupted -> {
                            val corruptedAwaitId = headEntry.awaitId
                            logger.warn {
                                "Isolating corrupted control entry at queue head for agent $agentId " +
                                    "(awaitId=${corruptedAwaitId?.value}, error=${headEntry.errorMessage})."
                            }
                            if (corruptedAwaitId != null) {
                                (storage as? DynamicEventAgentStorage)?.markManagedWaitTerminatedOrConsumed(
                                    corruptedAwaitId,
                                    "CORRUPTED_CONTROL_ENTRY",
                                )
                            }
                            controls.ackControl(headEntry.rawToken, peekedHead.version, headEntry.index)
                            noProgress = 0
                            lastNoProgressFact = null
                            continue
                        }
                        is QueuedControlEntry.Valid -> {
                            if (headEntry.control is TurnControl.AcpAwaitEvent) {
                                if (host.acp.consume(headEntry, frontier, peekedHead.version)) {
                                    if (beforeInputs == null) beforeInputs = frontier.mainTrackIndex
                                    completedLlmFinish = false
                                    completionReminderPending = false
                                    continuation = true
                                    dispatchTools = false
                                    obligation = ContinuationObligation.SettledWork
                                }
                                continue
                            }
                            if (controls.current().version < peekedHead.version) {
                                controls.refresh()
                            }
                        }
                    }
                }

                val snapshot = controls.current()
                val selection = selectionFor(phase, snapshot)
                val candidate = snapshot.commands.getOrNull(snapshot.commands.candidateIndex(selection))
                if (candidate != null) {
                    val command = candidate
                    if (command is TurnControl.AcpAwaitEvent) {
                        controls.refresh()
                        continue
                    }
                    val validEpoch = command.targetEpoch == null || command.targetEpoch == frontier.revertClock
                    if (command is TurnControl.FailTurn && validEpoch) {
                        val validHead = peekedHead?.entry as? QueuedControlEntry.Valid
                        if (validHead == null || validHead.control != command || peekedHead.version != snapshot.version) {
                            controls.refresh()
                            continue
                        }
                        var verified = false
                        withContext(NonCancellable) {
                            release.suppressStopCancel = true
                            try {
                                verified = try {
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
                                if (!verified) {
                                    release.suppressStopCancel = false
                                    return@withContext
                                }
                                resetObligations(resetNoProgress = true)
                                host.closeTurnSession()
                                observation?.command(command, false)
                                // Idempotent PG proof: only commit StableError if this exact FailTurn commandId is not already recorded.
                                if (!storage.hasStopErrorCommand(command.commandId, frontier.revertClock)) {
                                    failActiveTurn(
                                        host = host.pendingCleanupHost(),
                                        leaseId = leaseId,
                                        commandId = command.commandId,
                                        kind = "fail_turn",
                                        code = "CANCELLED",
                                        message = command.message,
                                        stopCommandId = command.commandId,
                                    )
                                } else {
                                    host.acp.terminating(frontier.revertClock) { Unit }
                                }
                                // Conditional ACK strictly AFTER PG proof succeeds.
                                controls.ackExact(validHead, snapshot.version) {
                                    check(storage.hasStopErrorCommand(command.commandId, frontier.revertClock))
                                }
                                release.finishing = true
                                try {
                                    // Consuming an old recovery FailTurn does NOT settle an independent Stop on this new lease!
                                    store.releaseAndWake(agentId, leaseId, stopSettled = false)
                                    release.released = true
                                    closePgTurnBestEffort(frontier.turnClock, leaseId)
                                } catch (_: TurnInvalidException) {
                                    // Watchdog owns eviction; StableError is already committed.
                                } catch (_: TurnCancellingException) {
                                    // Independent signalCancel arrived on this new lease; let withTurn's Cancelling path settle it.
                                    release.finishing = false
                                    release.suppressStopCancel = false
                                }
                                release.parked = true
                            } catch (e: Throwable) {
                                if (!verified) release.suppressStopCancel = false
                                throw e
                            }
                        }
                        if (!verified) continue
                        return
                    }
                    if (command is TurnControl.BuiltinAwaitEvent) {
                        val validHead = peekedHead?.entry as? QueuedControlEntry.Valid
                        if (selection != ControlSelection.Head || validHead == null ||
                            validHead.control != command || peekedHead.version != snapshot.version
                        ) {
                            controls.refresh()
                            continue
                        }
                        noProgress = 0
                        lastNoProgressFact = null
                        if (!validEpoch || phase !is AgentState.AwaitPending || phase.events.none { it.matches(command) }) {
                            // Authoritatively terminate/consume any orphaned wait before ACKing.
                            (storage as? DynamicEventAgentStorage)?.markManagedWaitTerminatedOrConsumed(
                                command.awaitId,
                                "WAIT_NO_LONGER_PENDING",
                            )
                            host.acp.ackWait(validHead, snapshot.version, command.awaitId)
                            continue
                        }
                        observation?.command(command, false)
                        val now = dependencies.clock.now()
                        settleAwaits(
                            events = phase.events,
                            now = now,
                            triggerAwaitId = command.awaitId,
                            triggerOutcome = command.outcome,
                        ) { record ->
                            (record.matches(command) && command.outcome is EventOutcome.TimedOut) ||
                                record.timeoutAt?.let { deadline -> deadline <= now } == true
                        }
                        // Non-destructive peek -> PG commit -> conditional ACK!
                        host.acp.ackWait(validHead, snapshot.version, command.awaitId)
                        completedLlmFinish = false
                        completionReminderPending = false
                        continuation = true
                        dispatchTools = false
                        obligation = ContinuationObligation.SettledWork
                        continue
                    }
                    // Read before ACK/dequeue: a storage failure must not discard the pending control.
                    val liveSteer = if (validEpoch && command is TurnControl.Steer) {
                        storage.liveSubagentAskSteer(command)
                    } else null
                    val containsObjectiveEvent = liveSteer.containsObjectiveEventSteer()
                    // ACP checks device availability without attaching or consuming user input first.
                    // Objective events persist durably without requiring a provider first.
                    val unavailable = try {
                        if (liveSteer != null && liveSteer.events.isNotEmpty() &&
                            frontier.mainTrackIndex >= 0 && !containsObjectiveEvent
                        ) {
                            val preflightProvider = provider(frontier)
                            preflightProvider.beforeConsumeSteer(host, storage.getSettingsAt(frontier.mainTrackIndex))
                        }
                        null
                    } catch (e: Exception) {
                        if (e is CancellationException || e is RecoverableTurnInterruptionException ||
                            e is TurnInvalidException || e.isProviderWriteOwnershipLost()
                        ) throw e
                        e
                    }
                    val resumeRejection = if (command is TurnControl.Resume && validEpoch) {
                        try {
                            if (frontier.mainTrackIndex < 0) throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
                            if (stillNeedsResume(command, frontier) &&
                                (command.interruptedAtIndex == null || !phase.canPark) &&
                                phase !is AgentState.AwaitPending
                            ) {
                                requireResumeReplay(phase, frontier)
                                clearStalePendingUnderError(phase, frontier)
                                if (phase is AgentState.ToolPending) host.clearInterruptedPending(provider(), includeAwaits = false)
                                val ready = host.currentFrontier()
                                val readyPhase = storage.getStateAt(ready.revertClock, ready.mainTrackIndex)
                                if (readyPhase.canRequestLlm || readyPhase is AgentState.Completed) {
                                    val alreadyRecorded = storage.getLastCommitsIn(
                                        0..ready.mainTrackIndex, setOf(AgentCommitType.AgentReopened), limit = 1,
                                        expectedRevertClock = ready.revertClock,
                                    ).lastOrNull()?.commit as? StableAgentReopened
                                    if (alreadyRecorded?.commandId != command.commandId) {
                                        host.commit(ready, listOf(StableAgentReopened(command.commandId)))
                                    }
                                }
                            }
                            null
                        } catch (rejection: RejectedControl) {
                            rejection
                        }
                    } else null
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
                    // Every real dequeue (including stale-epoch reports and no-ops) advances the queue.
                    noProgress = 0
                    lastNoProgressFact = null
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
                    var reconfigured = false
                    try {
                        if (resumeRejection != null) throw resumeRejection
                        if (unavailable != null) throw unavailable
                        when (command) {
                            is TurnControl.Steer -> {
                                val steerEvents = checkNotNull(liveSteer).events
                                if (steerEvents.isEmpty()) continue
                                if (frontier.mainTrackIndex < 0) {
                                    throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
                                }
                                val steerSourceEventId = command.sourceEventId
                                if (steerSourceEventId != null &&
                                    steerSourceEventId in storage.findCommittedSourceEventIds(setOf(steerSourceEventId))
                                ) {
                                    // Owner event body already committed via source_event_id; pure no-op without breaking awaits.
                                    continue
                                }
                                val head = storage.currentHead()
                                if (head.revertClock != frontier.revertClock) {
                                    throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
                                }
                                val candidateRefs = steerEvents.terminalExitCandidateRefs()
                                val alreadyAbsorbedRefs = if (candidateRefs.isEmpty()) {
                                    emptySet()
                                } else {
                                    storage.findAbsorbedTerminalRefs(frontier.revertClock, head.headIndex, candidateRefs)
                                }
                                val liveEvents = if (alreadyAbsorbedRefs.isEmpty()) {
                                    steerEvents
                                } else {
                                    steerEvents.filterNot {
                                        it is StableTerminalExitedEvent && it.terminalId in alreadyAbsorbedRefs
                                    }
                                }
                                if (liveEvents.isEmpty()) {
                                    // All events were already durably absorbed; no-op without breaking other waits or setting b.
                                    continue
                                }
                                var preWriteIndex = frontier.mainTrackIndex
                                if (phase is AgentState.Completed.Failure) {
                                    preWriteIndex = clearStalePendingUnderError(phase, frontier).mainTrackIndex
                                }
                                val steerSourceIds = command.sourceEventId?.let { mapOf(0 to it) }.orEmpty()
                                val interruptedBySubagentAsk = liveEvents.any { it is StableSubagentAskEvent }
                                if (phase is AgentState.AwaitPending && storage is DynamicEventAgentStorage) {
                                    // Single atomic PG transaction: settle all batch waits + append non-duplicate inbound Steer (§五.2).
                                    // A child Ask interrupts the tool call, not the original event targets.
                                    settleAwaits(
                                        events = phase.events,
                                        now = dependencies.clock.now(),
                                        trailingCommits = liveEvents,
                                        trailingSourceEventIds = steerSourceIds,
                                        preserveInterruptedTargets = interruptedBySubagentAsk,
                                    ) { false }
                                    completedLlmFinish = false
                                    completionReminderPending = false
                                    dispatchTools = false
                                    continuation = true
                                    resumeReason = resumeReason?.takeIf { it == ResumeReason.ExecutionReconfigured }
                                    if (beforeInputs == null) beforeInputs = preWriteIndex
                                    obligation = ContinuationObligation.SettledWork
                                    continue
                                }
                                var settledAwait = false
                                val remainingEvents = if (phase is AgentState.AwaitPending) {
                                    val settledTerminalIds = settleAwaits(phase.events, dependencies.clock.now()) { false }
                                    settledAwait = true
                                    preWriteIndex = host.currentFrontier().mainTrackIndex
                                    liveEvents.filterNot {
                                        it is StableTerminalExitedEvent && it.terminalId in settledTerminalIds
                                    }
                                } else liveEvents
                                completedLlmFinish = false
                                completionReminderPending = false
                                dispatchTools = false
                                if (remainingEvents.isNotEmpty()) {
                                    host.withSteerSourceEventId(command.sourceEventId) {
                                        host.consumeSteer(remainingEvents)
                                    }
                                    continuation = true
                                    resumeReason = resumeReason?.takeIf { it == ResumeReason.ExecutionReconfigured }
                                    if (beforeInputs == null) beforeInputs = preWriteIndex
                                    if (settledAwait) obligation = ContinuationObligation.SettledWork
                                } else {
                                    // All live events were absorbed by newly settled awaits.
                                    continuation = true
                                    obligation = ContinuationObligation.SettledWork
                                }
                                continue
                            }
                            is TurnControl.AwaitTimeout -> {
                                check(phase is AgentState.AwaitPending)
                                val now = dependencies.clock.now()
                                settleAwaits(phase.events, now) {
                                    it.callId == command.callId || it.timeoutAt?.let { deadline -> deadline <= now } == true
                                }
                                completedLlmFinish = false
                                completionReminderPending = false
                                continuation = true
                                dispatchTools = false
                                obligation = ContinuationObligation.SettledWork
                                continue
                            }
                            is TurnControl.Resume -> {
                                if (command.interruptedAtIndex != null) observation?.recovery()
                                val postFrontier = host.currentFrontier()
                                val postPhase = storage.getStateAt(postFrontier.revertClock, postFrontier.mainTrackIndex)
                                completedLlmFinish = false
                                completionReminderPending = false
                                if (postPhase == AgentState.Resuming) {
                                    continuation = true
                                    resumeReason = mergeResumeReason(resumeReason, command.reason)
                                    dispatchTools = false
                                } else {
                                    resetObligations()
                                }
                                continue
                            }
                            is TurnControl.Compact -> {
                                if (!phase.canCompact) throw RejectedControl("PRECONDITION_FAILED", "Cannot compact with empty history or pending work.")
                                requireCompactReplay(phase, frontier)
                                clearStalePendingUnderError(phase, frontier)
                                compactAt(command)
                                continue
                            }
                            is TurnControl.ClearPending -> {
                                resetObligations(resetNoProgress = true)
                                if (phase is AgentState.ToolPending || phase is AgentState.AwaitPending) clear(command.includeAwaits)
                                continue
                            }
                            is TurnControl.FailTurn -> {
                                error("Valid FailTurn must be dequeued via dequeueFailTurn.")
                            }
                            is TurnControl.AcpAwaitEvent, is TurnControl.BuiltinAwaitEvent -> {
                                error("BuiltinAwaitEvent must be handled via non-destructive peek and ack.")
                            }
                            is TurnControl.ReconfigureExecution -> {
                                reconfigure(command, frontier, unstartedOrdinaryTools = dispatchTools) { settledPending ->
                                    reconfigured = true
                                    val hadAwait = settledPending.any { it is PendingAwaitRecord }
                                    val hadDispatchedOrdinary = dispatchTools && settledPending.any { it !is PendingAwaitRecord }
                                    val nextContinuation = continuation || hadAwait || hadDispatchedOrdinary
                                    continuation = nextContinuation
                                    resumeReason = if (nextContinuation) ResumeReason.ExecutionReconfigured else null
                                    dispatchTools = false
                                    obligation = when {
                                        nextContinuation && settledPending.isNotEmpty() -> ContinuationObligation.SettledWork
                                        nextContinuation -> obligation
                                        else -> ContinuationObligation.None
                                    }
                                    if (hadAwait || hadDispatchedOrdinary) {
                                        completedLlmFinish = false
                                        completionReminderPending = false
                                    }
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
                                    resetObligations(resetNoProgress = true)
                                    host.resetTurnSession()
                                    val updated = host.acp.terminating(frontier.revertClock) { host.revert(command.untilExclusive) }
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
                        if (reconfigured) throw rejection
                        val detail = rejection.message?.takeIf { it.isNotBlank() }
                        val message = rejection.cause?.let { listOfNotNull(detail, openAiFailureSummary(it)).joinToString(" ") }
                            ?: detail ?: openAiFailureSummary(rejection)
                        if (command is TurnControl.Steer || command is TurnControl.Resume && rejection.code != "PRECONDITION_FAILED") {
                            failActiveTurn(host, leaseId, command.commandId, "turn", rejection.code, message)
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
                        if (reverted || reconfigured || e is TurnInvalidException || e is TurnCancellingException ||
                            e.isProviderWriteOwnershipLost() || command is TurnControl.FailTurn
                        ) throw e
                        if (command is TurnControl.Steer || command is TurnControl.Resume) {
                            failActiveTurn(host, leaseId, command.commandId, "turn", "EXECUTION_FAILED", e.failureMessage())
                            return
                        }
                        if (command is TurnControl.Compact) {
                            report(command, "EXECUTION_FAILED", "Compaction outcome unknown. Check the timeline before retrying.")
                        } else {
                            report(command, "EXECUTION_FAILED", openAiFailureSummary(e), e)
                        }
                        continue
                    }
                }

                if (phase is AgentState.ToolPending) {
                    if (dispatchTools) {
                        val active = provider(frontier)
                        host.phase(TurnPhase.ExecuteTool)
                        val dispatchOutcome = KodexToolRuntime(
                            host = host,
                            tools = fixedTools.tools,
                            spawnTerminalClient = spawnTerminalClient,
                            clock = dependencies.clock,
                            logger = logger,
                            completeToolCall = { active.completeToolCall(host, it) },
                            bindPendingSpawnTerminal = host::bindPendingSpawnTerminal,
                            replacePendingWithTerminalAwait = host::replacePendingWithTerminalAwait,
                            hasActionableControl = { hasActionableControlForToolPending() },
                        ).handlePendingTools()
                        host.phase(TurnPhase.Running)
                        noProgress = 0
                        lastNoProgressFact = null
                        when (dispatchOutcome) {
                            ToolDispatchOutcome.YieldedForControl -> continue
                            ToolDispatchOutcome.BatchCompleted -> {
                                dispatchTools = false
                                val afterToolsFrontier = host.currentFrontier()
                                val afterToolsPhase = storage.getStateAt(afterToolsFrontier.revertClock, afterToolsFrontier.mainTrackIndex)
                                when (afterToolsPhase) {
                                    is AgentState.AwaitPending -> resetObligations(resetNoProgress = true)
                                    is AgentState.ToolPending -> Unit // Non-local pending remains without permission; cleared on next loop.
                                    else -> {
                                        continuation = true
                                        obligation = ContinuationObligation.SettledWork
                                    }
                                }
                            }
                        }
                    } else {
                        // No runnable control owns this batch and no tool dispatch was armed.
                        // Retire interrupted ordinary tools before returning to FIFO or publishing idle.
                        host.clearInterruptedPending(provider(), includeAwaits = false)
                        resetObligations(resetNoProgress = true)
                    }
                    continue
                }

                val reminderEligiblePhase = phase.canRequestLlm
                if (completionReminderPending && !reminderEligiblePhase) {
                    completionReminderPending = false
                }
                val runNormalSample = phase.canRequestLlm &&
                    (continuation || phase == AgentState.Resuming)
                val runCompletionReminder = !runNormalSample && isSubagent && completionReminderPending && reminderEligiblePhase
                if (runNormalSample || runCompletionReminder) {
                    if (storage.getSettingsAt(frontier.mainTrackIndex).runner is AgentRunnerSettings.Acp) host.acp.recover()
                    val refreshed = controls.refresh()
                    if (refreshed.entries.firstOrNull() is QueuedControlEntry.Corrupted) continue
                    if (runCompletionReminder) {
                        // Last feasible admission check before entering the provider for an online completion reminder.
                        // Once inside requestLlm, an in-flight request is never cancelled by a concurrent complete.
                        if (refreshed.commands.isNotEmpty()) continue
                        if (isCompleted() || openAsksAtHead(host.currentFrontier()) > 0) {
                            completionReminderPending = false
                            continue
                        }
                        if (controls.refresh().commands.isNotEmpty()) continue
                    } else if (refreshed.commands.candidateIndex(selectionFor(phase, refreshed)) >= 0) {
                        continue
                    }
                    val sampleFrontier = host.currentFrontier()
                    if (sampleFrontier != frontier) continue
                    val active = provider(sampleFrontier)
                    if (runCompletionReminder) {
                        if (controls.refresh().commands.isNotEmpty()) continue
                        completionReminderPending = false
                    }
                    val turn = if (runCompletionReminder) {
                        ProviderTurn(
                            resumeReason = ResumeReason.SubagentCompletionRequired,
                            beforeInputsIndex = null,
                            continuationObligation = ContinuationObligation.None,
                        )
                    } else {
                        ProviderTurn(
                            resumeReason = resumeReason ?: ResumeReason.RecoveryAfterDisconnect.takeIf { phase == AgentState.Resuming },
                            beforeInputsIndex = beforeInputs,
                            continuationObligation = obligation,
                        )
                    }
                    host.phase(TurnPhase.RequestLlm())
                    val before = host.currentFrontier()
                    val previouslyRanTurn = ranTurn
                    ranTurn = true
                    host.turnSession { active.openTurnSession() }
                    val result = active.requestLlm(host, turn, prefixSource)
                    if (result == RequestFinish.Deferred || result == RequestFinish.Skipped) {
                        ranTurn = previouslyRanTurn
                    }
                    host.phase(TurnPhase.Running)
                    val after = host.currentFrontier()
                    val next = storage.getStateAt(after.revertClock, after.mainTrackIndex)
                    val hasNewTools = next is AgentState.ToolPending
                    val progress = (result == RequestFinish.Continue || result == RequestFinish.Deferred) &&
                        after.mainTrackIndex > before.mainTrackIndex &&
                        storage.getLastCommitsIn(
                            (before.mainTrackIndex + 1)..after.mainTrackIndex,
                            ProgressCommitTypes,
                            limit = 1, expectedRevertClock = after.revertClock,
                        ).isNotEmpty()
                    if (runCompletionReminder) {
                        when (result) {
                            RequestFinish.Deferred -> {
                                // Pre-send deferral keeps ONLY reminder intent; never arms ordinary continuation or tool dispatch.
                                continuation = false
                                resumeReason = null
                                beforeInputs = null
                                dispatchTools = false
                                obligation = ContinuationObligation.None
                                completionReminderPending = !hasNewTools && next !is AgentState.AwaitPending
                            }
                            RequestFinish.Continue -> {
                                completionReminderPending = false
                                if (next is AgentState.AwaitPending) {
                                    continuation = false
                                    resumeReason = null
                                    beforeInputs = null
                                    dispatchTools = false
                                    obligation = ContinuationObligation.None
                                } else {
                                    continuation = true
                                    resumeReason = null
                                    beforeInputs = null
                                    dispatchTools = hasNewTools
                                    obligation = ContinuationObligation.InterruptedWork
                                }
                            }
                            RequestFinish.Finish -> {
                                completionReminderPending = false
                                continuation = hasNewTools
                                resumeReason = null
                                beforeInputs = null
                                dispatchTools = hasNewTools
                                obligation = ContinuationObligation.None
                                completedLlmFinish = next.canRequestLlm
                            }
                            RequestFinish.Skipped -> {
                                completionReminderPending = false
                                resetObligations(resetNoProgress = true)
                            }
                        }
                    } else {
                        when (result) {
                            RequestFinish.Deferred -> {
                                // Pre-send deferral preserves (c, r, b, k) intact and never grants tool dispatch permission.
                                dispatchTools = false
                            }
                            RequestFinish.Skipped -> {
                                check(next != AgentState.Resuming) { "Provider skipped a durable resume decision." }
                                resetObligations(resetNoProgress = true)
                            }
                            RequestFinish.Continue -> {
                                if (next is AgentState.AwaitPending) {
                                    continuation = false
                                    resumeReason = null
                                    beforeInputs = null
                                    dispatchTools = false
                                    obligation = ContinuationObligation.None
                                } else {
                                    continuation = true
                                    resumeReason = null
                                    beforeInputs = null
                                    dispatchTools = hasNewTools
                                    obligation = ContinuationObligation.InterruptedWork
                                }
                            }
                            RequestFinish.Finish -> {
                                continuation = hasNewTools
                                resumeReason = null
                                beforeInputs = null
                                dispatchTools = hasNewTools
                                obligation = ContinuationObligation.None
                                completedLlmFinish = isSubagent && next.canRequestLlm
                            }
                        }
                    }
                    val refreshedAfter = if (result == RequestFinish.Deferred || (result == RequestFinish.Continue && !progress)) {
                        controls.refresh()
                    } else {
                        controls.current()
                    }
                    recordNoProgressCheck(result, progress, after, next, refreshedAfter)
                    continue
                }

                if (isSubagent && completedLlmFinish) {
                    if (controls.refresh().commands.isNotEmpty()) continue
                    completedLlmFinish = false
                    if (reminderEligiblePhase && openAsksAtHead(frontier) == 0 && !isCompleted()) {
                        completionReminderPending = true
                        continue
                    }
                }
                if (!phase.canPark && phase != AgentState.Empty && ranTurn) {
                    error("Execution cannot park in phase $phase.")
                }
                if (finishIfIdle()) {
                    release.parked = phase is AgentState.AwaitPending || phase is AgentState.Completed.Failure
                    return
                }
                controls.refresh()
            }
        }

        private suspend fun hasActionableControlForToolPending(): Boolean {
            host.requireActiveTurn()
            val refreshed = controls.refresh()
            val currentFrontier = host.currentFrontier()
            val currentPhase = storage.getStateAt(currentFrontier.revertClock, currentFrontier.mainTrackIndex)
            if (currentPhase !is AgentState.ToolPending) return false
            return refreshed.commands.candidateIndex(selectionFor(currentPhase, refreshed)) >= 0
        }

        private fun selectionFor(phase: AgentState, snapshot: RawControlsSnapshot): ControlSelection {
            val head = snapshot.commands.firstOrNull()
            return if (phase is AgentState.ToolPending &&
                (head is TurnControl.Steer || head is TurnControl.AwaitTimeout || head is TurnControl.BuiltinAwaitEvent)
            ) ControlSelection.ResumeBehindSteers else ControlSelection.Head
        }

        private fun mergeResumeReason(current: ResumeReason?, incoming: ResumeReason): ResumeReason = when {
            current == ResumeReason.ExecutionReconfigured || incoming == ResumeReason.ExecutionReconfigured ->
                ResumeReason.ExecutionReconfigured
            current == ResumeReason.RecoveryAfterDisconnect || incoming == ResumeReason.RecoveryAfterDisconnect ->
                ResumeReason.RecoveryAfterDisconnect
            else -> incoming
        }

        private fun TurnControl?.containsObjectiveEventSteer(): Boolean =
            this is TurnControl.Steer && events.any {
                it is StableTerminalExitedEvent || it is StableSubagentCompletedEvent || it is StableSubagentAskEvent ||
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
            triggerAwaitId: AwaitId? = null,
            triggerOutcome: EventOutcome? = null,
            trailingCommits: List<AgentCommit> = emptyList(),
            trailingSourceEventIds: Map<Int, String> = emptyMap(),
            preserveInterruptedTargets: Boolean = false,
            timedOut: (PendingAwaitRecord) -> Boolean,
        ): Set<EnvironmentTerminalRef> {
            if (storage is DynamicEventAgentStorage) {
                // Sample terminal snapshots OUTSIDE PG lock (§五.2), then settle the entire batch atomically in PG.
                val preparedByCall = LinkedHashMap<String, PreparedTerminalSettlement>()
                for (pending in events) {
                    if (pending is PendingSpawnTerminalAwait) {
                        val isTriggerTimeout = triggerAwaitId != null &&
                            pending.awaitId == triggerAwaitId &&
                            triggerOutcome is EventOutcome.TimedOut
                        val didTimeOut = isTriggerTimeout || timedOut(pending)
                        preparedByCall[pending.callId] = prepareSpawnTerminalSettlement(pending, didTimeOut)
                    }
                }
                val nonNotifyRunning = mutableListOf<EnvironmentTerminalRef>()
                val batchResult = host.settleBuiltinAwaitsBatch(
                    targets = events,
                    trailingCommits = trailingCommits,
                    trailingSourceEventIds = trailingSourceEventIds,
                    buildCompletedCommit = { record, outcome, pgNow ->
                        when (record) {
                            is PendingAwait -> {
                                val output = outcome.awaitOutput(pgNow)
                                StableAwait(
                                    record.callId,
                                    record.itemId,
                                    record.arguments,
                                    StableAwaitEventResult.Output(
                                        if (output.interrupted && preserveInterruptedTargets) {
                                            output.copy(eventIds = record.arguments.eventIds)
                                        } else output,
                                    ),
                                )
                            }
                            is PendingSpawnTerminalAwait -> {
                                val prepared = checkNotNull(preparedByCall[record.callId])
                                val adjustedCommit = if (outcome is EventOutcome.TimedOut) {
                                    val result = prepared.commit.result
                                    if (result is StableSpawnTerminalResult.Output && !result.value.timedOut) {
                                        prepared.commit.copy(
                                            result = StableSpawnTerminalResult.Output(result.value.copy(timedOut = true)),
                                        )
                                    } else {
                                        prepared.commit
                                    }
                                } else {
                                    prepared.commit
                                }
                                if (!record.arguments.notifyOnExit && !prepared.isTerminal) {
                                    nonNotifyRunning += record.terminalId
                                }
                                adjustedCommit
                            }
                            else -> error("Unexpected non-await record in settleAwaits: ${record::class.simpleName}")
                        }
                    },
                )
                if (nonNotifyRunning.isNotEmpty()) {
                    disableTerminalNotificationsBestEffort(nonNotifyRunning)
                }
                return batchResult.absorbedTerminalRefs
            }

            val settled = mutableSetOf<EnvironmentTerminalRef>()
            for (pending in events) {
                when (pending) {
                    is PendingAwait -> host.settlePending(
                        pending,
                        StableAwait(
                            pending.callId,
                            pending.itemId,
                            pending.arguments,
                            StableAwaitEventResult.Output(
                                when {
                                    triggerAwaitId != null && triggerAwaitId == pending.awaitId -> triggerOutcome.awaitOutput(now)
                                    timedOut(pending) -> AwaitEventOutput(now, timedOut = true)
                                    else -> AwaitEventOutput(now, interrupted = true)
                                },
                            ),
                        ),
                    )
                    is PendingSpawnTerminalAwait -> {
                        if (settleSpawnTerminalAwait(pending, timedOut(pending))) {
                            settled.add(pending.terminalId)
                        }
                    }
                }
            }
            return settled
        }

        private suspend fun prepareSpawnTerminalSettlement(
            pending: PendingSpawnTerminalAwait,
            didTimeOut: Boolean,
        ): PreparedTerminalSettlement {
            host.requireActiveTurn()
            val terminalId = pending.terminalId
            val snapshot = spawnTerminalClient.snapshotTerminal(
                terminalId, pending.arguments.maxOutputTokens, pending.startedAt, didTimeOut,
            )
            val isTerminal = when (snapshot?.status) {
                TerminalExecutionStatus.Exited, TerminalExecutionStatus.Killed, TerminalExecutionStatus.Disconnected -> true
                TerminalExecutionStatus.Running, null -> false
            }
            val completed = StableSpawnTerminal(
                pending.callId, pending.itemId, pending.arguments,
                if (snapshot != null) StableSpawnTerminalResult.Output(snapshot)
                else StableSpawnTerminalResult.Failure("Terminal ${terminalId.value} is no longer available."),
            )
            return PreparedTerminalSettlement(completed, isTerminal)
        }

        private suspend fun disableTerminalNotificationsBestEffort(terminals: List<EnvironmentTerminalRef>) {
            for (terminalId in terminals) {
                try {
                    spawnTerminalClient.disableExitNotification(terminalId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    logger.warn(failure) { "Could not disable exit notifications for terminal ${terminalId.value}." }
                }
            }
        }

        private suspend fun settleSpawnTerminalAwait(
            pending: PendingSpawnTerminalAwait,
            didTimeOut: Boolean,
        ): Boolean {
            val prepared = prepareSpawnTerminalSettlement(pending, didTimeOut)
            host.settlePending(pending, prepared.commit)
            if (!pending.arguments.notifyOnExit && !prepared.isTerminal) {
                disableTerminalNotificationsBestEffort(listOf(pending.terminalId))
            }
            return prepared.isTerminal
        }

        private suspend fun pendingAt(frontier: MainTrackFrontier): List<PendingRecord> =
            (storage.getLastCommitsIn(
                0..frontier.mainTrackIndex, AgentCommitType.UnstableTypes, limit = 1,
                expectedRevertClock = frontier.revertClock,
            ).lastOrNull()?.commit as? UnstableSnapshot)?.events.orEmpty()

        private suspend fun finishIfIdle(): Boolean = withContext(NonCancellable) {
            release.finishing = true
            try {
                store.finishTurnIfIdle(agentId, leaseId).also { finished ->
                    release.released = finished
                    if (finished) {
                        closePgTurnBestEffort(release.boundTurnClock, leaseId)
                        release.completedNotified = true
                        closeStreamBestEffort(leaseId)
                        notifyTurnCompletedBestEffort(leaseId)
                    }
                }
            } finally {
                if (!release.released) release.finishing = false
            }
        }

        private suspend fun clear(includeAwaits: Boolean) {
            var committed = false
            try {
                host.clearInterruptedPending(provider(), includeAwaits) { committed = true }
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
            unstartedOrdinaryTools: Boolean,
            onCommitted: (settledPending: List<PendingRecord>) -> Unit,
        ) {
            if (frontier.mainTrackIndex < 0) throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
            val previous = storage.getSettingsAt(frontier.mainTrackIndex)
            val intent = command.intent
            val responsesPatch = intent.responsesPatchOrNull()
            val entry = if (previous.runner !is AgentRunnerSettings.Responses && responsesPatch != null) {
                executionReconfigureHooks.resolveResponsesEntry(responsesPatch)
                    ?: throw RejectedControl(
                        SwitchLlmRejection.TargetUnavailable.name,
                        responsesPatch.providerId?.let { "Responses provider '$it' is unavailable or incompatible." }
                            ?: "No compatible Responses target.",
                    )
            } else null
            val request = previous.resolveIntent(intent, frontier.revertClock, defaultResponsesProviderId, entry)
                ?: throw RejectedControl("INVALID_PAYLOAD", "Execution intent is not applicable to the current runner.")
            val result = executeSwitch(
                frozenFrontier = frontier,
                request = request,
                unstartedOrdinaryTools = unstartedOrdinaryTools,
                onCommitted = { settledPending, _ -> onCommitted(settledPending) },
            )
            if (result is SwitchLlmResult.Rejected) {
                throw RejectedControl(
                    result.replayFailure?.let { "DIRECT_REPLAY:${it.name}" } ?: result.reason.name,
                    result.detail ?: "Execution switch rejected: ${result.reason}.",
                )
            }
        }

        private suspend fun report(
            command: TurnControl,
            code: String,
            message: String,
            cause: Exception? = null,
            compaction: ManualCompactionResult? = null,
        ) {
            if (command is TurnControl.Compact) {
                if (compaction != null) recordCompactionFailure(compaction, message)
                else if (code == "PRECONDITION_FAILED" || code == "STALE_EPOCH") {
                    recordCompactionFailure(
                        ManualCompactionResult(command.commandId, ManualCompactionResult.Status.Rejected, code), message,
                    )
                }
                logger.warn { "Compaction ${command.commandId} on agent $agentId: $code (${compaction?.reason ?: code})." }
            } else if (cause?.cause != null || (cause != null && cause !is RejectedControl)) {
                logger.warn(cause) { "Control ${command.commandId} for agent $agentId failed ($code)." }
            }
            host.requireActiveTurn()
            val kind = TurnControlJson.encodeToJsonElement(TurnControl.serializer(), command).jsonObject
                .getValue("type").jsonPrimitive.content
            try {
                store.publishTurnError(agentId, TurnError(command.commandId, kind, code, message))
            } catch (e: CancellationException) {
                throw e
            } catch (e: TurnInvalidException) {
                throw e
            } catch (e: TurnCancellingException) {
                throw e
            } catch (e: RecoverableTurnInterruptionException) {
                throw e
            } catch (e: Exception) {
                if (e.isProviderWriteOwnershipLost()) throw e
                logger.warn(e) {
                    "Failed to publish live turn error for rejected control ${command.commandId} ($code) on agent $agentId."
                }
            }
        }
    }

    private data class PreparedTerminalSettlement(
        val commit: StableSpawnTerminal,
        val isTerminal: Boolean,
    )

    private data class NoProgressFact(
        val controlsVersion: Long,
        val revertClock: RevertClock,
        val mainTrackIndex: Int,
    )

}
