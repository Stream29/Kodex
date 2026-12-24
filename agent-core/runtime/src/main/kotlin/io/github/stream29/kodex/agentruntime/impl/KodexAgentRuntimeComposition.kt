package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.eventbus.contract.awaitPayloadElement

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed.Failure
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.impl.AgentContextPrefixResolver
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.composition.TurnReportedFailures
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentLlmProvider
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.ContinuationObligation
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SteerPreflightResult
import io.github.stream29.kodex.agentstate.contract.SwitchCommitPreparation
import io.github.stream29.kodex.agentstate.contract.SwitchCommitPreparationResult
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.TurnContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.canCompact
import io.github.stream29.kodex.agentstate.contract.canRequestLlm
import io.github.stream29.kodex.agentstate.contract.canPark
import io.github.stream29.kodex.agentstate.contract.getStateAndPendingAt
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.contract.hasImmediateOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstate.impl.ResponsesLlmProvider
import io.github.stream29.kodex.agentstate.impl.GeminiLlmProvider
import io.github.stream29.kodex.agentstate.impl.TurnExecutionObservation
import io.github.stream29.kodex.agentstate.impl.TurnExecutionObserver
import io.github.stream29.kodex.agentstate.impl.compactAtSafePoint
import io.github.stream29.kodex.agentstate.impl.consumeSteer
import io.github.stream29.kodex.agentstate.impl.switchLlm
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ManualCompactionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.DynamicEventAgentStorage
import io.github.stream29.kodex.agentstorage.contract.compactionReceipt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.TurnErrorAlreadyCommittedException
import io.github.stream29.kodex.agentturn.contract.TurnStoreException
import io.github.stream29.kodex.agentstorage.contract.InvalidHistoryBoundaryException
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertContinuationUnavailableException
import io.github.stream29.kodex.agentstorage.contract.RevertInitializationUnavailableException
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.TurnCancellingException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlJson
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnInvalidException
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnReleasePhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.agentturn.contract.settlementMessage
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.runnerChangeOrNull
import io.github.stream29.kodex.agentturn.contract.responsesPatchOrNull
import io.github.stream29.kodex.openai.BuiltInModelCatalog
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.client.contract.OpenAiSelfFormattedFailure
import io.github.stream29.kodex.openai.client.contract.formatOpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.client.contract.openAiFailureSummary
import io.github.stream29.kodex.openai.compactionThreshold
import io.github.stream29.kodex.openai.resolveModelInfo
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.spawnterminal.BoundTerminalRecoveryResult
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
import kotlinx.coroutines.ensureActive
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
import java.util.Collections
import java.util.IdentityHashMap

private val logger = KotlinLogging.logger {}

// v18 Completed.Failure no longer carries a lease or turn clock. Fence cleanup by durable turn,
// not lease: the watchdog can finish the same Stop under a replacement lease.
internal val MainTrackFrontier.failureReceipt: String
    get() = "turn-failure:${revertClock.value}:${turnClock.value}"

private fun TurnStopReason.abortReason(): TurnAbortReason = when (this) {
    TurnStopReason.Cancelled -> TurnAbortReason.Cancelled
    is TurnStopReason.Failed -> TurnAbortReason.Failed
}

internal fun EventOutcome?.awaitOutput(now: Instant): AwaitEventOutput = when (this) {
    is EventOutcome.Occurred -> AwaitEventOutput(
        now, eventId = eventId, occurredAt = occurredAt, payload = awaitPayloadElement(),
    )
    is EventOutcome.TimedOut -> AwaitEventOutput(now, timedOut = true, eventId = eventId, occurredAt = occurredAt)
    is EventOutcome.Retired -> AwaitEventOutput(now, eventId = eventId, retiredReason = reason)
    is EventOutcome.DeliveryFailed -> AwaitEventOutput(now, deliveryFailedReason = reason)
    null -> AwaitEventOutput(now, interrupted = true)
}

private val ProgressCommitTypes: Set<CommitType> =
    CommitType.DisplayStreamInvalidatingTypes - setOf(CommitType.Continuation)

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
        cwdEnvironmentName = dependencies.cwdEnvironmentName,
        agentPathProvider = dependencies.loadAgentPath,
        remoteContextProvider = dependencies.remoteContextProvider,
        availableShellsProvider = dependencies.availableShellsProvider,
    )

    private val prefixSource: AgentContextPrefixSource =
        AgentContextPrefixSource { settings, includeWorkspaceDocs ->
            prefixResolver.resolve(settings, agentId, includeWorkspaceDocs)
        }

    private fun responsesProvider(): AgentLlmProvider =
        responsesOverride ?: ResponsesLlmProvider(
            client = dependencies.client,
            toolSpecs = fixedTools.specs,
            providerResolver = dependencies.providerResolver,
            contextBudgetTokens = { config, sessionLimit ->
                val model = dependencies.modelResolver?.invoke(config.providerId, config.model)
                    ?: dependencies.modelCatalog?.resolve(config.model)
                    ?: resolveModelInfo(BuiltInModelCatalog, config.model)
                model.compactionThreshold(sessionLimit)
            },
            clock = dependencies.clock,
        )

    private suspend fun resolveProvider(
        cwd: AgentCwd,
        config: AgentProviderConfig,
    ): AgentLlmProvider? =
        when (config) {
            is AgentProviderConfig.Acp -> dependencies.acpProviderFactory?.create(agentId, cwd, config, dependencies)
            is AgentProviderConfig.Responses -> responsesProvider()
            is AgentProviderConfig.Gemini -> dependencies.geminiProviderResolver?.let { resolver ->
                GeminiLlmProvider(
                    resolveTarget = resolver,
                    toolSpecs = fixedTools.specs,
                    clock = dependencies.clock,
                )
            }
        }

    private suspend fun validateSwitch(
        frontier: MainTrackFrontier,
        previous: KodexAgentSettings,
        request: SwitchLlmRequest,
    ): ExecutionReconfigureHooks.Validation {
        val continuation = storage.latestActiveContinuationWithIndex(
            frontier.revertClock.value, frontier.mainTrackIndex,
        )?.cursor
        return executionReconfigureHooks.validateAndNormalize(
            agentId, previous, request.cwd, request.providerConfig, continuation,
            request.explicit, request.responsesOptions, request.acpOptions,
        )
    }

    private fun SwitchLlmRequest.normalized(accepted: ExecutionReconfigureHooks.Validation.Accepted) = copy(
        cwd = accepted.normalizedCwd,
        providerConfig = accepted.normalizedConfig,
        responsesOptions = accepted.normalizedResponsesOptions,
        acpOptions = accepted.normalizedAcpOptions,
    )

    private suspend fun parkedAt(frontier: MainTrackFrontier, state: AgentState): Boolean {
        if (state is AgentState.ToolPending || state == AgentState.Resuming ||
            state is AgentState.AwaitPending && state.hasImmediateOutcome
        ) return false
        val stop = storage.currentTurnStop()
        return stop.turnClock == frontier.turnClock && stop.lastStopped == frontier.turnClock
    }

    override suspend fun drainControls(onLeaseAcquired: () -> Unit): Unit = supervisorScope {
        val leaseId = TurnLeaseId(Uuid.random().toString())
        val leaseAcquiredMark = timeSource.markNow()
        val lease = store.startTurn(agentId, leaseId)
        val release = TurnRelease()
        suspend fun <T> settling(work: suspend (suspend () -> Unit) -> T): T =
            withRecoveryLease(lease, timeSource, { store.heartbeatTurn(agentId, leaseId) }, work)
        val inherited = settling {
            recoveryOperation { store.getTurnState(agentId) } as? TurnState.Active
        }?.takeIf { it.leaseId == leaseId } ?: throw TurnOwnershipLost()
        val cancellation = inherited.phase as? TurnPhase.Cancelling
        if (cancellation != null) {
            val reason = cancellation.reason
            withContext(NonCancellable) {
                settling<Unit> {
                    val frontier = recoveryOperation { storage.currentMainTrackFrontier() }
                    if (inherited.turnClock != null && inherited.turnClock == frontier.turnClock) {
                        // Watchdog sealed this PG turn. Keep the Redis lease and PG frontier fences.
                        val handoffControls = ControlsMirror(store, agentId, leaseId)
                        val cleanupHost = RuntimeProviderHost(storage, store, agentId, leaseId, frontier,
                            currentCoroutineContext().job, handoffControls, dependencies.clock,
                            streamPublisher, streamSink, turnNotificationCallbacks, isSubagent = isSubagent)
                        settleCancellation(cleanupHost, handoffControls, leaseId, reason, watchdogHandoff = true, allowStoppedTurn = true)
                    }
                }
                store.releaseAndWake(agentId, leaseId, stopSettled = true)
                closePgTurnBestEffort(inherited.turnClock, leaseId)
            }
            onLeaseAcquired()
            return@supervisorScope
        }
        val controls = ControlsMirror(store, agentId, leaseId)
        var observation: TurnExecutionObservation? = null
        var outcome = TurnExecutionObservation.Outcome.Failure
        var ranTurn = false
        var failure: Throwable? = null
        val worker = async(start = CoroutineStart.LAZY) {
            // Drain notes, corrupted entries and stale listener/timeout wakeups before beginTurn
            // resets Completed. Deferred terminal notes alone can park without advancing turn_clock.
            var fastPathHandled = false
            var initial = TurnState.Active(leaseId)
            var parkedOrigin: MainTrackFrontier? = null
            while (true) {
                val live = store.getTurnState(agentId) as? TurnState.Active
                if (live?.leaseId != leaseId) throw TurnOwnershipLost()
                if (live.phase is TurnPhase.Cancelling) throw TurnStopRequested()
                val preFrontier = recoveryOperation { storage.currentMainTrackFrontier() }
                val prePosition = recoveryOperation {
                    storage.getStateAndPendingAt(preFrontier.revertClock, preFrontier.mainTrackIndex)
                }
                val canSilentPark = prePosition.state.canPark || prePosition.state == AgentState.Empty
                val snapshot = recoveryOperation { controls.refresh() }
                val selected = selectRunnable(prePosition.state, prePosition.pending, snapshot, preFrontier.revertClock)
                val candidate = (selected?.entry as? QueuedControlEntry.Valid)?.control
                val checkingGemini = candidate is TurnControl.ReconfigureExecution || candidate is TurnControl.Compact ||
                    (candidate is TurnControl.ProgressNote || selected?.entry is QueuedControlEntry.Corrupted) &&
                    snapshot.commands.any { it is TurnControl.ReconfigureExecution || it is TurnControl.Compact }
                val draining = initial.geminiDrainFrontier == preFrontier
                val parked = (checkingGemini || draining) && parkedAt(preFrontier, prePosition.state)
                parkedOrigin = preFrontier.takeIf { parked }
                if (!canSilentPark && !parked) break
                if (selected == null) {
                    if (!fastPathHandled && snapshot.entries.isEmpty()) break
                    val finished = withContext(NonCancellable) {
                        release.finishing = true
                        try {
                            store.finishTurnIfIdle(agentId, leaseId, snapshot.version).also { done ->
                                release.released = done
                                if (done) {
                                    release.parked = prePosition.state is AgentState.AwaitPending ||
                                        prePosition.state is AgentState.Completed.Failure
                                    release.silentIdleExit = true
                                    closeStreamBestEffort(leaseId)
                                }
                            }
                        } finally {
                            if (!release.released) release.finishing = false
                        }
                    }
                    if (finished) {
                        onLeaseAcquired()
                        return@async
                    }
                    continue
                }
                val entry = selected.entry
                when (entry) {
                    is QueuedControlEntry.Corrupted -> {
                        logger.warn { "Isolating malformed control: ${entry.errorMessage}" }
                    }
                    is QueuedControlEntry.Valid -> {
                        when (val command = entry.control) {
                            is TurnControl.ReconfigureExecution -> {
                                if (!parked || preFrontier.mainTrackIndex == 0L ||
                                    command.targetEpoch != null && command.targetEpoch != preFrontier.revertClock
                                ) break
                                val source = "control:${command.commandId}"
                                if (source in storage.findCommittedSourceEventIds(setOf(source), preFrontier.revertClock)) break
                                val previous = storage.getSettingsAt(preFrontier.mainTrackIndex)
                                when (command.intent.runnerChangeOrNull()) {
                                    is ExecutionRunnerTarget.Gemini, is RunnerPatch.GeminiPatch, null -> Unit
                                    else -> break
                                }
                                val request = try {
                                    previous.resolveIntent(command.intent, preFrontier.revertClock, defaultResponsesProviderId)
                                } catch (_: RejectedControl) {
                                    null
                                }?.copy(resume = command.resume) ?: break
                                if (request.providerConfig !is AgentProviderConfig.Gemini) break
                                // Bind the proof before validation can suspend, never to a command ID that ACK removes.
                                if (!draining) {
                                    val marked = initial.copy(geminiDrainFrontier = preFrontier)
                                    if (!store.transitionTurnState(agentId, initial, marked)) {
                                        val current = store.getTurnState(agentId) as? TurnState.Active
                                        if (current?.leaseId == leaseId && current.phase is TurnPhase.Cancelling) throw TurnStopRequested()
                                        throw TurnOwnershipLost()
                                    }
                                    initial = marked
                                }
                                val validation = validateSwitch(preFrontier, previous, request)
                                when (validation) {
                                    is ExecutionReconfigureHooks.Validation.Accepted -> try {
                                        if (!request.normalized(validation).isUnchangedGemini(previous)) break
                                    } finally {
                                        validation.releaseGuard?.invoke()
                                    }
                                    is ExecutionReconfigureHooks.Validation.Rejected -> if (validation.providerUnavailable == null) break
                                }
                                if (storage.currentMainTrackFrontier() != preFrontier) continue
                                val verified = store.getTurnState(agentId) as? TurnState.Active
                                if (verified?.leaseId != leaseId) throw TurnOwnershipLost()
                                if (verified.phase is TurnPhase.Cancelling) throw TurnStopRequested()
                                if (validation is ExecutionReconfigureHooks.Validation.Rejected) {
                                    publishRejection(command, validation.reason.name, validation.detail)
                                }
                            }
                            is TurnControl.ProgressNote -> {
                                if (command.targetEpoch != preFrontier.revertClock) {
                                    controls.ackExact(entry, snapshot.version) {}
                                    fastPathHandled = true
                                    continue
                                }
                                storage.appendProgressNoteIfAt(
                                    expectedRevertClock = preFrontier.revertClock,
                                    expectedTurnClock = preFrontier.turnClock,
                                    message = command.message,
                                    sourceEventId = "control:${command.commandId}",
                                    timestamp = dependencies.clock.now(),
                                    verifyLease = {
                                        val verified = runBlocking { withTimeout(2_000) { store.getTurnState(agentId) } } as? TurnState.Active
                                        if (verified?.leaseId != leaseId) throw TurnOwnershipLost()
                                        if (verified.phase is TurnPhase.Cancelling) throw TurnStopRequested()
                                    },
                                )
                                store.publishHead(agentId, storage.currentHead())
                                controls.ackExact(entry, snapshot.version) {}
                                fastPathHandled = true
                                continue
                            }
                            is TurnControl.Steer -> {
                                val validEpoch = command.targetEpoch == null || command.targetEpoch == preFrontier.revertClock
                                val observedEventId = if (validEpoch) command.pureListenerObservedEventIdOrNull(agentId) else null
                                if (observedEventId == null || prePosition.pending.hasActiveBuiltinAwaitFor(observedEventId)) break
                            }
                            is TurnControl.AwaitTimeout -> {
                                if (command.matchesActiveAwait(prePosition.state, preFrontier)) break
                            }
                            else -> break
                        }
                    }
                }
                // A CAS miss must reselect against a fresh lease, frontier and queue snapshot.
                if (controls.ackControl(entry.rawToken, expectedVersion = snapshot.version, expectedIndex = selected.index)) {
                    fastPathHandled = true
                }
            }
            val previous = recoveryOperation { storage.currentMainTrackFrontier().turnClock }
            check(previous.value < Long.MAX_VALUE) { "Agent $agentId turn clock is exhausted." }
            val proposed = TurnClock(previous.value + 1)
            if (!store.transitionTurnState(agentId, initial, TurnState.Active(leaseId, turnClock = proposed))) {
                val live = store.getTurnState(agentId) as? TurnState.Active
                if (live?.leaseId == leaseId && live.phase is TurnPhase.Cancelling) throw TurnStopRequested()
                throw TurnOwnershipLost()
            }
            val preBeginHead = if (storage !is DynamicEventAgentStorage) storage.currentHead() else null
            val (beginHead, frontier) = storage.beginTurn(expectedTurnClock = previous) {
                // PG's short row-locked callback must not outlive the Redis request budget.
                val live = runBlocking { withTimeout(2_000) { store.getTurnState(agentId) } } as? TurnState.Active
                if (live?.leaseId != leaseId || live.turnClock != proposed) throw TurnOwnershipLost()
            }
            if (preBeginHead != null && beginHead != preBeginHead) {
                republishRecoveredHead()
            }
            release.boundTurnClock = frontier.turnClock
            release.boundInitialFrontier = frontier
            onLeaseAcquired()
            recoveryOperation { controls.refresh() }
            val host = RuntimeProviderHost(
                storage, store, agentId, leaseId, frontier,
                currentCoroutineContext().job, controls, dependencies.clock, streamPublisher,
                streamSink, turnNotificationCallbacks, readBound = dependencies.readAcpHistoryBound,
                isSubagent = isSubagent,
            )
            release.activeHost = host
            val observation = currentCoroutineContext()[TurnExecutionObserver]?.start?.invoke(agentId, leaseId.value)
                .also { observation = it }
            val runner = TurnRunner(host, controls, leaseId, release, observation,
                parkedOrigin?.copy(turnClock = proposed) == frontier,
            )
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
                        active.phase is TurnPhase.Cancelling && !release.suppressStopCancel -> worker.cancel(TurnStopRequested())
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
                currentCoroutineContext()[TurnReportedFailures]?.markReported(e)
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
                    if (!release.released) settling<Unit> { stopRenewal ->
                        val live = recoveryOperation { store.getTurnState(agentId) } as? TurnState.Active
                        if (live?.leaseId == leaseId) {
                            val cancelling = live.phase as? TurnPhase.Cancelling
                            val retain = failure is InvalidTerminalHistory ||
                                cancelling == null && failure is RecoverableTurnInterruptionException
                            if (retain && cancelling == null && (!recoverInterruptedTurns || failure is InvalidTerminalHistory)) {
                                stopRenewal()
                                store.releaseAndWake(agentId, leaseId)
                                release.released = true
                                closePgTurnBestEffort(live.turnClock, leaseId)
                            } else if (!retain && !(cancelling == null && recoverInterruptedTurns && failure is CancellationException)) {
                                val terminalFailure = failure?.takeUnless {
                                    it is CancellationException || it is RecoverableTurnInterruptionException ||
                                        it is TurnInvalidException || it is TurnCancellingException ||
                                        it.isProviderWriteOwnershipLost()
                                }
                                if (cancelling != null) {
                                    // Level 1: Stop won before durable turnClock bound to the lease.
                                    // Never confuse `null == null` with settlement; retain Cancelling lease for Watchdog.
                                    if (live.turnClock != null) {
                                        var cleanupFailure: Throwable? = null
                                        try {
                                            run {
                                                val frontier = recoveryOperation { storage.currentMainTrackFrontier() }
                                                if (live.turnClock != frontier.turnClock) throw TurnOwnershipLost()
                                                val host = RuntimeProviderHost(
                                                    storage, store, agentId, leaseId, frontier, worker, controls,
                                                    dependencies.clock, streamPublisher, streamSink, turnNotificationCallbacks,
                                                    isSubagent = isSubagent,
                                                )
                                                settleCancellation(host, controls, leaseId, cancelling.reason)
                                            }
                                        } catch (e: Throwable) {
                                            cleanupFailure = e
                                            throw e
                                        } finally {
                                            if (cleanupFailure == null) {
                                                try {
                                                    stopRenewal()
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
                                    var turnCommittedTerminal = false
                                    var endState: AgentState? = null
                                    try {
                                        val frontier = recoveryOperation { storage.currentMainTrackFrontier() }
                                        if (terminalFailure != null) {
                                            if (live.turnClock != frontier.turnClock) throw TurnOwnershipLost()
                                            val stateAtEnd = recoveryOperation { storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex) }
                                            endState = stateAtEnd
                                            val alreadyCommittedTerminal = stateAtEnd is AgentState.Completed &&
                                                release.boundInitialFrontier?.let { initialFrontier ->
                                                    frontier.revertClock == initialFrontier.revertClock &&
                                                        frontier.mainTrackIndex > initialFrontier.mainTrackIndex
                                                } == true
                                            val handoverParked = !alreadyCommittedTerminal &&
                                                release.boundInitialFrontier?.let { initialFrontier ->
                                                    frontier.revertClock == initialFrontier.revertClock &&
                                                        frontier.mainTrackIndex > initialFrontier.mainTrackIndex &&
                                                        storage.getSettingsAtOrNull(frontier.mainTrackIndex)?.let { settings ->
                                                            storage.isAcpNativeAskHandoverParked(
                                                                frontier = frontier,
                                                                settings = settings,
                                                                afterMainTrackIndex = initialFrontier.mainTrackIndex,
                                                            )
                                                        } == true
                                                } == true
                                            if (alreadyCommittedTerminal || handoverParked) {
                                                turnCommittedTerminal = true
                                                if (handoverParked) {
                                                    release.parked = true
                                                    logger.warn(terminalFailure) {
                                                        "Turn $leaseId for agent $agentId already handed over to an active ACP native ask " +
                                                            "at frontier $frontier; skipping Completed.Failure overwrite."
                                                    }
                                                } else {
                                                    logger.warn(terminalFailure) {
                                                        "Turn $leaseId for agent $agentId already committed terminal state " +
                                                            "$stateAtEnd at frontier $frontier; skipping Completed.Failure overwrite."
                                                    }
                                                }
                                                republishRecoveredHead()
                                                settledOwnError = stateAtEnd is AgentState.Completed.Failure
                                            } else {
                                                run {
                                                    val host = RuntimeProviderHost(
                                                        storage, store, agentId, leaseId, frontier, worker, controls,
                                                        dependencies.clock, streamPublisher, streamSink, turnNotificationCallbacks,
                                                        isSubagent = isSubagent,
                                                    )
                                                    failActiveTurn(
                                                        host, controls, leaseId, leaseId.value, "turn", "EXECUTION_FAILED",
                                                        terminalFailure.failureMessage(), cleanup = true,
                                                    )
                                                    settledOwnError = true
                                                }
                                            }
                                        } else {
                                            val stateAtEnd = recoveryOperation { storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex) }
                                            endState = stateAtEnd
                                            if (stateAtEnd is AgentState.ToolPending) {
                                                // Use the lease's clock, not a newer clock observed in storage.
                                                if (live.turnClock != frontier.turnClock) throw TurnOwnershipLost()
                                                val host = RuntimeProviderHost(
                                                    storage, store, agentId, leaseId, frontier, worker, controls,
                                                    dependencies.clock, streamPublisher, streamSink, turnNotificationCallbacks,
                                                    isSubagent = isSubagent,
                                                )
                                                settleInterruptedTools(host, cleanup = true)
                                            }
                                        }
                                    } catch (e: Throwable) {
                                        pendingCleanupFailure = e
                                        throw e
                                    } finally {
                                        // A normal release disarms Watchdog when the queue is empty.
                                        if (pendingCleanupFailure == null || !recoverInterruptedTurns ||
                                            pendingCleanupFailure is InvalidTerminalHistory
                                        ) try {
                                            stopRenewal()
                                            val releasePhase = store.releaseAndWake(
                                                agentId, leaseId, stopSettled = settledOwnError,
                                                wakeEvenIfIdle = release.wakeEvenIfIdle,
                                            )
                                            release.released = true
                                            closePgTurnBestEffort(live.turnClock ?: release.boundTurnClock, leaseId)
                                            if (releasePhase == TurnReleasePhase.Active &&
                                                (failure == null || turnCommittedTerminal) &&
                                                pendingCleanupFailure == null &&
                                                !release.parked &&
                                                endState is AgentState.Completed.Success
                                            ) {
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
                                                    settling {
                                                        val frontier = recoveryOperation { storage.currentMainTrackFrontier() }
                                                        if (frontier.turnClock != boundClock) throw TurnOwnershipLost()
                                                        val host = RuntimeProviderHost(
                                                            storage, store, agentId, leaseId, frontier, worker, controls,
                                                            dependencies.clock, streamPublisher, streamSink, turnNotificationCallbacks,
                                                            isSubagent = isSubagent,
                                                        )
                                                        val cancelledTurn = store.getTurnState(agentId) as? TurnState.Active
                                                        if (cancelledTurn?.leaseId != leaseId) throw TurnOwnershipLost()
                                                        val requested = cancelledTurn.phase as? TurnPhase.Cancelling
                                                            ?: throw TurnOwnershipLost()
                                                        settleCancellation(host, controls, leaseId, requested.reason)
                                                    }
                                                    store.releaseAndWake(agentId, leaseId, stopSettled = true)
                                                    release.released = true
                                                    closePgTurnBestEffort(boundClock, leaseId)
                                                } catch (_: TurnInvalidException) {
                                                    // Watchdog owns eviction.
                                                } catch (stopErr: Throwable) {
                                                    logger.warn(stopErr) { "Failed to settle concurrent cancel during release for agent $agentId." }
                                                    throw stopErr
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
                    if (primary !== cleanup) {
                        primary.addSuppressed(cleanup)
                        if (cleanup !is CancellationException || cleanup.cause != null) {
                            logger.warn(cleanup) { "Turn $leaseId cleanup for agent $agentId failed." }
                        }
                    }
                } finally {
                    if (!release.completedNotified && !release.silentIdleExit) {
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
            val stopped = storage.stopTurn(turnClock)
            if (stopped && storage !is DynamicEventAgentStorage) {
                store.publishHead(agentId, storage.currentHead())
            }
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
        @Volatile var boundInitialFrontier: MainTrackFrontier? = null
        var released = false
        var parked = false
        var completedNotified = false
        var silentIdleExit = false
        var wakeEvenIfIdle = false
    }

    private suspend fun resolveProvider(
        frontier: MainTrackFrontier,
    ): AgentLlmProvider {
        val settings = storage.getSettingsAt(frontier.mainTrackIndex)
        val config = settings.runner.providerConfig
        return resolveProvider(settings.cwd, config)
            ?: if (config is AgentProviderConfig.Gemini) throw ProviderUnavailableException(config.providerId)
            else throw RejectedControl("TARGET_UNAVAILABLE", config.unavailableMessage())
    }

    private fun AgentProviderConfig.unavailableMessage(): String = when (this) {
        is AgentProviderConfig.Acp -> "ACP client '$clientConfigId' is unavailable."
        is AgentProviderConfig.Responses -> "Responses provider '$providerId' is unavailable."
        is AgentProviderConfig.Gemini -> "Gemini provider '$providerId' is unavailable."
    }

    private suspend fun republishRecoveredHead() {
        try {
            store.publishHead(agentId, storage.currentHead())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Could not republish recovered head for Agent $agentId." }
        }
    }

    private suspend fun interruptedToolCommits(
        frontier: MainTrackFrontier,
        pending: List<PendingRecord>,
        snapshot: RawControlsSnapshot,
        controls: ControlsMirror,
        terminalsToDisableNotify: MutableList<EnvironmentTerminalRef>,
    ): List<AgentCommit> {
        val starts = storage.bindingStarts(frontier, pending)
        val observations = mutableMapOf<PendingRecord, TerminalObservation>()
        for (record in pending) {
            val observed = when (record) {
                is PendingSpawnTerminal -> spawnTerminalClient.observeBinding(
                    record, starts[record] ?: continue, closing = true,
                )
                is PendingSpawnTerminalAwait -> spawnTerminalClient.observeTerminal(
                    record.terminalId, record.arguments, record.startedAt,
                )
                else -> continue
            }
            observations[record] = observed
        }
        val exits = snapshot.terminalExits(frontier.revertClock).toMutableMap()
        if (observations.isNotEmpty()) {
            exits += recoveryOperation { controls.refresh() }.terminalExits(frontier.revertClock)
            val missing = observations.values.filter {
                it.decision !is BoundTerminalRecoveryResult.Exited &&
                    it.decision !is BoundTerminalRecoveryResult.UnknownOutcome && it.ref !in exits
            }.mapTo(mutableSetOf()) { it.ref }
            if (storage is DynamicEventAgentStorage && missing.isNotEmpty()) {
                for ((ref, fact) in recoveryOperation { storage.readTerminalExits(missing) }) {
                    fact.terminalExit()?.takeIf { it.terminalId == ref }?.let { exits[ref] = it }
                }
            }
        }
        return pending.mapNotNull { record ->
            val observed = observations[record] ?: return@mapNotNull record.toFailedCommitOrNull(
                "tool execution interrupted before completion",
            )
            val call = record as PendingToolCall
            val result = when (val decision = observed.decision) {
                is BoundTerminalRecoveryResult.UnknownOutcome -> StableSpawnTerminalResult.Failure(decision.message)
                is BoundTerminalRecoveryResult.Exited -> checkNotNull(observed.output(dependencies.clock, null))
                else -> {
                    val output = observed.output(dependencies.clock, exits[observed.ref])
                    if (output != null && output.value.isFinalExit) output else {
                        observed.error?.let {
                            logger.warn(it) { "Could not snapshot interrupted terminal ${observed.ref.value}." }
                        }
                        if (!observed.arguments.notifyOnExit) terminalsToDisableNotify += observed.ref
                        if (record is PendingSpawnTerminalAwait) {
                            return@mapNotNull record.toFailedCommitOrNull("tool execution interrupted before completion")
                        }
                        StableSpawnTerminalResult.Failure(
                            "Tool execution interrupted before completion; terminal ${observed.ref.value} may still be running.",
                        )
                    }
                }
            }
            StableSpawnTerminal(call.callId, call.itemId, observed.arguments, result)
        }
    }

    private suspend fun ControlsMirror.ackFailureNotes(
        notes: List<Pair<QueuedControlEntry.Valid, TurnControl.ProgressNote>>,
        committedIds: Set<String>,
    ) {
        for ((entry, note) in notes) {
            if ("control:${note.commandId}" !in committedIds) continue
            runCatching {
                val latest = current()
                val match = latest.entries.firstOrNull {
                    it is QueuedControlEntry.Valid && it.rawToken == entry.rawToken && it.control == note
                } as? QueuedControlEntry.Valid
                if (match != null) ackExact(match, latest.version) {}
            }.onFailure { failure ->
                if (failure is CancellationException) throw failure
                logger.warn(failure) {
                    "Could not ack flushed ProgressNote ${note.commandId} after Completed.Failure."
                }
            }
        }
    }

    private suspend fun failActiveTurn(
        host: RuntimeProviderHost,
        controls: ControlsMirror,
        leaseId: TurnLeaseId,
        commandId: String,
        kind: String,
        code: String,
        message: String,
        cleanup: Boolean,
        allowStoppedTurn: Boolean = false,
        handoff: Boolean = false,
        abortReason: TurnAbortReason? = null,
    ) {
        val view = if (cleanup) host.pendingCleanupHost(allowStoppedTurn) else host
        val initial = recoveryOperation { view.currentFrontier() }
        var frontier = initial
        while (true) {
            val snapshot = recoveryOperation { controls.refresh() }
            val notes = snapshot.entries.mapNotNull { raw ->
                val valid = raw as? QueuedControlEntry.Valid ?: return@mapNotNull null
                val note = valid.control as? TurnControl.ProgressNote ?: return@mapNotNull null
                if (note.targetEpoch == frontier.revertClock) valid to note else null
            }
            val receiptIds = notes.mapTo(mutableSetOf(frontier.failureReceipt)) { "control:${it.second.commandId}" }
            val committedIds = recoveryOperation {
                storage.findCommittedSourceEventIds(receiptIds, frontier.revertClock)
            }
            if (frontier.failureReceipt in committedIds) {
                controls.ackFailureNotes(notes, committedIds)
                republishRecoveredHead()
                return
            }
            val position = recoveryOperation {
                storage.getStateAndPendingAt(frontier.revertClock, frontier.mainTrackIndex)
            }
            if (frontier != initial && position.state is AgentState.Completed &&
                (position.stateCommit?.commitIndex ?: 0L) > initial.mainTrackIndex
            ) {
                republishRecoveredHead()
                return
            }
            val terminalsToDisableNotify = mutableListOf<EnvironmentTerminalRef>()
            val failedTools = interruptedToolCommits(
                frontier, position.pending, snapshot, controls, terminalsToDisableNotify,
            )
            val active = if (handoff) recoveryOperation {
                storage.getSettingsAtOrNull(frontier.mainTrackIndex)?.let {
                    storage.activeAcpContinuationWithIndex(it, frontier)
                }
            } else null
            val sourceEventIds = LinkedHashMap<Int, String>()
            val commits = buildList {
                addAll(failedTools)
                if (position.pending.isNotEmpty()) add(Snapshot.PendingTools(emptyList()))
                for ((_, note) in notes.distinctBy { it.second.commandId }) {
                    val id = "control:${note.commandId}"
                    if (id in committedIds) continue
                    sourceEventIds[size] = id
                    add(IndexEvent.NoSteer.ProgressNote(note.message))
                }
                if (active != null) add(Continuation.Invalid(CancelUnfencedInvalidationReason, frontier.mainTrackIndex))
                if (abortReason != null) add(IndexEvent.Steer.TurnAborted(abortReason, message))
                else add(IndexEvent.NoSteer.FailureNotice(message))
                sourceEventIds[size] = frontier.failureReceipt
                add(Completed.Failure(message, abortReason))
            }
            val live = recoveryOperation { store.getTurnState(agentId) } as? TurnState.Active
            if (live?.leaseId != leaseId || live.turnClock != frontier.turnClock) throw TurnOwnershipLost()
            val stopping = live.phase as? TurnPhase.Cancelling
            if (abortReason == null && stopping != null) {
                settleCancellation(host, controls, leaseId, stopping.reason)
                return
            }
            val written = try {
                host.commitFailureBatch(
                    expected = frontier,
                    commits = commits,
                    sourceEventIds = sourceEventIds,
                    cleanup = cleanup,
                    allowStoppedTurn = allowStoppedTurn,
                )
                recoveryProgress()
                true
            } catch (failure: Exception) {
                if (failure !is RecoverableTurnInterruptionException) failure.propagateRecoveryFence()
                currentCoroutineContext().ensureActive()
                // Recheck ownership before reconciling a lost write reply. A newer index alone
                // proves neither that our batch landed nor that its pending records still apply.
                val latest = recoveryOperation { view.currentFrontier() }
                val confirmed = recoveryOperation {
                    storage.findCommittedSourceEventIds(receiptIds, frontier.revertClock)
                }
                if (frontier.failureReceipt !in confirmed) {
                    if (latest.mainTrackIndex > frontier.mainTrackIndex) {
                        frontier = latest
                        continue
                    }
                    throw RecoverableTurnInterruptionException("Could not confirm failure batch for $frontier.", failure)
                }
                controls.ackFailureNotes(notes, confirmed)
                republishRecoveredHead()
                false
            }
            if (written) controls.ackFailureNotes(notes, receiptIds)
            if (active != null) runCatching { acpBridgeRegistry?.closeAgent(agentId) }
                .onFailure {
                    if (it is CancellationException) throw it
                    logger.warn(it) { "Could not close residual ACP bridge for $agentId" }
                }
            for (terminalId in terminalsToDisableNotify) {
                try {
                    spawnTerminalClient.disableExitNotification(terminalId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    logger.warn(failure) {
                        "Could not disable exit notifications for interrupted terminal ${terminalId.value}."
                    }
                }
            }
            if (!written) return
            break
        }

        val turnError = TurnError(commandId, kind, code, message)
        try {
            store.publishTurnError(agentId, turnError)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Failed to publish live turn error for agent $agentId after durable Completed.Failure." }
        }
        try {
            turnNotificationCallbacks?.onTurnFailed(agentId, leaseId, initial.revertClock, turnError)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) { "Failed to deliver turn failure notification for agent $agentId." }
        }
    }

    private suspend fun settleCancellation(
        host: RuntimeProviderHost,
        controls: ControlsMirror,
        leaseId: TurnLeaseId,
        reason: TurnStopReason,
        watchdogHandoff: Boolean = false,
        allowStoppedTurn: Boolean = false,
    ) {
        val cancelled = reason == TurnStopReason.Cancelled
        val id = leaseId.value
        failActiveTurn(
            host = host,
            controls = controls,
            leaseId = leaseId,
            commandId = id,
            kind = if (cancelled) "stop" else "fail_turn",
            code = if (cancelled) "CANCELLED" else "EXECUTION_FAILED",
            message = reason.settlementMessage(),
            cleanup = true,
            allowStoppedTurn = allowStoppedTurn,
            handoff = watchdogHandoff,
            abortReason = reason.abortReason(),
        )
    }

    private fun Throwable.failureMessage(): String {
        val raw = message?.takeIf(String::isNotBlank)
        if (this is OpenAiSelfFormattedFailure && raw != null) return raw
        val diagnostic = (this as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
        if (this is OpenAiFailureDiagnosticCarrier && diagnostic != null) {
            if (raw == null) return openAiFailureSummary(this)
            return buildString {
                append(raw)
                append(' ')
                append(formatOpenAiFailureDiagnostic(diagnostic, retries, operationId))
                if (diagnostic.errorMessage.isNullOrBlank() && cause != null) {
                    append(" (")
                    append(openAiFailureSummary(cause!!, includeDiagnostics = false))
                    append(')')
                }
            }
        }
        return raw ?: openAiFailureSummary(this)
    }

    private inner class TurnRunner(
        private val host: RuntimeProviderHost,
        private val controls: ControlsMirror,
        private val leaseId: TurnLeaseId,
        private val release: TurnRelease,
        private val observation: TurnExecutionObservation?,
        private var isolatedControls: Boolean,
    ) {
        var ranTurn = false
            private set
        private val workspace = dependencies.workspaceMount?.let { TurnWorkspace(host, it, timeSource) }
        private val prefixCache = TurnContextPrefixSource(prefixSource)
        private val turnPrefix = projection(waitForConnection = false)

        // Manual compaction and switch preparation use a fresh owner observation without waiting.
        // Sampling wraps this source in a separate, lazy request-local snapshot, even on degradation.
        private fun projection(waitForConnection: Boolean): AgentContextPrefixSource {
            if (workspace == null && dependencies.remoteContextProvider == null) return prefixCache
            return object : AgentContextPrefixSource {
                override val hasRemoteWorkspace: Boolean get() = true

                override suspend fun resolve(
                    settings: KodexAgentSettings,
                    includeWorkspaceDocs: Boolean,
                ): AgentContextPrefix {
                    if (!includeWorkspaceDocs) return prefixCache.resolve(settings, false)
                    // Standalone scanners supply no generation, so cannot establish lease-wide reuse.
                    val remote = workspace ?: return prefixSource.resolve(settings)
                    val id = settings.cwd.environmentId
                    val mount = remote.mount()
                    val initial = mount?.let { remote.lookup(it, id) }
                    return prefixCache.resolveWorkspace(settings, mount, initial?.generation) {
                        if (mount == null) {
                            return@resolveWorkspace TurnContextPrefixSource.WorkspaceProjection(
                                prefixResolver.resolve(settings, agentId, includeWorkspaceDocs = false), null,
                            )
                        }
                        val expected = host.currentFrontier()
                        val owner = if (waitForConnection) remote.select(mount, id, initial) else initial
                        suspend fun checkAccess() {
                            currentCoroutineContext().ensureActive()
                            if (host.currentFrontier() != expected) {
                                throw RecoverableTurnInterruptionException("Workspace projection lost its execution frontier.")
                            }
                            remote.checkMount(mount)
                        }
                        var scannedGeneration: Long? = null
                        val resolved = try {
                            prefixResolver.resolve(settings, agentId) scan@{ sources ->
                                checkAccess()
                                val first = owner?.generation
                                if (owner != null && first == null) return@scan null
                                val result = mount.scan(agentId, settings.cwd, sources, first)
                                if (waitForConnection && first != null && result.offlineBeforeDispatch) {
                                    val next = remote.replacement(mount, id, first)?.generation ?: return@scan null
                                    checkAccess()
                                    return@scan mount.scan(agentId, settings.cwd, sources, next).documents
                                        ?.also { scannedGeneration = next }
                                }
                                result.documents?.also { scannedGeneration = first }
                            }
                        } catch (failure: IllegalStateException) {
                            failure.propagateRecoveryFence()
                            (failure.cause as? Exception)?.propagateRecoveryFence()
                            throw failure
                        }
                        currentCoroutineContext().ensureActive()
                        remote.checkMount(mount)
                        // Check after shell discovery. An empty scan is reusable, a generation
                        // change during assembly leaves this snapshot local to the request.
                        val stable = scannedGeneration?.takeIf { remote.lookup(mount, id)?.generation == it }
                        TurnContextPrefixSource.WorkspaceProjection(resolved, stable)
                    }
                }
            }
        }

        private fun toolBatch(active: AgentLlmProvider, origin: MainTrackFrontier): KodexToolRuntime =
            KodexToolRuntime(
                host = host,
                tools = fixedTools.tools,
                spawnTerminalClient = spawnTerminalClient,
                clock = dependencies.clock,
                logger = logger,
                completeToolCall = { active.completeToolCall(host, it) },
                bindPendingSpawnTerminal = host::bindPendingSpawnTerminal,
                replacePendingWithTerminalAwait = { target, startedAt, timeout ->
                    host.replacePendingWithTerminalAwait(target, startedAt, timeout)
                },
                hasActionableControl = ::hasActionableControlForToolPending,
                workspace = workspace,
                origin = origin,
            )

        private suspend fun provider(frontier: MainTrackFrontier? = null): AgentLlmProvider =
            resolveProvider(frontier ?: host.currentFrontier())

        private suspend fun executeSwitch(
            frozenFrontier: MainTrackFrontier,
            request: SwitchLlmRequest,
            onCommitted: suspend (settledPending: List<PendingRecord>, applied: SwitchLlmResult.Applied) -> Unit = { _, _ -> },
        ): SwitchLlmResult {
            if (frozenFrontier.mainTrackIndex == 0L) {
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
            val frozenPending = pendingAt(frozenFrontier)
            if (frozenPending.any { it !is PendingAwaitRecord }) {
                return SwitchLlmResult.Rejected(
                    SwitchLlmRejection.InvalidState,
                    "Cannot change execution configuration while ordinary tools are pending.",
                )
            }
            val accepted = when (val validation = validateSwitch(frozenFrontier, previous, request)) {
                is ExecutionReconfigureHooks.Validation.Accepted -> validation
                is ExecutionReconfigureHooks.Validation.Rejected ->
                    return SwitchLlmResult.Rejected(validation.reason, validation.detail, validation.providerUnavailable)
            }
            var guardReleased = false
            fun releaseGuardOnce() {
                if (!guardReleased) {
                    guardReleased = true
                    accepted.releaseGuard?.invoke()
                }
            }
            val nonNotifyRunningTerminals = mutableListOf<EnvironmentTerminalRef>()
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
                val normalizedRequest = request.normalized(accepted)
                if (normalizedRequest.isUnchangedGemini(previous)) {
                    return SwitchLlmResult.Applied(frozenFrontier.mainTrackIndex, compacted = false, continuationReused = false)
                }
                val targetConfig = normalizedRequest.providerConfig
                val targetProvider = resolveProvider(normalizedRequest.cwd, targetConfig)
                    ?: return SwitchLlmResult.Rejected(
                        SwitchLlmRejection.TargetUnavailable, targetConfig.unavailableMessage(),
                        (targetConfig as? AgentProviderConfig.Gemini)?.let { ProviderUnavailableException(it.providerId) },
                    )
                val settled = mutableListOf<AgentCommit.CompletedTool>()
                if (frozenPending.isNotEmpty()) {
                    val now = dependencies.clock.now()
                    for (record in frozenPending) {
                        when (record) {
                            is PendingAwait -> {
                                settled += StableAwait(
                                    callId = record.callId,
                                    itemId = record.itemId,
                                    arguments = record.arguments,
                                    result = StableAwaitEventResult.Output(
                                        record.immediateOutcome.awaitOutput(now),
                                    ),
                                )
                            }
                            is PendingSpawnTerminalAwait -> {
                                val prepared = prepareSpawnTerminalSettlementForReconfigure(record)
                                settled += prepared.commit
                                if (!record.arguments.notifyOnExit && !prepared.isTerminal) {
                                    nonNotifyRunningTerminals += record.terminalId
                                }
                            }
                            else -> return SwitchLlmResult.Rejected(
                                SwitchLlmRejection.InvalidState,
                                "Cannot change execution configuration while ordinary tools are pending.",
                            )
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
                val apply: suspend () -> SwitchLlmResult = {
                    host.switchLlm(
                        frozenFrontier = frozenFrontier,
                        request = normalizedRequest,
                        targetCodec = targetProvider.switchCodec,
                        prefixSource = turnPrefix,
                        commitPreparation = commitPreparation,
                        frozenPending = frozenPending,
                        settled = settled,
                    )
                }
                if (request.commandId != null) {
                    host.withControlSource(checkNotNull(request.commandId), { it is KodexAgentSettings }, apply)
                } else apply()
            } finally {
                withContext(NonCancellable) {
                    releaseGuardOnce()
                }
            }
            if (result is SwitchLlmResult.Applied && result.commitIndex > frozenFrontier.mainTrackIndex) {
                onCommitted(frozenPending, result)
                withContext(NonCancellable) {
                    if (nonNotifyRunningTerminals.isNotEmpty()) {
                        disableTerminalNotificationsBestEffort(nonNotifyRunningTerminals)
                    }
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

        /** True only for a definitive provider refusal before any write, not an unknown commit. */
        private suspend fun compactAt(command: TurnControl.Compact): Boolean {
            var unavailable = false
            var commitFrontier: MainTrackFrontier? = null
            var committedIndex: Long? = null
            var expectedBatch = emptyList<AgentCommit>()
            val manualHost = object : ProviderHost by host {
                override val compactionCommandId: String get() = command.commandId
                override suspend fun commit(
                    expected: MainTrackFrontier,
                    commits: List<AgentCommit>,
                    replayThrough: Long?,
                    expectedPending: List<PendingRecord>?,
                ): Long {
                    if (commits.none { it is CompactionPoint }) {
                        return host.commit(expected, commits, replayThrough, expectedPending)
                    }
                    commitFrontier = expected
                    val batch = commits.map { item ->
                        when (item) {
                            is CompactionPoint.Native -> item.copy(commandId = command.commandId)
                            is CompactionPoint.Summary -> item.copy(commandId = command.commandId)
                            else -> item
                        }
                    }
                    val next = if (command.resume) Resume() else Completed.Success
                    expectedBatch = batch + next
                    return try {
                        host.withControlSource(command.commandId, { it is CompactionPoint }) {
                            host.commit(expected, expectedBatch, replayThrough, expectedPending)
                        }.also { committedIndex = it }
                    } catch (failure: MainTrackFrontierMismatchException) {
                        if (failure.progressDrift && failure.actual == expected) {
                            commitFrontier = null
                            expectedBatch = emptyList()
                        }
                        throw failure
                    }
                }
            }
            host.resetTurnSession()
            host.phase(TurnPhase.Compacting)
            try {
                manualHost.compactAtSafePoint(
                    provider(), turnPrefix, CompactionTrigger.Manual, CompactionReason.UserRequested,
                    CompactionPhase.StandaloneTurn,
                )
                if (committedIndex == null) throw RecoverableTurnInterruptionException(
                    "Compaction ${command.commandId} returned without a confirmed checkpoint.",
                )
            } catch (failure: Exception) {
                if (failure is CancellationException || failure is RecoverableTurnInterruptionException ||
                    failure.isProviderWriteOwnershipLost() || failure is TurnInvalidException ||
                    failure is TurnCancellingException || failure is TurnErrorAlreadyCommittedException ||
                    failure is MainTrackFrontierMismatchException || failure is TurnStoreException
                ) throw failure
                val expected = commitFrontier
                if (committedIndex == null && expected != null) {
                    val actual = host.currentFrontier()
                    if (actual.revertClock != expected.revertClock || actual.turnClock != expected.turnClock) throw failure
                    val head = storage.currentHead()
                    if (head.revertClock != expected.revertClock) throw failure
                    val receipt = storage.compactionReceipt(command.commandId, head).terminal
                    if (receipt?.commit is CompactionPoint && receipt.commitIndex == actual.mainTrackIndex &&
                        receipt.commitIndex > expected.mainTrackIndex
                    ) {
                        val group = storage.getCommitsIn(receipt.commitIndex..receipt.commitIndex, expectedRevertClock = expected.revertClock)
                        val offset = expectedBatch.indexOfFirst { it is CompactionPoint }
                        val start = group.indexOfFirst { it.position == receipt.position } - offset
                        if (start >= 0 && group.drop(start).take(expectedBatch.size).map { it.commit } == expectedBatch) {
                            committedIndex = receipt.commitIndex
                        }
                    }
                }
                if (committedIndex != null) {
                    logger.warn { "Compaction ${command.commandId} committed at $committedIndex despite a subsequent error." }
                    republishRecoveredHead()
                } else {
                    if (expected != null) {
                        throw RecoverableTurnInterruptionException(
                            "Compaction ${command.commandId} has no confirmed receipt; retaining the command.", failure,
                        )
                    }
                    unavailable = failure is ProviderUnavailableException
                    val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
                    val diagnostic = generateSequence<Throwable>(failure) { it.cause }
                        .takeWhile(seen::add)
                        .firstNotNullOfOrNull { (it as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic }
                    val reason = when {
                        failure is ProviderUnavailableException -> "ProviderUnavailable"
                        failure is RejectedControl -> failure.code
                        else -> diagnostic?.reason?.name ?: diagnostic?.termination?.name
                            ?: failure.message?.takeIf(String::isNotBlank)
                    }
                    val message = when {
                        diagnostic?.reason == OpenAiFailureReason.ContextLengthExceeded ->
                            "Compaction input exceeds the model context window. Resume or switch to a larger context."
                        diagnostic?.reason == OpenAiFailureReason.InsufficientQuota ||
                            diagnostic?.reason == OpenAiFailureReason.SpendLimitExceeded ->
                            "Compaction provider quota exhausted. Switch to an available provider."
                        !failure.message.isNullOrBlank() || diagnostic != null -> failure.failureMessage()
                        else -> "Could not generate a compaction checkpoint. Check the provider and compaction settings."
                    }
                    report(
                        command, "COMPACTION_GENERATION_FAILED", message,
                        compaction = ManualCompactionResult(command.commandId, ManualCompactionResult.Status.GenerationFailed, reason),
                    )
                }
            }
            host.phase(TurnPhase.Running)
            return unavailable
        }

        private suspend fun recordCompactionFailure(result: ManualCompactionResult, message: String) {
            val expected = host.currentFrontier()
            val head = storage.currentHead()
            if (head.revertClock != expected.revertClock) throw RevertClockMismatchException(expected.revertClock, head.revertClock)
            val prior = storage.compactionReceipt(result.commandId, head)
            if (prior.terminal != null) {
                republishRecoveredHead()
                return
            }
            val rejection = IndexEvent.NoSteer.CompactionRejected(message, result)
            if (prior.sourceOccupied) host.commit(expected, listOf(rejection), replayThrough = head.headIndex)
            else host.withControlSource(result.commandId, { it is IndexEvent.NoSteer.CompactionRejected }) {
                host.commit(expected, listOf(rejection), replayThrough = head.headIndex)
            }
        }

        suspend fun drain() {
            var beforeInputs: Long? = null
            // Keep the grant only for this provider-produced batch, including a rejected Revert.
            var dispatchTools: KodexToolRuntime? = null
            var obligation = ContinuationObligation.None
            var noProgress = 0
            var lastNoProgressFact: NoProgressFact? = null

            fun resetObligations(resetNoProgress: Boolean = false) {
                beforeInputs = null
                dispatchTools = null
                obligation = ContinuationObligation.None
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
                afterPending: List<PendingRecord>,
                refreshedAfter: RawControlsSnapshot,
            ) {
                if (!afterPhase.canRequestLlm || progress) {
                    noProgress = 0
                    lastNoProgressFact = null
                    return
                }
                if (result == RequestFinish.YieldedAfterWait) {
                    return
                }
                val fact = NoProgressFact(refreshedAfter.version, afterFrontier.revertClock, afterFrontier.mainTrackIndex)
                val hasActionable = when (result) {
                    RequestFinish.Deferred ->
                        selectRunnable(afterPhase, afterPending, refreshedAfter, afterFrontier.revertClock) != null
                    RequestFinish.Continue ->
                        storage.hasValidPreemptingHead(refreshedAfter.commands, afterFrontier)
                    RequestFinish.Finish, RequestFinish.Skipped, RequestFinish.YieldedAfterWait -> false
                }
                if (hasActionable && fact != lastNoProgressFact) {
                    lastNoProgressFact = fact
                    return
                }
                lastNoProgressFact = fact
                check(++noProgress < 8) { "Provider made no progress after repeated continuations." }
            }

            while (true) {
                val frontier = recoveryOperation { host.currentFrontier() }
                val position = recoveryOperation { storage.getStateAndPendingAt(frontier.revertClock, frontier.mainTrackIndex) }
                val phase = position.state

                host.requireActiveTurn()
                val snapshot = recoveryOperation { controls.refresh() }
                val selected = selectRunnable(phase, position.pending, snapshot, frontier.revertClock)
                if (isolatedControls && (frontier != release.boundInitialFrontier || phase == AgentState.Resuming ||
                        phase is AgentState.ToolPending || phase is AgentState.AwaitPending && phase.hasImmediateOutcome)
                ) isolatedControls = false
                if (selected == null && isolatedControls) {
                    if (finishIfIdle(snapshot.version, notifyCompleted = false)) {
                        release.parked = true
                        return
                    }
                    continue
                }
                if (selected != null) {
                    val rawEntry = selected.entry
                    if (rawEntry is QueuedControlEntry.Corrupted) {
                        logger.warn { "Isolating malformed control: ${rawEntry.errorMessage}" }
                        controls.ackControl(rawEntry.rawToken, snapshot.version, selected.index)
                        noProgress = 0
                        lastNoProgressFact = null
                        continue
                    }
                    val entry = rawEntry as QueuedControlEntry.Valid
                    val command = entry.control
                    if (command !is TurnControl.ReconfigureExecution && command !is TurnControl.Compact &&
                        command !is TurnControl.ProgressNote
                    ) isolatedControls = false
                    val validEpoch = command.targetEpoch == null || command.targetEpoch == frontier.revertClock
                    if (command is TurnControl.ProgressNote && !validEpoch) {
                        noProgress = 0
                        lastNoProgressFact = null
                        controls.ackExact(entry, snapshot.version) {}
                        continue
                    }
                    val receiptId = "control:${command.commandId}"
                    if (command is TurnControl.Compact) {
                        val head = storage.currentHead()
                        if (head.revertClock != frontier.revertClock) throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
                        val receipt = storage.compactionReceipt(command.commandId, head)
                        if (receipt.terminal != null || receipt.sourceOccupied) {
                            isolatedControls = false
                            if (receipt.terminal != null) republishRecoveredHead()
                            else report(command, "SOURCE_CONFLICT", "Command ID already belongs to another control.")
                            controls.ackExact(entry, snapshot.version) {}
                            continue
                        }
                    }
                    val receiptEpoch = when {
                        command is TurnControl.Revert && command.targetEpoch.value < Long.MAX_VALUE &&
                            frontier.revertClock.value == command.targetEpoch.value + 1 -> frontier.revertClock
                        command is TurnControl.ReconfigureExecution && validEpoch -> frontier.revertClock
                        else -> null
                    }
                    if (receiptEpoch != null &&
                        receiptId in recoveryOperation { storage.findCommittedSourceEventIds(setOf(receiptId), receiptEpoch) }
                    ) {
                        isolatedControls = false
                        if (command is TurnControl.Revert) {
                            try {
                                executionReconfigureHooks.onEnvironmentReverted(agentId)
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                logger.warn(failure) { "Post-revert recovery terminal credential revocation failed for agent $agentId." }
                            }
                            acpBridgeRegistry?.closeAgent(agentId)
                            store.publishHead(agentId, storage.currentHead())
                            store.pruneControls(agentId, command.targetEpoch)
                            release.wakeEvenIfIdle = command.resume
                            release.parked = true
                            return
                        }
                        republishRecoveredHead()
                        controls.ackExact(entry, snapshot.version) {
                            check(receiptId in storage.findCommittedSourceEventIds(setOf(receiptId), receiptEpoch))
                        }
                        if (command is TurnControl.ReconfigureExecution && !command.resume) {
                            release.parked = true
                            release.wakeEvenIfIdle = false
                            return
                        }
                        continue
                    }
                    // Use the queue item's identity, not its text, to recover an already committed input.
                    val steerSourceId = (command as? TurnControl.Steer)?.let {
                        it.sourceEventId ?: entry.deliveryId?.let { deliveryId -> "control-delivery:$deliveryId" }
                            ?: "control:${it.commandId}"
                    }
                    if (validEpoch && steerSourceId != null &&
                        steerSourceId in recoveryOperation {
                            storage.findCommittedSourceEventIds(setOf(steerSourceId), frontier.revertClock)
                        }
                    ) {
                        republishRecoveredHead()
                        controls.ackExact(entry, snapshot.version) {
                            check(steerSourceId in recoveryOperation {
                                storage.findCommittedSourceEventIds(setOf(steerSourceId), frontier.revertClock)
                            })
                        }
                        continue
                    }
                    val builtinListenerEventId = if (validEpoch && command is TurnControl.Steer) {
                        command.pureListenerObservedEventIdOrNull(agentId)
                    } else null
                    if (builtinListenerEventId != null && !position.pending.hasActiveBuiltinAwaitFor(builtinListenerEventId)) {
                        // Drop unmatched in-flight pure-listener DynamicEventObserved without invoking provider
                        // or writing source_event_id, preserving future await_event subscriptions on the same event.
                        controls.ackExact(entry, snapshot.version) {}
                        noProgress = 0
                        lastNoProgressFact = null
                        continue
                    }
                    // Read before ACK: a storage failure must not discard the pending control.
                    val liveSteer = if (validEpoch && command is TurnControl.Steer) {
                        storage.liveSubagentAskSteer(command)
                    } else null
                    val containsObjectiveEvent = liveSteer.containsObjectiveEventSteer()
                    // ACP checks device availability without attaching or consuming user input first.
                    // Objective events persist durably without requiring a provider first.
                    var steerPreflightYielded = false
                    val unavailable = try {
                        if (liveSteer != null && liveSteer.events.isNotEmpty() &&
                            frontier.mainTrackIndex > 0 && !containsObjectiveEvent
                        ) {
                            val preflightProvider = provider(frontier)
                            steerPreflightYielded = preflightProvider.beforeConsumeSteer(
                                host = host,
                                settings = storage.getSettingsAt(frontier.mainTrackIndex),
                                controlsVersion = snapshot.version,
                            ) == SteerPreflightResult.YieldToSafepoint
                        }
                        null
                    } catch (e: Exception) {
                        if (e is CancellationException || e is RecoverableTurnInterruptionException ||
                            e is TurnInvalidException || e is TurnCancellingException || e.isProviderWriteOwnershipLost()
                        ) throw e
                        if (e is ProviderUnavailableException) {
                            RejectedControl("TARGET_UNAVAILABLE", e.failureMessage())
                        } else {
                            e
                        }
                    }
                    if (steerPreflightYielded) continue
                    val resumeRejection = if (command is TurnControl.Resume && validEpoch) {
                        try {
                            if (frontier.mainTrackIndex == 0L) throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
                            if (stillNeedsResume(command, frontier) &&
                                (command.interruptedAtIndex == null || !phase.canPark) &&
                                (command.interruptedAtIndex == null || !storage.hasActiveAcpNativeAskWait(
                                    frontier,
                                    storage.getSettingsAt(frontier.mainTrackIndex),
                                )) &&
                                phase !is AgentState.AwaitPending
                            ) {
                                val ready = host.currentFrontier()
                                val readyPhase = storage.getStateAt(ready.revertClock, ready.mainTrackIndex)
                                if (readyPhase.canRequestLlm || readyPhase is AgentState.Completed) {
                                    val recorded = if (readyPhase == AgentState.Resuming) resumeAt(ready) else null
                                    val reason = mergeResumeReason(recorded?.reason, command.reason)
                                    if (recorded?.reason != reason) {
                                        host.commit(ready, listOf(Resume(reason)))
                                    }
                                }
                            }
                            null
                        } catch (rejection: RejectedControl) {
                            rejection
                        }
                    } else null
                    // The selected wrapper stays in the queue until the outcome is known.
                    noProgress = 0
                    lastNoProgressFact = null
                    if (command is TurnControl.AwaitTimeout) {
                        if (!command.matchesActiveAwait(phase, frontier)) {
                            controls.ackExact(entry, snapshot.version) {}
                            continue
                        }
                    } else if (!validEpoch) {
                        isolatedControls = false
                        report(command, "STALE_EPOCH",
                            "Timeline epoch mismatch: expected ${command.targetEpoch?.value}, actual ${frontier.revertClock.value}.")
                        controls.ackExact(entry, snapshot.version) {}
                        continue
                    }
                    observation?.command(command, command is TurnControl.Resume && command.interruptedAtIndex != null)
                    var reverted = false
                    var reconfigured = false
                    var acknowledge = true
                    try {
                        if (resumeRejection != null) throw resumeRejection
                        if (unavailable != null) throw unavailable
                        when (command) {
                            is TurnControl.Steer -> {
                                val steerEvents = checkNotNull(liveSteer).events
                                if (steerEvents.isEmpty()) continue
                                if (frontier.mainTrackIndex == 0L) {
                                    throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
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
                                val steerSourceIds = steerSourceId?.let { mapOf(0 to it) }.orEmpty()
                                val interruptedBySubagentAsk = liveEvents.any { it is StableSubagentAskEvent }
                                val isPureListenerWakeup = builtinListenerEventId != null
                                if (phase is AgentState.AwaitPending && (isPureListenerWakeup || selected.hasDeferredProgressNote)) {
                                    // StableAwait alone delivers a listener event. Keep other unabsorbed inputs
                                    // queued so deferred ProgressNotes land at K+1 before the input at K+2.
                                    val settledTerminalIds = settleAwaits(
                                        events = phase.events,
                                        now = dependencies.clock.now(),
                                        inboundOccurred = command.occurredEvent,
                                        preserveInterruptedTargets = interruptedBySubagentAsk,
                                    ) { false }
                                    dispatchTools = null
                                    obligation = ContinuationObligation.SettledWork
                                    acknowledge = isPureListenerWakeup || liveEvents.all {
                                        it is StableTerminalExitedEvent && it.terminalId in settledTerminalIds
                                    }
                                    continue
                                }
                                if (phase is AgentState.AwaitPending && storage is DynamicEventAgentStorage) {
                                    // Single atomic PG transaction: settle all batch waits + append non-duplicate inbound Steer (§五.2).
                                    // A child Ask interrupts the tool call, not the original event targets.
                                    settleAwaits(
                                        events = phase.events,
                                        now = dependencies.clock.now(),
                                        trailingCommits = liveEvents,
                                        trailingSourceEventIds = steerSourceIds,
                                        inboundOccurred = command.occurredEvent,
                                        preserveInterruptedTargets = interruptedBySubagentAsk,
                                    ) { false }
                                    dispatchTools = null
                                    if (beforeInputs == null) beforeInputs = preWriteIndex
                                    obligation = ContinuationObligation.SettledWork
                                    continue
                                }
                                var settledAwait = false
                                val remainingEvents = if (phase is AgentState.AwaitPending) {
                                    val settledTerminalIds = settleAwaits(
                                        phase.events, dependencies.clock.now(), inboundOccurred = command.occurredEvent,
                                    ) { false }
                                    settledAwait = true
                                    preWriteIndex = host.currentFrontier().mainTrackIndex
                                    liveEvents.filterNot {
                                        it is StableTerminalExitedEvent && it.terminalId in settledTerminalIds
                                    }
                                } else liveEvents
                                dispatchTools = null
                                if (remainingEvents.isNotEmpty()) {
                                    host.withSteerSourceEventId(steerSourceId) {
                                        host.consumeSteer(remainingEvents)
                                    }
                                    if (beforeInputs == null) beforeInputs = preWriteIndex
                                    if (settledAwait) obligation = ContinuationObligation.SettledWork
                                } else {
                                    // All live events were absorbed by newly settled awaits.
                                    obligation = ContinuationObligation.SettledWork
                                }
                                continue
                            }
                            is TurnControl.AwaitTimeout -> {
                                when (val anchor = command.anchor) {
                                    is AwaitTimeoutAnchor.Builtin -> {
                                        check(phase is AgentState.AwaitPending)
                                        settleAwaits(phase.events.filter { it.callId == anchor.callId }, dependencies.clock.now()) { true }
                                    }
                                    is AwaitTimeoutAnchor.Acp -> error("Legacy ACP timeouts never match an active wait.")
                                }
                                dispatchTools = null
                                obligation = ContinuationObligation.SettledWork
                                continue
                            }
                            is TurnControl.Resume -> {
                                dispatchTools = null
                                continue
                            }
                            is TurnControl.Compact -> {
                                if (!phase.canCompact) throw RejectedControl("PRECONDITION_FAILED", "Cannot compact with empty history or pending work.")
                                val unavailable = compactAt(command)
                                if (!unavailable || storage.getSettingsAt(frontier.mainTrackIndex).runner !is AgentRunnerSettings.Gemini) {
                                    isolatedControls = false
                                }
                                continue
                            }
                            is TurnControl.ReconfigureExecution -> {
                                reconfigure(command, frontier) { settledPending, cwdChanged ->
                                    isolatedControls = false
                                    reconfigured = true
                                    if (cwdChanged || !command.resume) {
                                        release.parked = true
                                        release.wakeEvenIfIdle = command.resume
                                    }
                                    dispatchTools = null
                                    if (settledPending.isNotEmpty()) obligation = ContinuationObligation.SettledWork
                                }
                                if (release.parked) return
                                continue
                            }
                            is TurnControl.ProgressNote -> {
                                host.commitProgressNote(command)
                                continue
                            }
                            is TurnControl.Revert -> {
                                val head = storage.currentHead()
                                if (command.untilExclusive <= 1L || command.untilExclusive - 1 > head.headIndex) {
                                    throw RejectedControl("INVALID_PAYLOAD", "Invalid history boundary.")
                                }
                                val previousSettings = if (frontier.mainTrackIndex > 0) {
                                    storage.getSettingsAtOrNull(frontier.mainTrackIndex)
                                } else null
                                if (previousSettings?.runner is AgentRunnerSettings.Acp &&
                                    acpBridgeRegistry == null
                                ) throw RejectedControl("UNSUPPORTED", "ACP Revert requires bridge retirement support.")
                                val previousEnvironmentId = previousSettings?.cwd?.environmentId
                                // Storage truncates all tracks and cancels old timeouts in its revert transaction.
                                withContext(NonCancellable) {
                                    val updated = try {
                                        host.revert(command)
                                    } catch (failure: RevertInitializationUnavailableException) {
                                        throw RejectedControl("PRECONDITION_FAILED", checkNotNull(failure.message), failure)
                                    } catch (failure: RevertContinuationUnavailableException) {
                                        throw RejectedControl("PRECONDITION_FAILED", checkNotNull(failure.message), failure)
                                    } catch (failure: InvalidHistoryBoundaryException) {
                                        throw RejectedControl("INVALID_PAYLOAD", checkNotNull(failure.message), failure)
                                    }
                                    resetObligations(resetNoProgress = true)
                                    host.resetTurnSession()
                                    reverted = true
                                    release.parked = true
                                    release.wakeEvenIfIdle = command.resume
                                    val revertedEnvironmentId = storage.getSettingsAtOrNull(updated.headIndex)?.cwd?.environmentId
                                    if (previousEnvironmentId != null &&
                                        revertedEnvironmentId != null &&
                                        revertedEnvironmentId != previousEnvironmentId
                                    ) {
                                        try {
                                            executionReconfigureHooks.onEnvironmentReverted(agentId)
                                        } catch (cancelled: CancellationException) {
                                            throw cancelled
                                        } catch (failure: Exception) {
                                            logger.warn(failure) { "Post-revert terminal credential revocation failed for agent $agentId." }
                                        }
                                    }
                                    var retirementFailure: Exception? = null
                                    try {
                                        acpBridgeRegistry?.closeAgent(agentId)
                                    } catch (e: Exception) {
                                        retirementFailure = e
                                        throw e
                                    } finally {
                                        try {
                                            // Redis deduplicates equal heads: only publish after bridge retirement.
                                            store.publishHead(agentId, updated)
                                        } catch (e: Exception) {
                                            if (retirementFailure == null) throw e
                                            if (retirementFailure !== e) retirementFailure.addSuppressed(e)
                                        }
                                    }
                                    store.pruneControls(agentId, frontier.revertClock)
                                }
                                return
                            }
                        }
                    } catch (rejection: RejectedControl) {
                        acknowledge = false
                        if (reconfigured) throw rejection
                        val detail = rejection.message?.takeIf { it.isNotBlank() }
                        val message = rejection.cause?.let { listOfNotNull(detail, openAiFailureSummary(it)).joinToString(" ") }
                            ?: detail ?: openAiFailureSummary(rejection)
                        if (command is TurnControl.Steer || command is TurnControl.Resume && rejection.code != "PRECONDITION_FAILED") {
                            failActiveTurn(
                                host, controls, leaseId, command.commandId, "turn", rejection.code, message,
                                cleanup = false,
                            )
                            acknowledge = true
                            return
                        }
                        if (!rejection.geminiUnavailable) isolatedControls = false
                        report(command, rejection.code, message, rejection)
                        acknowledge = true
                        continue
                    } catch (e: Exception) {
                        acknowledge = false
                        if (e is TurnInvalidException || e is TurnCancellingException ||
                            e is RecoverableTurnInterruptionException || e.isProviderWriteOwnershipLost()
                        ) throw e
                        throw RecoverableTurnInterruptionException(
                            "Control ${command.commandId} did not reach a confirmed outcome; retaining the queue item.", e,
                        )
                    } catch (e: Throwable) {
                        acknowledge = false
                        throw e
                    } finally {
                        if (acknowledge && !reverted) {
                            controls.ackExact(entry, snapshot.version) {}
                        }
                    }
                }

                if (phase is AgentState.ToolPending) {
                    val batch = dispatchTools
                    if (batch != null) {
                        host.phase(TurnPhase.ExecuteTool)
                        val dispatchOutcome = batch.handlePendingTools()
                        host.phase(TurnPhase.Running)
                        noProgress = 0
                        lastNoProgressFact = null
                        when (dispatchOutcome) {
                            ToolDispatchOutcome.YieldedForControl -> continue
                            ToolDispatchOutcome.BatchCompleted -> {
                                dispatchTools = null
                                val afterToolsFrontier = host.currentFrontier()
                                val afterToolsPhase = storage.getStateAt(afterToolsFrontier.revertClock, afterToolsFrontier.mainTrackIndex)
                                when (afterToolsPhase) {
                                    is AgentState.AwaitPending -> resetObligations(resetNoProgress = true)
                                    is AgentState.ToolPending -> Unit // Non-local pending remains without permission; cleared on next loop.
                                    else -> {
                                        obligation = ContinuationObligation.SettledWork
                                    }
                                }
                            }
                        }
                    } else {
                        // No runnable control owns this batch and no tool dispatch was armed.
                        // Retire interrupted ordinary tools before returning to FIFO or publishing idle.
                        settleInterruptedTools(host, cleanup = false)
                        resetObligations(resetNoProgress = true)
                    }
                    continue
                }

                if (phase.canRequestLlm) {
                    val settings = storage.getSettingsAt(frontier.mainTrackIndex)
                    val resumeEval = storage.evaluateResumeForAcp(frontier, settings, position.stateCommit)
                    val unconsumedResume = resumeEval.unconsumedResume
                    val explicitResume = resumeEval.explicitResume
                    if (storage.shouldParkForAcpNativeAsk(frontier, settings, beforeInputs, explicitResume)) {
                        val parkSnapshot = controls.refresh()
                        if (selectRunnable(phase, position.pending, parkSnapshot, frontier.revertClock) == null &&
                            finishIfIdle(parkSnapshot.version, notifyCompleted = false)
                        ) {
                            release.parked = true
                            return
                        }
                        controls.refresh()
                        continue
                    }
                    val refreshed = controls.refresh()
                    if (selectRunnable(phase, position.pending, refreshed, frontier.revertClock) != null) continue
                    if (host.currentFrontier() != frontier) continue
                    val active = provider(frontier)
                    val resolvedObligation = when {
                        obligation == ContinuationObligation.InterruptedWork -> ContinuationObligation.InterruptedWork
                        storage.hasUnfinishedAcpDispatch(frontier, settings) -> ContinuationObligation.InterruptedWork
                        phase == AgentState.ToolCompleted && obligation == ContinuationObligation.None ->
                            ContinuationObligation.SettledWork
                        else -> obligation
                    }
                    val turn = ProviderTurn(
                        resumeReason = unconsumedResume?.reason,
                        beforeInputsIndex = beforeInputs,
                        continuationObligation = resolvedObligation,
                        resumeRequested = unconsumedResume != null,
                        controlsVersion = refreshed.version,
                    )
                    host.phase(TurnPhase.RequestLlm())
                    val before = host.currentFrontier()
                    val previouslyRanTurn = ranTurn
                    ranTurn = true
                    host.turnSession { active.openTurnSession() }
                    val requestPrefix = if (settings.runner is AgentRunnerSettings.Acp) turnPrefix
                    else TurnContextPrefixSource(projection(waitForConnection = true))
                    val result = active.requestLlm(host, turn, requestPrefix)
                    if (result == RequestFinish.Deferred ||
                        result == RequestFinish.Skipped ||
                        result == RequestFinish.YieldedAfterWait
                    ) {
                        ranTurn = previouslyRanTurn
                    }
                    host.phase(TurnPhase.Running)
                    val after = host.currentFrontier()
                    val nextPosition = storage.getStateAndPendingAt(after.revertClock, after.mainTrackIndex)
                    val next = nextPosition.state
                    val progress = after.mainTrackIndex > before.mainTrackIndex &&
                        storage.getLastCommitsIn(
                            (before.mainTrackIndex + 1)..after.mainTrackIndex,
                            ProgressCommitTypes,
                            limit = 1, expectedRevertClock = after.revertClock,
                        ).isNotEmpty()
                    dispatchTools = if ((result == RequestFinish.Continue || result == RequestFinish.Finish) &&
                        after.mainTrackIndex > before.mainTrackIndex &&
                        next is AgentState.ToolPending &&
                        next.events.any { it is PendingToolCall && it !is PendingAwaitRecord }
                    ) toolBatch(active, after) else null
                    if (result == RequestFinish.Continue || result == RequestFinish.Finish) {
                        beforeInputs = null
                        obligation = if (result == RequestFinish.Continue && next.canRequestLlm) {
                            ContinuationObligation.InterruptedWork
                        } else ContinuationObligation.None
                    }
                    val refreshedAfter = if (result == RequestFinish.Deferred ||
                        result == RequestFinish.YieldedAfterWait ||
                        (result == RequestFinish.Continue && !progress)
                    ) {
                        controls.refresh()
                    } else {
                        controls.current()
                    }
                    recordNoProgressCheck(result, progress, after, next, nextPosition.pending, refreshedAfter)
                    continue
                }

                if (phase is AgentState.AwaitPending && phase.hasImmediateOutcome) {
                    settleAwaits(phase.events, dependencies.clock.now()) { false }
                    dispatchTools = null
                    obligation = ContinuationObligation.SettledWork
                    noProgress = 0
                    lastNoProgressFact = null
                    continue
                }

                if (!phase.canPark && phase != AgentState.Empty && ranTurn) {
                    error("Execution cannot park in phase $phase.")
                }
                if (finishIfIdle(snapshot.version, notifyCompleted = phase is AgentState.Completed.Success)) {
                    release.parked = phase is AgentState.AwaitPending || phase is AgentState.Completed.Failure
                    return
                }
                controls.refresh()
            }
        }

        private suspend fun hasActionableControlForToolPending(
            expected: MainTrackFrontier,
            pending: PendingToolCall,
        ): Boolean {
            host.requireActiveTurn()
            val refreshed = controls.refresh()
            val currentFrontier = host.currentFrontier()
            val currentPosition = storage.getStateAndPendingAt(currentFrontier.revertClock, currentFrontier.mainTrackIndex)
            if (currentFrontier != expected || currentPosition.state !is AgentState.ToolPending ||
                currentPosition.pending.firstOrNull { it is PendingToolCall && it !is PendingAwaitRecord } != pending
            ) throw RecoverableTurnInterruptionException("Tool dispatch no longer owns the selected pending call.")
            return selectRunnable(
                currentPosition.state,
                currentPosition.pending,
                refreshed,
                currentFrontier.revertClock,
            ) != null
        }

        // Only the current execution position can authorize a resume, never an older request.
        private suspend fun resumeAt(frontier: MainTrackFrontier): Resume? {
            val stateCommit = storage.getStateAndPendingAt(frontier.revertClock, frontier.mainTrackIndex)
                .takeIf { it.state == AgentState.Resuming }?.stateCommit ?: return null
            val resume = stateCommit.commit as? Resume ?: return null
            val settings = storage.getSettingsAtOrNull(frontier.mainTrackIndex) ?: return resume
            if (storage.isResumeConsumedByAcpHandover(settings, frontier, stateCommit.position)) return null
            return resume
        }

        private fun mergeResumeReason(current: ResumeReason?, incoming: ResumeReason): ResumeReason = when {
            current == ResumeReason.Handoff || incoming == ResumeReason.Handoff ->
                ResumeReason.Handoff
            current == ResumeReason.UserRequest || incoming == ResumeReason.UserRequest ->
                ResumeReason.UserRequest
            current == ResumeReason.Recovery || incoming == ResumeReason.Recovery ->
                ResumeReason.Recovery
            else -> incoming
        }

        private fun TurnControl?.containsObjectiveEventSteer(): Boolean =
            this is TurnControl.Steer && events.any {
                it is StableTerminalExitedEvent || it is StableSubagentCompletedEvent || it is StableSubagentAskEvent ||
                    it is Work.Event || it is StableScheduleEvent || it is StableAskUserEvent
            }

        private suspend fun settleAwaits(
            events: List<PendingAwaitRecord>,
            now: Instant,
            trailingCommits: List<AgentCommit> = emptyList(),
            trailingSourceEventIds: Map<Int, String> = emptyMap(),
            inboundOccurred: EventOutcome.Occurred? = null,
            preserveInterruptedTargets: Boolean = false,
            timedOut: (PendingAwaitRecord) -> Boolean,
        ): Set<EnvironmentTerminalRef> {
            val prepared = events.filterIsInstance<PendingSpawnTerminalAwait>().associateWith { pending ->
                host.requireActiveTurn()
                spawnTerminalClient.observeTerminal(
                    pending.terminalId, pending.arguments, pending.startedAt, timedOut(pending),
                )
            }
            val exits = if (prepared.isEmpty()) emptyMap() else recoveryOperation {
                val epoch = host.currentFrontier().revertClock
                controls.refresh().terminalExits(epoch, inboundOccurred)
            }
            fun resolve(record: PendingSpawnTerminalAwait, outcome: EventOutcome?): StableSpawnTerminal {
                val exit = outcome.terminalExit()?.takeIf { it.terminalId == record.terminalId } ?: exits[record.terminalId]
                return prepared.getValue(record).awaitCommit(record, dependencies.clock, exit, outcome is EventOutcome.TimedOut)
            }
            if (storage is DynamicEventAgentStorage) {
                val nonNotifyRunning = mutableListOf<EnvironmentTerminalRef>()
                val batchResult = host.settleBuiltinAwaitsBatch(
                    targets = events,
                    trailingCommits = trailingCommits,
                    trailingSourceEventIds = trailingSourceEventIds,
                    inboundOccurred = inboundOccurred,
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
                                val adjustedCommit = resolve(record, outcome)
                                val output = adjustedCommit.result as? StableSpawnTerminalResult.Output
                                if (!record.arguments.notifyOnExit && !output?.value.isFinalExit) {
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
                                (pending.immediateOutcome ?: inboundOccurred?.takeIf {
                                    it.eventId in pending.arguments.eventIds.orEmpty()
                                })?.awaitOutput(now) ?: when {
                                    timedOut(pending) -> AwaitEventOutput(now, timedOut = true)
                                    else -> AwaitEventOutput(now, interrupted = true)
                                },
                            ),
                        ),
                    )
                    is PendingSpawnTerminalAwait -> {
                        val completed = resolve(pending, inboundOccurred)
                        host.settlePending(pending, completed)
                        if ((completed.result as? StableSpawnTerminalResult.Output)?.value.isFinalExit) {
                            settled.add(pending.terminalId)
                        } else if (!pending.arguments.notifyOnExit) {
                            disableTerminalNotificationsBestEffort(listOf(pending.terminalId))
                        }
                    }
                }
            }
            return settled
        }

        private suspend fun prepareSpawnTerminalSettlement(
            pending: PendingSpawnTerminalAwait,
            didTimeOut: Boolean,
            missingSnapshotMessage: String = "Terminal ${pending.terminalId.value} is no longer available.",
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
                else StableSpawnTerminalResult.Failure(missingSnapshotMessage),
            )
            return PreparedTerminalSettlement(completed, isTerminal)
        }

        private suspend fun prepareSpawnTerminalSettlementForReconfigure(
            pending: PendingSpawnTerminalAwait,
        ): PreparedTerminalSettlement {
            val unknownMessage = "等待已中断，终端状态未知"
            return try {
                prepareSpawnTerminalSettlement(
                    pending = pending,
                    didTimeOut = false,
                    missingSnapshotMessage = unknownMessage,
                )
            } catch (failure: Exception) {
                if (failure is CancellationException ||
                    failure is TurnInvalidException ||
                    failure is TurnCancellingException ||
                    failure.isProviderWriteOwnershipLost()
                ) {
                    throw failure
                }
                logger.warn(failure) {
                    "Could not snapshot terminal ${pending.terminalId.value} while interrupting await for reconfigure."
                }
                PreparedTerminalSettlement(
                    commit = StableSpawnTerminal(
                        callId = pending.callId,
                        itemId = pending.itemId,
                        arguments = pending.arguments,
                        result = StableSpawnTerminalResult.Failure(unknownMessage),
                    ),
                    isTerminal = false,
                )
            }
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

        private suspend fun pendingAt(frontier: MainTrackFrontier): List<PendingRecord> =
            storage.getStateAndPendingAt(frontier.revertClock, frontier.mainTrackIndex).pending

        private suspend fun finishIfIdle(
            expectedControlsVersion: Long,
            notifyCompleted: Boolean,
        ): Boolean = withContext(NonCancellable) {
            release.finishing = true
            try {
                store.finishTurnIfIdle(agentId, leaseId, expectedControlsVersion).also { finished ->
                    release.released = finished
                    if (finished) {
                        closePgTurnBestEffort(release.boundTurnClock, leaseId)
                        if (notifyCompleted) {
                            release.completedNotified = true
                            closeStreamBestEffort(leaseId)
                            notifyTurnCompletedBestEffort(leaseId)
                        }
                    }
                }
            } finally {
                if (!release.released) release.finishing = false
            }
        }

        private suspend fun stillNeedsResume(command: TurnControl.Resume, frontier: MainTrackFrontier): Boolean {
            val since = command.interruptedAtIndex ?: return true
            if (since > frontier.mainTrackIndex) return false
            return storage.getLastCommitsIn(
                since..frontier.mainTrackIndex, setOf(CommitType.AssistantMessageFinal, CommitType.CompactionPoint, CommitType.CompletedSuccess, CommitType.CompletedFailure), limit = 1,
                expectedRevertClock = frontier.revertClock,
            ).isEmpty()
        }

        private suspend fun reconfigure(
            command: TurnControl.ReconfigureExecution,
            frontier: MainTrackFrontier,
            onCommitted: (settledPending: List<PendingRecord>, cwdChanged: Boolean) -> Unit,
        ) {
            if (frontier.mainTrackIndex == 0L) throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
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
                request = request.copy(resume = command.resume, commandId = command.commandId),
                onCommitted = { settledPending, applied ->
                    onCommitted(settledPending, storage.getSettingsAt(applied.commitIndex).cwd != previous.cwd)
                },
            )
            if (result is SwitchLlmResult.Rejected) {
                throw RejectedControl(
                    result.reason.name,
                    result.detail ?: "Execution switch rejected: ${result.reason}.",
                    geminiUnavailable = request.providerConfig is AgentProviderConfig.Gemini && result.providerUnavailable != null,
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
                else {
                    recordCompactionFailure(
                        ManualCompactionResult(command.commandId, ManualCompactionResult.Status.Rejected, code), message,
                    )
                }
                logger.warn { "Compaction ${command.commandId} on agent $agentId: $code (${compaction?.reason ?: code})." }
            } else if (cause?.cause != null || (cause != null && cause !is RejectedControl)) {
                logger.warn(cause) { "Control ${command.commandId} for agent $agentId failed ($code)." }
            }
            host.requireActiveTurn()
            publishRejection(command, code, message)
        }
    }

    private suspend fun publishRejection(command: TurnControl, code: String, message: String) {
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

    private data class PreparedTerminalSettlement(
        val commit: StableSpawnTerminal,
        val isTerminal: Boolean,
    )

    private suspend fun settleInterruptedTools(host: RuntimeProviderHost, cleanup: Boolean) {
        val writeHost = if (cleanup) host.pendingCleanupHost() else host
        val current = recoveryOperation { writeHost.currentFrontier() }
        val pending = recoveryOperation { storage.getStateAndPendingAt(current.revertClock, current.mainTrackIndex).pending }
        val starts = storage.bindingStarts(current, pending)
        for (record in pending) if (record !is PendingAwaitRecord) {
            if (record is PendingSpawnTerminal && record.terminalId != null && record.dispatchTicket != null) {
                recoverBoundPendingSpawnTerminal(
                    host = host,
                    pending = record,
                    startedAt = starts.getValue(record),
                    frontier = current,
                    cleanup = cleanup,
                    spawnTerminalClient = spawnTerminalClient,
                    clock = dependencies.clock,
                    complete = { result ->
                        writeHost.settlePending(
                            record,
                            StableSpawnTerminal(record.callId, record.itemId, record.arguments, result),
                        )
                    },
                )
            } else {
                val failure = record.toFailedCommitOrNull("Tool execution interrupted before completion")
                writeHost.settlePending(
                    record,
                    failure as? AgentCommit.CompletedTool,
                    trailingCommits = listOfNotNull(failure?.takeUnless { it is AgentCommit.CompletedTool }),
                )
            }
        }
    }

    private data class NoProgressFact(
        val controlsVersion: Long,
        val revertClock: RevertClock,
        val mainTrackIndex: Long,
    )
}
