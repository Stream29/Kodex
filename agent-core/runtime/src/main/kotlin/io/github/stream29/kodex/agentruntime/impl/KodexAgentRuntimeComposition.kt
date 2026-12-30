package io.github.stream29.kodex.agentruntime.impl

import io.github.stream29.kodex.eventbus.contract.DynamicEventBody
import io.github.stream29.kodex.eventbus.contract.publicPayloadElement

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TurnAbortReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Completed.Failure
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstate.contract.isProviderWriteOwnershipLost

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.contract.AgentContextCustomSource
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextDocument
import io.github.stream29.kodex.agentcontext.contract.mergeContextDocuments
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.impl.AgentContextPrefixResolver
import io.github.stream29.kodex.env.protocol.UnknownEnvironmentLabel
import io.github.stream29.kodex.env.protocol.formatEnvironmentDirectory
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.agentturn.contract.TurnLease
import io.github.stream29.kodex.agentruntime.contract.TurnExecutionObservation
import io.github.stream29.kodex.agentruntime.contract.TurnExecutionObserver
import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.contract.AcpTurn
import io.github.stream29.kodex.agentruntime.contract.AcpRetirement
import io.github.stream29.kodex.agentruntime.contract.AcpRetirementSource
import io.github.stream29.kodex.agentruntime.contract.RevalidatingDirectoryGuard
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentruntime.contract.TurnNotificationCallbacks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamSink
import io.github.stream29.kodex.agentruntime.contract.isResumePausedAt
import io.github.stream29.kodex.agentruntime.contract.wakesWithoutControls
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.composition.WorkspaceMount
import io.github.stream29.kodex.agentruntime.composition.WorkspaceOwner
import io.github.stream29.kodex.agentruntime.composition.WorkspaceScan
import io.github.stream29.kodex.agentruntime.contract.TurnReportedFailures
import io.github.stream29.kodex.agentstate.contract.AcpRemoteInstruction
import io.github.stream29.kodex.agentstate.contract.AcpRemoteSkill
import io.github.stream29.kodex.agentstate.contract.AcpRemoteSnapshot
import io.github.stream29.kodex.agentstate.contract.AgentContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentStateAndPending
import io.github.stream29.kodex.agentstate.contract.ManualCompactionHandling
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.TurnContextPrefixSource
import io.github.stream29.kodex.agentstate.contract.canManuallyCompact
import io.github.stream29.kodex.agentstate.contract.canRequestLlm
import io.github.stream29.kodex.agentstate.contract.canPark
import io.github.stream29.kodex.agentstate.contract.canResume
import io.github.stream29.kodex.agentstate.contract.manualCompactionHandling
import io.github.stream29.kodex.agentstate.contract.mergeResumeReason
import io.github.stream29.kodex.agentstate.contract.getStateAndPendingAt
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.contract.hasImmediateOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ResumeReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Resume
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ManualCompactionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwaitEventResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScriptRunExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.toInterruptedCommitOrNull
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.contract.DynamicEventAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionCommitResult
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionFollowup
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionPendingFence
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionReceiptConflictException
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionWriteOutcome
import io.github.stream29.kodex.agentstorage.contract.compactionReceipt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.TurnErrorAlreadyCommittedException
import io.github.stream29.kodex.agentturn.contract.TurnStoreException
import io.github.stream29.kodex.agentstorage.contract.DuplicateSourceEventException
import io.github.stream29.kodex.agentstorage.contract.FailureBatchReceipt
import io.github.stream29.kodex.agentstorage.contract.InvalidHistoryBoundaryException
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertContinuationUnavailableException
import io.github.stream29.kodex.agentstorage.contract.RevertInitializationUnavailableException
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.SwitchDecision
import io.github.stream29.kodex.agentturn.contract.SwitchDecisionStatus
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
import io.github.stream29.kodex.agentturn.contract.TurnWorkBoundary
import io.github.stream29.kodex.agentturn.contract.asEvidence
import io.github.stream29.kodex.agentturn.contract.resumeIntent
import io.github.stream29.kodex.agentturn.contract.settlementMessage
import io.github.stream29.kodex.agentturn.contract.switchIdentity
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.tool.awaitevent.AwaitEventOutput
import io.github.stream29.kodex.tool.spawnterminal.BoundTerminalRecoveryResult
import io.github.stream29.kodex.tool.spawnterminal.ScriptRunRef
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalClient
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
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
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

// v18 Completed.Failure no longer carries a lease or turn clock. Fence cleanup by durable turn,
// not lease: the watchdog can finish the same Stop under a replacement lease.
internal val MainTrackFrontier.failureReceipt: String
    get() = "turn-failure:${revertClock.value}:${turnClock.value}"

internal fun TurnWorkBoundary.successLowerBoundFor(currentRevertClock: RevertClock): Long? = when {
    currentRevertClock == revertClock -> mainTrackIndex
    revertClock.value < Long.MAX_VALUE && currentRevertClock.value == revertClock.value + 1L -> revertedHeadIndex
    else -> null
}

private fun TurnStopReason.abortReason(): TurnAbortReason = when (this) {
    TurnStopReason.Cancelled -> TurnAbortReason.Cancelled
    is TurnStopReason.Failed -> TurnAbortReason.Failed
}

internal fun EventOutcome?.awaitOutput(now: Instant): AwaitEventOutput = when (this) {
    is EventOutcome.Occurred -> AwaitEventOutput(
        now, eventId = eventId, occurredAt = occurredAt, payload = publicPayloadElement(),
    )
    is EventOutcome.TimedOut -> AwaitEventOutput(now, timedOut = true, eventId = eventId, occurredAt = occurredAt)
    is EventOutcome.Retired -> AwaitEventOutput(now, eventId = eventId, retiredReason = reason)
    is EventOutcome.DeliveryFailed -> AwaitEventOutput(now, deliveryFailedReason = reason)
    null -> AwaitEventOutput(now, interrupted = true)
}

private fun PendingAwait.localOutcome(inbound: EventOutcome.Occurred? = null): EventOutcome? = when {
    outcomeFrozen -> EventOutcome.Retired(arguments.eventIds.orEmpty().firstOrNull().orEmpty(), "Event unavailable.")
    immediateOutcome != null -> immediateOutcome
    else -> inbound?.takeIf { it.eventId in arguments.eventIds.orEmpty() }
}

private fun PendingSpawnTerminalAwait.retired(outcome: EventOutcome.Retired): StableSpawnTerminal =
    StableSpawnTerminal(callId, itemId, arguments, StableSpawnTerminalResult.Failure(outcome.reason))

private val ProgressCommitTypes: Set<CommitType> =
    CommitType.DisplayStreamInvalidatingTypes - setOf(CommitType.Continuation)

private val SafeSwitchRejectionCodes: Set<String> = setOf(
    SwitchLlmRejection.InvalidState.name,
    SwitchLlmRejection.TargetUnavailable.name,
    SwitchLlmRejection.MigrationFailed.name,
    SwitchLlmRejection.Unsupported.name,
    SwitchLlmRejection.AcpEnvironmentMismatch.name,
    SwitchLlmRejection.InvalidWorkspace.name,
    "PRECONDITION_FAILED",
    "INVALID_PAYLOAD",
)

private fun safeSwitchRejectionCode(code: String?): String =
    code?.takeIf { it in SafeSwitchRejectionCodes } ?: SwitchLlmRejection.Unsupported.name

private fun SwitchDecision.matchesCommand(
    agentId: AgentId,
    clock: RevertClock,
    command: TurnControl.ReconfigureExecution,
): Boolean =
    this.agentId == agentId &&
        this.revertClock == clock &&
        this.commandId == command.commandId &&
        this.identity == command.switchIdentity()

private sealed interface ReconfigureOutcome {
    data object Retry : ReconfigureOutcome
    data class Handled(val receipt: ReconfigureReceipt) : ReconfigureOutcome
}

private fun malformedReconfigureException(
    command: TurnControl.ReconfigureExecution,
    receipt: ReconfigureReceipt,
    cause: Throwable? = null,
): RecoverableTurnInterruptionException = RecoverableTurnInterruptionException(
    buildString {
        append("Malformed switch receipt for ")
        append(command.commandId)
        append(" at ")
        append(receipt.source.position)
        receipt.diagnostic?.let {
            append(": ")
            append(it)
        }
        append("; retaining the command.")
    },
    cause,
)

private data class ReconfigureCompletion(
    val acknowledge: Boolean,
    val clearDispatchTools: Boolean = false,
    val settledWork: Boolean = false,
    val returnFromTurn: Boolean = false,
)

private data class SteerOutcome(
    val acknowledge: Boolean = true,
    val clearDispatchTools: Boolean = false,
    val beforeInputs: Long? = null,
    val settledWork: Boolean = false,
)

@OptIn(kotlin.uuid.ExperimentalUuidApi::class)
internal class TurnRunner(
    private val storage: MutableKodexAgentStorage,
    private val dependencies: KodexAgentDependencies,
    private val store: TurnStore,
    private val recoverInterruptedTurns: Boolean,
    private val turnStreamSink: TurnStreamSink?,
    private val turnNotificationCallbacks: TurnNotificationCallbacks?,
    private val executionReconfigureHooks: ExecutionReconfigureHooks,
    private val isSubagent: Boolean,
    private val timeSource: TimeSource,
    private val wakeupConditionalStart: Boolean = false,
    private val verifyBeforeStart: suspend () -> Unit,
) : AgentRuntime {
    private val invocationId = Uuid.random().toString()
    private val agentId: AgentId = checkNotNull(storage.agentId) { "Turn composition requires an Agent ID." }

    private val fixedTools by lazy { storage.fixedTools(dependencies, invocationId) }
    private val spawnTerminalClient: SpawnTerminalClient get() = fixedTools.spawnTerminalClient

    private val baseContextSources = dependencies.contextSources.copy(
        customSources = dependencies.contextSources.customSources.toList(),
    )
    private val customContextRoots = dependencies.customContextRoots.toList()
    private val contextSourceSnapshotKey = ContextSourceSnapshotKey(baseContextSources, customContextRoots)

    private val prefixResolver = AgentContextPrefixResolver(
        contextSources = baseContextSources,
        cwdEnvironmentName = dependencies.cwdEnvironmentName,
        agentPathProvider = dependencies.loadAgentPath,
        remoteContextProvider = dependencies.remoteContextProvider,
        availableShellsProvider = dependencies.availableShellsProvider,
    )

    private val prefixSource: AgentContextPrefixSource =
        AgentContextPrefixSource { settings, includeWorkspaceDocs ->
            prefixResolver.resolve(settings, agentId, includeWorkspaceDocs)
        }

    override suspend fun drainControls(onLeaseAcquired: () -> Unit): Unit = supervisorScope {
        val ownerDispatcher = currentCoroutineContext()[ContinuationInterceptor] ?: EmptyCoroutineContext
        val leaseId = TurnLeaseId(Uuid.random().toString())
        var leaseAcquiredMark: TimeMark? = null
        val verifyAndMark: suspend () -> Unit = {
            verifyBeforeStart()
            leaseAcquiredMark = timeSource.markNow()
        }
        val lease = if (wakeupConditionalStart) {
            store.startTurnForWakeup(agentId, leaseId, verifyAndMark) ?: return@supervisorScope
        } else {
            store.startTurn(agentId, leaseId, verifyAndMark)
        }
        val initialLeaseMark = checkNotNull(leaseAcquiredMark) {
            "TurnStore.startTurn must invoke verifyBeforeStart before acquiring a lease."
        }
        val machine = AgentStateMachine(leaseId, lease, onLeaseAcquired)
        val inherited = machine.settling {
            recoveryOperation { store.getTurnState(agentId) } as? TurnState.Active
        }?.takeIf { it.leaseId == leaseId } ?: throw TurnOwnershipLost()
        val authority = AcpTurn(agentId, leaseId)
        if (inherited.phase is TurnPhase.Cancelling) return@supervisorScope withContext(authority) { machine.advance(inherited) }
        val release = machine.release
        val worker = async(authority, start = CoroutineStart.LAZY) { machine.advance(inherited) }
        val controlsObserver = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                machine.controls.observe()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                worker.cancel(CancellationException("Control subscription failed.", e))
            }
        }
        val leaseObserver = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                store.subscribeTurnState(agentId).collect { active ->
                    if (release.finishResult == null) when {
                        active !is TurnState.Active || active.leaseId != leaseId -> worker.cancel(TurnOwnershipLost())
                        active.phase is TurnPhase.Cancelling -> worker.cancel(TurnStopRequested())
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                worker.cancel(CancellationException("Turn subscription failed.", e))
            }
        }
        val heartbeats = launch(Dispatchers.IO) {
            supervisorScope {
                var currentLease = lease
                var leaseMark = initialLeaseMark
                var pendingAck: Deferred<Unit>? = null
                try {
                    while (true) {
                        val interval = (currentLease.ttlMs / 3L).coerceAtLeast(1L)
                        val waitMs = (interval - leaseMark.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)).coerceAtLeast(0L)
                        if (waitMs > 0L) delay(waitMs) else currentCoroutineContext().ensureActive()
                        if (worker.isCompleted) break
                        val pendingFinish = release.finishResult
                        if (pendingFinish != null && pendingFinish.isCompleted && pendingFinish.await()) break
                        val lateMs = (leaseMark.elapsedNow().inWholeMilliseconds - interval).coerceAtLeast(0L)
                        val attempt = timeSource.markNow()
                        val refreshed = try {
                            store.heartbeatTurn(agentId, leaseId)
                        } catch (e: Exception) {
                            val callMs = attempt.elapsedNow().inWholeMilliseconds.coerceAtLeast(0L)
                            if (e is CancellationException) currentCoroutineContext().ensureActive()
                            if (release.finishResult?.await() == true) break
                            when (e) {
                                is TurnInvalidException -> {
                                    worker.cancel(TurnOwnershipLost(lateMs = lateMs, callMs = callMs).apply { initCause(e) })
                                    break
                                }
                                else -> {
                                    worker.cancel(CancellationException("Turn heartbeat failed. (lateMs=$lateMs callMs=$callMs)", e))
                                    break
                                }
                            }
                        }
                        currentLease = refreshed
                        leaseMark = attempt
                        if (pendingFinish != null && pendingFinish.await()) break
                        val latestFinish = release.finishResult
                        if (worker.isCompleted || (latestFinish != null && latestFinish.isCompleted && latestFinish.await())) break
                        pendingAck?.let { previous ->
                            try {
                                previous.await()
                            } catch (e: Exception) {
                                if (e is CancellationException) currentCoroutineContext().ensureActive()
                                if (release.finishResult?.await() == true) break
                                worker.cancel(CancellationException("Turn heartbeat failed.", e))
                                break
                            }
                        }
                        pendingAck = async(ownerDispatcher) { }
                    }
                } finally {
                    pendingAck?.cancel()
                }
            }
        }
        var outcome = TurnExecutionObservation.Outcome.Failure
        var failure: Throwable? = null
        try {
            worker.await()
            outcome = if (release.parked) TurnExecutionObservation.Outcome.Parked else TurnExecutionObservation.Outcome.Success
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
                logger.warn(e) { "Turn $leaseId for agent $agentId ended: ${e.failureMessage()}" }
                currentCoroutineContext()[TurnReportedFailures]?.markReported(e)
            }
            throw e
        } finally {
            withContext(NonCancellable + authority) {
                try {
                    worker.cancelAndJoin()
                    controlsObserver.cancelAndJoin()
                    leaseObserver.cancelAndJoin()
                    heartbeats.cancelAndJoin()
                    if (!release.released) machine.advance(failure)
                } catch (cleanup: Throwable) {
                    val primary = failure ?: throw cleanup
                    if (primary !== cleanup) {
                        primary.addSuppressed(cleanup)
                        if (cleanup !is CancellationException || cleanup.cause != null) {
                            logger.warn(cleanup) { "Turn $leaseId cleanup for agent $agentId failed." }
                        }
                    }
                } finally {
                    if (!release.completedNotified && !release.silentIdleExit) {
                        notifyTurnTerminatedBestEffort(leaseId)
                    }
                    machine.observation?.finish(outcome, machine.ranTurn)
                }
            }
        }
    }

    private inner class AgentStateMachine(
        private val leaseId: TurnLeaseId,
        private val lease: TurnLease,
        private val onLeaseAcquired: () -> Unit,
    ) {
        val controls = ControlsMirror(store, agentId, leaseId)
        val release = TurnRelease()
        var observation: TurnExecutionObservation? = null
            private set
        var ranTurn = false
            private set
        private val admission = dependencies.llm.admission
        private lateinit var host: TurnOwner
        private lateinit var llm: LlmTurn
        private var isolatedControls = false

        suspend fun <T> settling(work: suspend (suspend () -> Unit) -> T): T =
            withRecoveryLease(lease, timeSource, { store.heartbeatTurn(agentId, leaseId) }, work)

        private suspend fun owner(frontier: MainTrackFrontier) = TurnOwner(
            storage, store, agentId, leaseId, frontier, currentCoroutineContext().job, controls,
            dependencies.clock, turnStreamSink, turnNotificationCallbacks,
            isSubagent = isSubagent, admission = admission,
            timeSource = timeSource, leaseTtlMs = lease.ttlMs,
        )

        private suspend fun parkedAt(
            frontier: MainTrackFrontier,
            state: AgentState,
            stateCommitIndex: Long? = null,
            pausedThrough: Long? = null,
        ): Boolean {
            if (state is AgentState.ToolPending ||
                (state == AgentState.Resuming && !isResumePausedAt(stateCommitIndex, pausedThrough)) ||
                state is AgentState.AwaitPending && state.hasImmediateOutcome
            ) return false
            val stop = storage.currentTurnStop()
            return stop.turnClock == frontier.turnClock && stop.lastStopped == frontier.turnClock
        }

        private fun nextTurnClock(previous: TurnClock): TurnClock {
            check(previous.value < Long.MAX_VALUE) { "Agent $agentId turn clock is exhausted." }
            return TurnClock(previous.value + 1L)
        }

        private suspend fun issueTurn(previous: TurnClock, proposal: TurnState.Active) =
            storage.beginTurn(expectedTurnClock = previous) {
                // PG's short row-locked callback must not outlive the Redis request budget.
                val live = runBlocking { withTimeout(2_000) { store.getTurnState(agentId) } } as? TurnState.Active
                if (live?.leaseId != leaseId || live.turnClock != proposal.turnClock ||
                    proposal.phase is TurnPhase.Cancelling && live != proposal
                ) throw TurnOwnershipLost()
            }

        private suspend fun settleInherited(inherited: TurnState.Active, reason: TurnStopReason) {
            val current = recoveryOperation { storage.currentMainTrackFrontier() }
            val previous = current.turnClock
            val proposed = inherited.turnClock
            var turn = inherited
            var frontier = current
            if (proposed != previous) {
                if (reason != TurnStopReason.Cancelled || inherited.workBoundary != null ||
                    proposed != null && (previous.value == Long.MAX_VALUE || proposed != nextTurnClock(previous))
                ) return
                val position = recoveryOperation { storage.getStateAndPendingAt(current.revertClock, current.mainTrackIndex) }
                if (position.state != AgentState.Resuming) return
                val settings = recoveryOperation { storage.getSettingsAtOrNull(current.mainTrackIndex) }
                if (settings != null) {
                    val continuation = recoveryOperation { storage.continuationAt(current, settings, position.stateCommit) }
                    if (continuation.shouldPark(null)) return
                }

                // Reserve the cancellation clock before issuance so a takeover can reconcile either outcome.
                if (proposed == null) {
                    turn = inherited.copy(turnClock = recoveryOperation { nextTurnClock(previous) })
                    if (!recoveryOperation { store.transitionTurnState(agentId, inherited, turn) }) throw TurnOwnershipLost()
                }
                frontier = recoveryOperation { issueTurn(previous, turn).second }
            }
            settleCancellation(owner(frontier), turn, reason, handoff = true)
            release.boundTurnClock = frontier.turnClock
        }

        suspend fun advance(inherited: TurnState.Active) {
            val cancellation = inherited.phase as? TurnPhase.Cancelling
            if (cancellation != null) {
                withContext(NonCancellable) {
                    settling { settleInherited(inherited, cancellation.reason) }
                    store.releaseAndWake(agentId, leaseId, stopSettled = true)
                    closePgTurnBestEffort(release.boundTurnClock, leaseId)
                }
                onLeaseAcquired()
                return
            }
            // Drain notes, corrupted entries and stale listener/timeout wakeups before beginTurn
            // resets Completed. Deferred terminal notes alone can park without advancing turn_clock.
            var fastPathHandled = false
            var initial = TurnState.Active(leaseId)
            var parkedOrigin: MainTrackFrontier? = null
            var checkingWakeupEntry = wakeupConditionalStart
            while (true) {
                val live = store.getTurnState(agentId) as? TurnState.Active
                if (live?.leaseId != leaseId) throw TurnOwnershipLost()
                if (live.phase is TurnPhase.Cancelling) throw TurnStopRequested()
                val preFrontier = recoveryOperation { storage.currentMainTrackFrontier() }
                val prePosition = recoveryOperation {
                    storage.getStateAndPendingAt(preFrontier.revertClock, preFrontier.mainTrackIndex)
                }
                val preSettings = if (preFrontier.mainTrackIndex > 0L) {
                    recoveryOperation { storage.getSettingsAtOrNull(preFrontier.mainTrackIndex) }
                } else null
                val prePaused = isResumePausedAt(prePosition.stateCommit?.commitIndex, preSettings?.pausedThrough)
                val snapshot = recoveryOperation { controls.refresh() }
                if (checkingWakeupEntry) {
                    if (snapshot.entries.isEmpty() &&
                        !prePosition.state.wakesWithoutControls(prePosition.stateCommit?.commitIndex, preSettings?.pausedThrough)
                    ) {
                        val finished = finishIdle(snapshot.version) {
                            release.parked = prePosition.state is AgentState.AwaitPending ||
                                prePosition.state is AgentState.Completed.Failure || prePaused
                            release.silentIdleExit = true
                        }
                        if (finished) {
                            onLeaseAcquired()
                            return
                        }
                        continue
                    }
                    checkingWakeupEntry = false
                }
                val canSilentPark = prePosition.state.canPark || prePosition.state == AgentState.Empty ||
                    (prePosition.state.canRequestLlm && prePaused)
                val selected = selectRunnable(prePosition.state, prePosition.pending, snapshot, preFrontier.revertClock)
                val candidate = (selected?.entry as? QueuedControlEntry.Valid)?.control
                val checkingIsolation = candidate is TurnControl.ReconfigureExecution || candidate is TurnControl.Compact ||
                    (candidate is TurnControl.ProgressNote || selected?.entry is QueuedControlEntry.Corrupted) &&
                    snapshot.commands.any { it is TurnControl.ReconfigureExecution || it is TurnControl.Compact }
                val draining = initial.geminiDrainFrontier == preFrontier
                val parked = (checkingIsolation || draining) &&
                    parkedAt(preFrontier, prePosition.state, prePosition.stateCommit?.commitIndex, preSettings?.pausedThrough)
                parkedOrigin = preFrontier.takeIf { parked }
                if (!canSilentPark && !parked) break
                if (selected == null) {
                    val cancelled = (prePosition.state as? AgentState.Completed.Failure)?.cancelled == true
                    if (!fastPathHandled && snapshot.entries.isEmpty() && !cancelled) break
                    val finished = finishIdle(snapshot.version) {
                        release.parked = prePosition.state is AgentState.AwaitPending ||
                            prePosition.state is AgentState.Completed.Failure || prePaused
                        release.silentIdleExit = true
                    }
                    if (finished) {
                        onLeaseAcquired()
                        return
                    }
                    continue
                }
                val entry = selected.entry
                when (entry) {
                    is QueuedControlEntry.Corrupted -> {
                        if (controls.isolateCorrupted(entry, snapshot.version, selected.index)) fastPathHandled = true
                        continue
                    }
                    is QueuedControlEntry.Valid -> {
                        when (val command = entry.control) {
                            is TurnControl.ReconfigureExecution -> {
                                if (!parked ||
                                    command.targetRevertClock != null && command.targetRevertClock != preFrontier.revertClock
                                ) break
                                val existing = recoveryOperation {
                                    storage.reconfigureReceipt(command, preFrontier.revertClock)
                                }
                                if (existing != null) {
                                    if (existing.outcome == ReconfigureReceiptOutcome.Malformed) {
                                        throw malformedReconfigureException(command, existing)
                                    }
                                    if (existing.outcome == ReconfigureReceiptOutcome.Conflict) break
                                    val existingDecision = existing.decision
                                    if (existing.change != null ||
                                        existingDecision == null ||
                                        !existingDecision.matchesCommand(agentId, preFrontier.revertClock, command) ||
                                        existingDecision.status == SwitchDecisionStatus.Applied
                                    ) break
                                    if (!draining) {
                                        val marked = initial.copy(geminiDrainFrontier = preFrontier)
                                        if (!store.transitionTurnState(agentId, initial, marked)) {
                                            val current = store.getTurnState(agentId) as? TurnState.Active
                                            if (current?.leaseId == leaseId && current.phase is TurnPhase.Cancelling) {
                                                throw TurnStopRequested()
                                            }
                                            throw TurnOwnershipLost(leaseId)
                                        }
                                        initial = marked
                                    }
                                    val verified = store.getTurnState(agentId) as? TurnState.Active
                                    if (verified?.leaseId != leaseId) throw TurnOwnershipLost(leaseId)
                                    if (verified.phase is TurnPhase.Cancelling) throw TurnStopRequested()
                                    republishRecoveredHead()
                                    val ackOutcome = ackSwitchDecisionReceipt(
                                        entry, snapshot.version, command, preFrontier.revertClock, existing,
                                    )
                                    if (existingDecision.status == SwitchDecisionStatus.Rejected &&
                                        ackOutcome == ExactAckOutcome.ConfirmedRemoved
                                    ) {
                                        val safeCode = safeSwitchRejectionCode(existingDecision.rejectionCode)
                                        publishRejectionBestEffort(command, safeCode, safeCode)
                                    }
                                    fastPathHandled = true
                                    continue
                                }
                                if (preFrontier.mainTrackIndex == 0L) break
                                val settingsRow = recoveryOperation {
                                    storage.getLastCommitsIn(
                                        1L..preFrontier.mainTrackIndex,
                                        setOf(CommitType.SnapshotLlmSettings),
                                        1,
                                        preFrontier.revertClock,
                                    ).lastOrNull()
                                }
                                val previous = settingsRow?.commit as? KodexAgentSettings ?: break
                                val settingsIndex = settingsRow.commitIndex
                                if (!admission.canDrain(previous, command.intent)) break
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
                                val rejection = try {
                                    val target = admission.resolve(previous, command.intent)
                                    try {
                                        if (!target.unchanged) break
                                        val needsPauseOrResume = when (command.resume) {
                                            true -> prePosition.state is AgentState.Completed ||
                                                prePosition.state is AgentState.AwaitPending ||
                                                previous.pausedThrough != null
                                            false -> prePosition.state.canRequestLlm && !prePaused
                                            null -> false
                                        }
                                        if (needsPauseOrResume) break
                                    } finally {
                                        target.releaseGuard?.invoke()
                                    }
                                    null
                                } catch (rejected: RejectedControl) {
                                    if (rejected.code == SwitchLlmRejection.FrontierChanged.name) continue
                                    if (!rejected.unavailable) break
                                    rejected
                                }
                                if (storage.currentMainTrackFrontier() != preFrontier) continue
                                val verified = store.getTurnState(agentId) as? TurnState.Active
                                if (verified?.leaseId != leaseId) throw TurnOwnershipLost(leaseId)
                                if (verified.phase is TurnPhase.Cancelling) throw TurnStopRequested()
                                val decision = if (rejection != null) {
                                    SwitchDecision(
                                        agentId = agentId,
                                        revertClock = preFrontier.revertClock,
                                        commandId = command.commandId,
                                        identity = command.switchIdentity(),
                                        settingsIndex = settingsIndex,
                                        status = SwitchDecisionStatus.Rejected,
                                        rejectionCode = safeSwitchRejectionCode(rejection.code),
                                    )
                                } else {
                                    SwitchDecision(
                                        agentId = agentId,
                                        revertClock = preFrontier.revertClock,
                                        commandId = command.commandId,
                                        identity = command.switchIdentity(),
                                        settingsIndex = settingsIndex,
                                        status = SwitchDecisionStatus.Unchanged,
                                    )
                                }
                                val persisted = persistPreTurnSwitchDecision(preFrontier, command, decision) ?: continue
                                val ackOutcome = ackSwitchDecisionReceipt(
                                    entry, snapshot.version, command, preFrontier.revertClock, persisted,
                                )
                                if (decision.status == SwitchDecisionStatus.Rejected &&
                                    ackOutcome == ExactAckOutcome.ConfirmedRemoved
                                ) {
                                    val safeCode = checkNotNull(decision.rejectionCode)
                                    publishRejectionBestEffort(command, safeCode, safeCode)
                                }
                                fastPathHandled = true
                                continue
                            }
                            is TurnControl.ProgressNote -> {
                                if (command.targetRevertClock != preFrontier.revertClock) {
                                    controls.ackExact(entry, snapshot.version, refreshOnSuccess = false) {}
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
                                controls.ackExact(entry, snapshot.version, refreshOnSuccess = false) {}
                                fastPathHandled = true
                                continue
                            }
                            is TurnControl.Steer -> {
                                val validRevertClock = command.targetRevertClock == null || command.targetRevertClock == preFrontier.revertClock
                                // beginTurn would clear the completion even when only its delivery ACK is missing.
                                if (validRevertClock && prePosition.state is AgentState.Completed.Failure &&
                                    recoverSource(entry, snapshot.version, preFrontier.revertClock, command.sourceId(entry))
                                ) {
                                    fastPathHandled = true
                                    continue
                                }
                                val observedEventId = if (validRevertClock) command.pureListenerObservedEventIdOrNull(agentId) else null
                                if (observedEventId == null || prePosition.pending.hasActiveBuiltinAwaitFor(observedEventId)) break
                            }
                            is TurnControl.Resume -> {
                                if (prePosition.state !is AgentState.Completed ||
                                    command.targetRevertClock != null && command.targetRevertClock != preFrontier.revertClock
                                ) break
                                val source = command.sourceId(entry) ?: break
                                if (!recoverSource(entry, snapshot.version, preFrontier.revertClock, source)) break
                                fastPathHandled = true
                                continue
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
            val proposed = nextTurnClock(previous)
            val boundClock = TurnState.Active(leaseId, turnClock = proposed)
            if (!store.transitionTurnState(agentId, initial, boundClock)) {
                val live = store.getTurnState(agentId) as? TurnState.Active
                if (live?.leaseId == leaseId && live.phase is TurnPhase.Cancelling) throw TurnStopRequested()
                throw TurnOwnershipLost()
            }
            val preBeginHead = if (storage !is DynamicEventAgentStorage) storage.currentHead() else null
            val (beginHead, frontier) = issueTurn(previous, boundClock)
            release.boundTurnClock = frontier.turnClock
            val withBoundary = boundClock.copy(
                workBoundary = TurnWorkBoundary(
                    revertClock = frontier.revertClock,
                    mainTrackIndex = frontier.mainTrackIndex,
                ),
            )
            if (!recoveryOperation { store.transitionTurnState(agentId, boundClock, withBoundary) }) {
                val live = recoveryOperation { store.getTurnState(agentId) } as? TurnState.Active
                if (live?.leaseId == leaseId && live.phase is TurnPhase.Cancelling) throw TurnStopRequested()
                throw TurnOwnershipLost()
            }
            if (preBeginHead != null && beginHead != preBeginHead) {
                republishRecoveredHead()
            }
            release.boundInitialFrontier = frontier
            onLeaseAcquired()
            recoveryOperation { controls.refresh() }
            host = owner(frontier)
            isolatedControls = parkedOrigin?.copy(turnClock = proposed) == frontier
            observation = currentCoroutineContext()[TurnExecutionObserver]?.start?.invoke(agentId, leaseId.value)
            llm = dependencies.llm.openTurn(agentId, fixedTools.specs, host, host, host)
            try {
                withContext(observation ?: EmptyCoroutineContext) { advanceBoundTurn() }
            } finally {
                try {
                    withContext(NonCancellable) { llm.close() }
                } catch (closeFailure: Throwable) {
                    logger.warn(closeFailure) { "Failed to close Turn LLM session for agent $agentId lease $leaseId." }
                }
            }
        }

        // Called after the worker and subscriptions have stopped. Only settlement writes remain.
        suspend fun advance(failure: Throwable?) = settling<Unit> { stopRenewal ->
            val live = recoveryOperation { store.getTurnState(agentId) } as? TurnState.Active
            if (live?.leaseId == leaseId) {
                val cancelling = live.phase as? TurnPhase.Cancelling
                val retain = failure is InvalidTerminalHistory ||
                    cancelling == null && failure is RecoverableTurnInterruptionException
                if (retain && cancelling == null && (!recoverInterruptedTurns || failure is InvalidTerminalHistory)) {
                    if (live.turnClock != null && release.boundTurnClock == null) {
                        try {
                            val clock = storage.currentMainTrackFrontier().turnClock
                            if (clock == live.turnClock) release.boundTurnClock = clock
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (readFailure: Exception) {
                            logger.warn(readFailure) { "Could not confirm issued clock for agent $agentId lease $leaseId." }
                        }
                    }
                    stopRenewal()
                    store.releaseAndWake(agentId, leaseId)
                    release.released = true
                    closePgTurnBestEffort(release.boundTurnClock, leaseId)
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
                                    settleCancellation(owner(frontier), live, cancelling.reason)
                                    release.boundTurnClock = frontier.turnClock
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
                                        closePgTurnBestEffort(release.boundTurnClock, leaseId)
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
                            if (live.turnClock == frontier.turnClock) release.boundTurnClock = frontier.turnClock
                            if (terminalFailure != null) {
                                if (live.turnClock != frontier.turnClock) throw TurnOwnershipLost()
                                val position = recoveryOperation {
                                    storage.getStateAndPendingAt(frontier.revertClock, frontier.mainTrackIndex)
                                }
                                val stateAtEnd = position.state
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
                                                storage.continuationAt(frontier, settings, position.stateCommit)
                                                    .parkedSince(initialFrontier.mainTrackIndex)
                                            } == true
                                    } == true
                                if (alreadyCommittedTerminal || handoverParked) {
                                    turnCommittedTerminal = true
                                    if (handoverParked) {
                                        release.parked = true
                                        logger.warn(terminalFailure) {
                                            "Turn $leaseId for agent $agentId already handed over to an active question " +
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
                                    failActiveTurn(
                                        owner(frontier), leaseId.value, "turn", "EXECUTION_FAILED",
                                        terminalFailure.failureMessage(), cleanup = true,
                                    )
                                    settledOwnError = true
                                }
                            } else {
                                val stateAtEnd = recoveryOperation { storage.getStateAt(frontier.revertClock, frontier.mainTrackIndex) }
                                endState = stateAtEnd
                                if (stateAtEnd is AgentState.ToolPending) {
                                    // Use the lease's clock, not a newer clock observed in storage.
                                    if (live.turnClock != frontier.turnClock) throw TurnOwnershipLost()
                                    settleInterruptedTools(owner(frontier), cleanup = true)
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
                                    preserveSealedStream = false,
                                )
                                release.released = true
                                closePgTurnBestEffort(release.boundTurnClock, leaseId)
                                if (releasePhase == TurnReleasePhase.Active &&
                                    (failure == null || turnCommittedTerminal) &&
                                    pendingCleanupFailure == null &&
                                    !release.parked &&
                                    endState is AgentState.Completed.Success
                                ) {
                                    release.completedNotified = true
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
                                            val cancelledTurn = store.getTurnState(agentId) as? TurnState.Active
                                            if (cancelledTurn?.leaseId != leaseId || cancelledTurn.turnClock != boundClock) {
                                                throw TurnOwnershipLost()
                                            }
                                            val requested = cancelledTurn.phase as? TurnPhase.Cancelling
                                                ?: throw TurnOwnershipLost()
                                            settleCancellation(owner(frontier), cancelledTurn, requested.reason)
                                            release.boundTurnClock = frontier.turnClock
                                        }
                                        store.releaseAndWake(agentId, leaseId, stopSettled = true)
                                        release.released = true
                                        closePgTurnBestEffort(release.boundTurnClock, leaseId)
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
                } else {
                    revokeSealedStreamBestEffort(leaseId)
                }
            }
        }

        private val workspace by lazy { dependencies.workspaceMount?.let { TurnWorkspace(host, it, timeSource) } }
        private val prefixCache = TurnContextPrefixSource(prefixSource)
        private val turnPrefix by lazy { projection(waitForConnection = false) }

        // Manual compaction, switch preparation, and ACP remote context use fresh owner observations without waiting.
        // Built-in sampling wraps this source in a separate, lazy request-local snapshot, even on degradation.
        private fun projection(waitForConnection: Boolean): AgentContextPrefixSource {
            if (workspace == null && dependencies.remoteContextProvider == null && customContextRoots.isEmpty()) {
                return prefixCache
            }
            return object : AgentContextPrefixSource {
                override val hasRemoteWorkspace: Boolean get() = true

                override suspend fun resolve(
                    settings: KodexAgentSettings,
                    includeWorkspaceDocs: Boolean,
                ): AgentContextPrefix {
                    if (!includeWorkspaceDocs) return prefixCache.resolve(settings, false)
                    // Standalone scanners supply no generation, so cannot establish lease-wide reuse.
                    val remote = workspace ?: return prefixSource.resolve(settings)
                    val targets = groupContextTargets(settings.cwd.environmentId, customContextRoots)
                    val participatingEnvIds = buildList(1 + targets.remoteGroups.size) {
                        add(settings.cwd.environmentId)
                        for ((envId, _) in targets.remoteGroups) add(envId)
                    }
                    val mount = remote.mount()
                    val initialOwners = mount?.let { lookupOwners(it, remote, participatingEnvIds) }
                    val initialGenerations = initialOwners?.allOnlineGenerationsOrNull(participatingEnvIds)
                    val initialDisplayNames = initialOwners?.allOnlineDisplayNamesOrNull(participatingEnvIds)
                    return prefixCache.resolveWorkspace(
                        settings = settings,
                        mount = mount,
                        generations = initialGenerations,
                        sourceKey = contextSourceSnapshotKey,
                        displayNames = initialDisplayNames,
                    ) {
                        if (mount == null) {
                            return@resolveWorkspace TurnContextPrefixSource.WorkspaceProjection(
                                prefixResolver.resolve(settings, agentId, includeWorkspaceDocs = false),
                                generations = null,
                            )
                        }
                        val owners = checkNotNull(initialOwners)
                        val expected = host.currentFrontier()
                        suspend fun checkAccess() {
                            currentCoroutineContext().ensureActive()
                            if (host.currentFrontier() != expected) {
                                throw RecoverableTurnInterruptionException("Workspace projection lost its execution frontier.")
                            }
                            remote.checkMount(mount)
                        }
                        var workspaceSucceeded = false
                        var allTargetsSucceeded = true
                        var scanTruncated = false
                        var mergeIncomplete = false
                        var mergedDocs: List<RemoteContextDocument> = emptyList()
                        val scannedGenerations = LinkedHashMap<String, Long>(participatingEnvIds.size)
                        val scannedDisplayNames = LinkedHashMap<String, String?>(participatingEnvIds.size)
                        val resolved = try {
                            prefixResolver.resolve(settings, agentId) scan@{ baseSources ->
                                checkAccess()
                                val workspaceEnvId = settings.cwd.environmentId
                                val localRoots = targets.workspaceCustomRoots
                                val workspaceSources = if (customContextRoots.isNotEmpty() || baseSources.customSources.isEmpty()) {
                                    baseSources.copy(customSources = localRoots.map { AgentContextCustomSource(it.root.path) })
                                } else {
                                    baseSources
                                }
                                val localIndices = if (customContextRoots.isNotEmpty()) {
                                    localRoots.map { it.globalIndex }
                                } else {
                                    workspaceSources.customSources.indices.toList()
                                }
                                val workspaceResult = scanOneContextTarget(
                                    mount = mount,
                                    remote = remote,
                                    envId = workspaceEnvId,
                                    initialOwner = owners[workspaceEnvId],
                                    lookupFresh = false,
                                    waitForConnection = waitForConnection,
                                    checkAccess = ::checkAccess,
                                ) { owner, generation ->
                                    mount.scan(
                                        agentId = agentId,
                                        cwd = settings.cwd,
                                        sources = workspaceSources,
                                        expectedGeneration = generation,
                                        customRootIndices = localIndices,
                                        environmentName = owner.displayName,
                                    )
                                }
                                if (workspaceResult != null) {
                                    val (usedOwner, scan) = workspaceResult
                                    val docs = checkNotNull(scan.documents)
                                    val usedGeneration = checkNotNull(usedOwner.generation)
                                    workspaceSucceeded = true
                                    if (scan.truncated) {
                                        scanTruncated = true
                                        logger.warn {
                                            "Context scan was truncated for agent $agentId on workspace environment; keeping projection request-local."
                                        }
                                    }
                                    val nextMerged = mergeContextDocuments(mergedDocs, docs)
                                    if (nextMerged.size < mergedDocs.size + docs.size) {
                                        mergeIncomplete = true
                                        logger.warn {
                                            "Context merge dropped tail entries for agent $agentId after scanning workspace environment."
                                        }
                                    }
                                    mergedDocs = nextMerged
                                    scannedGenerations[workspaceEnvId] = usedGeneration
                                    scannedDisplayNames[workspaceEnvId] = usedOwner.displayName
                                } else {
                                    allTargetsSucceeded = false
                                }

                                for ((envId, group) in targets.remoteGroups) {
                                    val customSources = group.map { AgentContextCustomSource(it.root.path) }
                                    val customIndices = group.map { it.globalIndex }
                                    val remoteResult = scanOneContextTarget(
                                        mount = mount,
                                        remote = remote,
                                        envId = envId,
                                        initialOwner = owners[envId],
                                        lookupFresh = true,
                                        waitForConnection = waitForConnection,
                                        checkAccess = ::checkAccess,
                                    ) { owner, generation ->
                                        mount.scanCustomRoots(
                                            agentId = agentId,
                                            environmentId = envId,
                                            customSources = customSources,
                                            customRootIndices = customIndices,
                                            expectedGeneration = generation,
                                            environmentName = owner.displayName,
                                        )
                                    }
                                    if (remoteResult != null) {
                                        val (usedOwner, scan) = remoteResult
                                        val docs = checkNotNull(scan.documents)
                                        val usedGeneration = checkNotNull(usedOwner.generation)
                                        if (scan.truncated) {
                                            scanTruncated = true
                                            logger.warn {
                                                "Context scan was truncated for agent $agentId on remote custom root environment; keeping projection request-local."
                                            }
                                        }
                                        val nextMerged = mergeContextDocuments(mergedDocs, docs)
                                        if (nextMerged.size < mergedDocs.size + docs.size) {
                                            mergeIncomplete = true
                                            logger.warn {
                                                "Context merge dropped tail entries for agent $agentId after scanning remote custom roots."
                                            }
                                        }
                                        mergedDocs = nextMerged
                                        scannedGenerations[envId] = usedGeneration
                                        scannedDisplayNames[envId] = usedOwner.displayName
                                    } else {
                                        allTargetsSucceeded = false
                                    }
                                }

                                if (!workspaceSucceeded && mergedDocs.isEmpty()) null else mergedDocs
                            }
                        } catch (failure: IllegalStateException) {
                            failure.propagateRecoveryFence()
                            (failure.cause as? Exception)?.propagateRecoveryFence()
                            throw failure
                        }
                        checkAccess()
                        // Verify after shell discovery. A complete empty scan is reusable; an offline,
                        // truncated scan or merge, rename, or generation change keeps this snapshot request-local.
                        val stable = allTargetsSucceeded && !scanTruncated && !mergeIncomplete && verifyStableOwners(
                            mount = mount,
                            remote = remote,
                            participatingEnvIds = participatingEnvIds,
                            scannedGenerations = scannedGenerations,
                            scannedDisplayNames = scannedDisplayNames,
                        )
                        TurnContextPrefixSource.WorkspaceProjection(
                            prefix = resolved,
                            generations = if (stable) scannedGenerations.toMap() else null,
                            displayNames = if (stable) scannedDisplayNames.toMap() else null,
                        )
                    }
                }

                override suspend fun resolveAcpRemote(settings: KodexAgentSettings): AcpRemoteSnapshot {
                    val targets = groupContextTargets(settings.cwd.environmentId, customContextRoots)
                    if (targets.remoteGroups.isEmpty()) {
                        return AcpRemoteSnapshot(complete = true)
                    }
                    val remote = workspace ?: return AcpRemoteSnapshot(complete = false)
                    val remoteEnvIds = targets.remoteGroups.map { it.first }
                    val mount = remote.mount() ?: return AcpRemoteSnapshot(complete = false)
                    val initialOwners = lookupOwners(mount, remote, remoteEnvIds)
                    val initialGenerations = initialOwners.allOnlineGenerationsOrNull(remoteEnvIds)
                    val initialDisplayNames = initialOwners.allOnlineDisplayNamesOrNull(remoteEnvIds)
                    return prefixCache.resolveAcpRemoteWorkspace(
                        settings = settings,
                        mount = mount,
                        generations = initialGenerations,
                        sourceKey = contextSourceSnapshotKey,
                        displayNames = initialDisplayNames,
                    ) {
                        val expected = host.currentFrontier()
                        suspend fun checkAccess() {
                            currentCoroutineContext().ensureActive()
                            if (host.currentFrontier() != expected) {
                                throw RecoverableTurnInterruptionException("ACP remote context projection lost its execution frontier.")
                            }
                            remote.checkMount(mount)
                        }
                        var complete = true
                        var mergedDocs: List<RemoteContextDocument> = emptyList()
                        val scannedGenerations = LinkedHashMap<String, Long>(remoteEnvIds.size)
                        val scannedDisplayNames = LinkedHashMap<String, String?>(remoteEnvIds.size)
                        for ((index, entry) in targets.remoteGroups.withIndex()) {
                            val (envId, group) = entry
                            val customSources = group.map { AgentContextCustomSource(it.root.path) }
                            val customIndices = group.map { it.globalIndex }
                            val remoteResult = scanOneContextTarget(
                                mount = mount,
                                remote = remote,
                                envId = envId,
                                initialOwner = initialOwners[envId],
                                lookupFresh = index > 0,
                                // ENV-R2: ACP remote custom-root reads never wait or retry.
                                waitForConnection = false,
                                checkAccess = ::checkAccess,
                            ) { owner, generation ->
                                mount.scanCustomRoots(
                                    agentId = agentId,
                                    environmentId = envId,
                                    customSources = customSources,
                                    customRootIndices = customIndices,
                                    expectedGeneration = generation,
                                    environmentName = owner.displayName,
                                )
                            }
                            if (remoteResult != null) {
                                val (usedOwner, scan) = remoteResult
                                val docs = checkNotNull(scan.documents)
                                val usedGeneration = checkNotNull(usedOwner.generation)
                                if (scan.truncated) complete = false
                                val nextMerged = mergeContextDocuments(mergedDocs, docs)
                                if (nextMerged.size < mergedDocs.size + docs.size) {
                                    complete = false
                                    logger.warn {
                                        "ACP remote context merge dropped tail entries for agent $agentId."
                                    }
                                }
                                mergedDocs = nextMerged
                                scannedGenerations[envId] = usedGeneration
                                scannedDisplayNames[envId] = usedOwner.displayName
                            } else {
                                complete = false
                            }
                        }
                        checkAccess()
                        val stable = complete && verifyStableOwners(
                            mount = mount,
                            remote = remote,
                            participatingEnvIds = remoteEnvIds,
                            scannedGenerations = scannedGenerations,
                            scannedDisplayNames = scannedDisplayNames,
                        )
                        TurnContextPrefixSource.AcpRemoteProjection(
                            snapshot = buildAcpRemoteSnapshot(
                                documents = mergedDocs,
                                complete = complete,
                            ),
                            generations = if (stable) scannedGenerations.toMap() else null,
                            displayNames = if (stable) scannedDisplayNames.toMap() else null,
                        )
                    }
                }
            }
        }

        private fun toolBatch(batch: LocalToolBatch, origin: MainTrackFrontier): KodexToolRuntime =
            KodexToolRuntime(
                host = host,
                tools = fixedTools.tools,
                spawnTerminalClient = spawnTerminalClient,
                clock = dependencies.clock,
                logger = logger,
                completeToolCall = batch::completeToolCall,
                originalBatch = batch.originalBatch,
                bindPendingSpawnTerminal = { frontier, pending, ticket ->
                    host.bindPendingSpawnTerminal(frontier, pending, ticket).also {
                        batch.confirmTerminalBinding(pending, it.updatedPending)
                    }
                },
                replacePendingWithTerminalAwait = { target, startedAt, timeout ->
                    host.replacePendingWithTerminalAwait(target, startedAt, timeout)
                },
                hasActionableControl = ::hasActionableControlForToolPending,
                workspace = workspace,
                origin = origin,
                replacePending = host::replacePending,
                confirmPatchTransition = batch::confirmPatchTransition,
                observeYield = host::observePreemptingControl,
            )

        private suspend fun captureRetirement(): AcpRetirement =
            (executionReconfigureHooks as? AcpRetirementSource)?.captureRetirement(agentId)
                ?: AcpRetirement { dependencies.llm.retire(agentId) }

        private suspend fun persistPreTurnSwitchDecision(
            preFrontier: MainTrackFrontier,
            command: TurnControl.ReconfigureExecution,
            decision: SwitchDecision,
        ): ReconfigureReceipt? {
            val revertClock = preFrontier.revertClock
            val writeFailure: Exception? = try {
                if (storage.currentMainTrackFrontier() != preFrontier) return null
                val live = store.getTurnState(agentId) as? TurnState.Active
                if (live?.leaseId != leaseId) throw TurnOwnershipLost(leaseId)
                if (live.phase is TurnPhase.Cancelling) throw TurnStopRequested()
                storage.commitIfAt(
                    revertClock = revertClock,
                    turnClock = preFrontier.turnClock,
                    mainTrackIndex = preFrontier.mainTrackIndex,
                    commits = listOf(decision.asEvidence()),
                    timestamp = dependencies.clock.now(),
                    expectedLeaseId = null,
                    sourceEventIds = mapOf(0 to "control:${command.commandId}"),
                )
                null
            } catch (failure: MainTrackFrontierMismatchException) {
                if (failure.isProviderWriteOwnershipLost()) throw failure
                return null
            } catch (failure: Exception) {
                if (failure is CancellationException || failure is TurnInvalidException ||
                    failure is TurnCancellingException || failure is RecoverableTurnInterruptionException ||
                    failure.isProviderWriteOwnershipLost()
                ) throw failure
                failure
            }
            val persisted = try {
                recoveryOperation { storage.reconfigureReceipt(command, revertClock) }
            } catch (readFailure: Exception) {
                if (writeFailure != null && readFailure !== writeFailure) writeFailure.addSuppressed(readFailure)
                if (readFailure is CancellationException || readFailure is TurnInvalidException ||
                    readFailure is TurnCancellingException || readFailure is RecoverableTurnInterruptionException ||
                    readFailure.isProviderWriteOwnershipLost()
                ) throw readFailure
                throw RecoverableTurnInterruptionException(
                    "Switch decision ${command.commandId} could not be confirmed; retaining the command.",
                    writeFailure ?: readFailure,
                )
            }
            if (persisted?.outcome == ReconfigureReceiptOutcome.Malformed) {
                throw malformedReconfigureException(command, persisted, writeFailure)
            }
            if (persisted == null || persisted.outcome != ReconfigureReceiptOutcome.Confirmed ||
                persisted.change != null || persisted.decision != decision
            ) {
                throw RecoverableTurnInterruptionException(
                    "Switch decision ${command.commandId} has no matching receipt; retaining the command.",
                    writeFailure,
                )
            }
            republishRecoveredHead()
            return persisted
        }

        private suspend fun persistInTurnSwitchDecision(
            frontier: MainTrackFrontier,
            command: TurnControl.ReconfigureExecution,
            decision: SwitchDecision,
        ): ReconfigureOutcome {
            val revertClock = frontier.revertClock
            val writeFailure: Exception? = try {
                host.commitSwitchDecision(frontier, decision)
                null
            } catch (failure: MainTrackFrontierMismatchException) {
                if (failure.isProviderWriteOwnershipLost()) throw failure
                return ReconfigureOutcome.Retry
            } catch (failure: Exception) {
                if (failure is CancellationException || failure is TurnInvalidException ||
                    failure is TurnCancellingException || failure is RecoverableTurnInterruptionException ||
                    failure.isProviderWriteOwnershipLost()
                ) throw failure
                failure
            }
            val persisted = try {
                recoveryOperation { storage.reconfigureReceipt(command, revertClock) }
            } catch (readFailure: Exception) {
                if (writeFailure != null && readFailure !== writeFailure) writeFailure.addSuppressed(readFailure)
                if (readFailure is CancellationException || readFailure is TurnInvalidException ||
                    readFailure is TurnCancellingException || readFailure is RecoverableTurnInterruptionException ||
                    readFailure.isProviderWriteOwnershipLost()
                ) throw readFailure
                throw RecoverableTurnInterruptionException(
                    "Switch decision ${command.commandId} could not be confirmed; retaining the command.",
                    writeFailure ?: readFailure,
                )
            }
            if (persisted == null) {
                throw RecoverableTurnInterruptionException(
                    "Switch decision ${command.commandId} has no confirmed receipt; retaining the command.",
                    writeFailure,
                )
            }
            if (persisted.outcome == ReconfigureReceiptOutcome.Malformed) {
                throw malformedReconfigureException(command, persisted, writeFailure)
            }
            if (writeFailure == null && (persisted.outcome != ReconfigureReceiptOutcome.Confirmed ||
                    persisted.change != null || persisted.decision != decision)
            ) {
                throw RecoverableTurnInterruptionException(
                    "Switch decision ${command.commandId} did not match read-back receipt; retaining the command.",
                )
            }
            return ReconfigureOutcome.Handled(persisted)
        }

        private suspend fun ackSwitchDecisionReceipt(
            entry: QueuedControlEntry.Valid,
            version: Long,
            command: TurnControl.ReconfigureExecution,
            revertClock: RevertClock,
            receipt: ReconfigureReceipt,
        ): ExactAckOutcome = try {
            controls.ackExact(entry, version) {
                recoveryOperation {
                    val current = storage.reconfigureReceipt(command, revertClock)
                    if (current?.outcome == ReconfigureReceiptOutcome.Malformed) {
                        throw malformedReconfigureException(command, current)
                    }
                    check(current == receipt) {
                        "Execution switch decision receipt changed before ACK: ${command.commandId}."
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException || e is TurnInvalidException ||
                e is TurnCancellingException || e is RecoverableTurnInterruptionException ||
                e.isProviderWriteOwnershipLost()
            ) throw e
            throw RecoverableTurnInterruptionException(
                "Could not confirm removal of switch control ${command.commandId}; retaining for recovery.",
                e,
            )
        }

        private suspend fun reconfigure(
            command: TurnControl.ReconfigureExecution,
            frontier: MainTrackFrontier,
        ): ReconfigureOutcome {
            val revertClock = frontier.revertClock
            suspend fun isFrontierCurrent(): Boolean {
                val actual = host.currentFrontier()
                if (actual.revertClock != revertClock) {
                    throw RevertClockMismatchException(revertClock, actual.revertClock)
                }
                if (actual != frontier) {
                    if (actual.turnClock != frontier.turnClock) {
                        throw MainTrackFrontierMismatchException(frontier.turnClock, frontier.mainTrackIndex, actual)
                    }
                    return false
                }
                return true
            }
            storage.reconfigureReceipt(command, revertClock)?.let { existing ->
                if (existing.outcome == ReconfigureReceiptOutcome.Malformed) {
                    throw malformedReconfigureException(command, existing)
                }
                return ReconfigureOutcome.Handled(existing)
            }
            if (frontier.mainTrackIndex == 0L) {
                return persistInTurnSwitchDecision(
                    frontier = frontier,
                    command = command,
                    decision = SwitchDecision(
                        agentId = agentId,
                        revertClock = revertClock,
                        commandId = command.commandId,
                        identity = command.switchIdentity(),
                        settingsIndex = 0L,
                        status = SwitchDecisionStatus.Rejected,
                        rejectionCode = "PRECONDITION_FAILED",
                    ),
                )
            }
            val settingsRow = recoveryOperation {
                storage.getLastCommitsIn(
                    1L..frontier.mainTrackIndex,
                    setOf(CommitType.SnapshotLlmSettings),
                    1,
                    revertClock,
                ).lastOrNull()
            }
            val previous = settingsRow?.commit as? KodexAgentSettings
                ?: error("No settings at ${frontier.mainTrackIndex}.")
            val settingsIndex = settingsRow.commitIndex
            val position = recoveryOperation {
                storage.getStateAndPendingAt(revertClock, frontier.mainTrackIndex)
            }
            val previousWasPaused = isResumePausedAt(position.stateCommit?.commitIndex, previous.pausedThrough)
            val frozenPending = position.pending
            if (frozenPending.any { it !is PendingAwaitRecord }) {
                return persistInTurnSwitchDecision(
                    frontier = frontier,
                    command = command,
                    decision = SwitchDecision(
                        agentId = agentId,
                        revertClock = revertClock,
                        commandId = command.commandId,
                        identity = command.switchIdentity(),
                        settingsIndex = settingsIndex,
                        status = SwitchDecisionStatus.Rejected,
                        rejectionCode = SwitchLlmRejection.InvalidState.name,
                    ),
                )
            }
            val target = try {
                admission.resolve(previous, command.intent)
            } catch (rejected: RejectedControl) {
                if (rejected.code == SwitchLlmRejection.FrontierChanged.name) return ReconfigureOutcome.Retry
                if (!isFrontierCurrent()) return ReconfigureOutcome.Retry
                return persistInTurnSwitchDecision(
                    frontier = frontier,
                    command = command,
                    decision = SwitchDecision(
                        agentId = agentId,
                        revertClock = revertClock,
                        commandId = command.commandId,
                        identity = command.switchIdentity(),
                        settingsIndex = settingsIndex,
                        status = SwitchDecisionStatus.Rejected,
                        rejectionCode = safeSwitchRejectionCode(rejected.code),
                    ),
                )
            }
            val settled = mutableListOf<AgentCommit.CompletedTool>()
            var hasDeliveredAwait = false
            suspend fun reviewedOutcomes(): Map<String, EventOutcome> =
                if (storage is DynamicEventAgentStorage && frozenPending.isNotEmpty()) {
                    recoveryOperation { storage.reconfigureAwaitOutcomes(revertClock, frozenPending) }
                } else emptyMap()

            var reviewed = emptyMap<String, EventOutcome>()
            var targetUnchanged = false
            var effectiveTargetSettings = target.settings
            var effectiveResume = when (command.resume) {
                true -> true
                false -> false
                null -> when (val state = position.state) {
                    is AgentState.AwaitPending -> state.hasImmediateOutcome
                    else -> state.canRequestLlm && !previousWasPaused
                }
            }
            val result = try {
                if (!isFrontierCurrent()) return ReconfigureOutcome.Retry
                if (target.unchanged) {
                    // Revalidate both catalog and directory evidence before releasing the guard on Unchanged.
                    try {
                        target.revalidateCatalog?.invoke()
                        (target.releaseGuard as? RevalidatingDirectoryGuard)?.revalidate()
                    } catch (drift: Exception) {
                        if (drift is CancellationException) throw drift
                        if (drift is ProviderUnavailableException || drift is RejectedControl) {
                            return ReconfigureOutcome.Retry
                        }
                        throw drift
                    }
                    targetUnchanged = true
                    null
                } else {
                    val prefetched = prefetchSpawnTerminalsForReconfigure(
                        frozenPending.filterIsInstance<PendingSpawnTerminalAwait>(),
                    )
                    if (frozenPending.isNotEmpty()) {
                        val exits = if (prefetched.isEmpty()) {
                            emptyMap()
                        } else {
                            val merged = recoveryOperation { controls.refresh() }.terminalExits(revertClock).toMutableMap()
                            val missing = prefetched.values
                                .filter { it.ref !in merged && !it.snapshot.isFinalExit }
                                .mapTo(mutableSetOf()) { it.ref }
                            if (storage is DynamicEventAgentStorage && missing.isNotEmpty()) {
                                for ((ref, fact) in recoveryOperation { storage.readTerminalExits(missing) }) {
                                    fact.terminalExit()?.takeIf { it.terminalId == ref }?.let { merged[ref] = it }
                                }
                            }
                            merged
                        }
                        // Check after all terminal I/O, including cache hits and queued exit notifications.
                        reviewed = reviewedOutcomes()
                        val now = dependencies.clock.now()
                        for (record in frozenPending) {
                            when (record) {
                                is PendingAwait -> {
                                    val outcome = if (storage is DynamicEventAgentStorage) {
                                        reviewed[record.callId]
                                    } else record.localOutcome()
                                    if (outcome is EventOutcome.Occurred || outcome is EventOutcome.TimedOut) {
                                        hasDeliveredAwait = true
                                    }
                                    settled += StableAwait(
                                        callId = record.callId,
                                        itemId = record.itemId,
                                        arguments = record.arguments,
                                        result = StableAwaitEventResult.Output(outcome.awaitOutput(now)),
                                    )
                                }
                                is PendingSpawnTerminalAwait -> {
                                    val denied = reviewed[record.callId] as? EventOutcome.Retired
                                    if (denied != null) {
                                        settled += record.retired(denied)
                                    } else {
                                        val completed = resolveSpawnTerminalSettlementForReconfigure(
                                            record = record,
                                            observation = prefetched.getValue(record),
                                            exit = exits[record.terminalId],
                                        )
                                        if (exits[record.terminalId] != null ||
                                            (completed.result as? StableSpawnTerminalResult.Output)?.value.isFinalExit
                                        ) {
                                            hasDeliveredAwait = true
                                        }
                                        settled += completed
                                    }
                                }
                                else -> error("Unexpected non-await pending record.")
                            }
                        }
                    }
                    effectiveResume = when (command.resume) {
                        true -> true
                        false -> false
                        null -> when (val state = position.state) {
                            is AgentState.AwaitPending -> state.hasImmediateOutcome || hasDeliveredAwait
                            else -> state.canRequestLlm && !previousWasPaused
                        }
                    }
                    val upperHead = recoveryOperation { storage.currentHead() }
                    if (upperHead.revertClock != revertClock) {
                        throw RevertClockMismatchException(revertClock, upperHead.revertClock)
                    }
                    val plannedIndex = maxOf(upperHead.headIndex, frontier.mainTrackIndex) + 1L
                    effectiveTargetSettings = when {
                        effectiveResume && target.settings.pausedThrough != null ->
                            target.settings.copy(pausedThrough = null)
                        !effectiveResume && (position.state.canRequestLlm || frozenPending.isNotEmpty()) ->
                            target.settings.copy(pausedThrough = plannedIndex)
                        else -> target.settings
                    }
                    val appliedDecision = SwitchDecision(
                        agentId = agentId,
                        revertClock = revertClock,
                        commandId = command.commandId,
                        identity = command.switchIdentity(),
                        settingsIndex = settingsIndex,
                        status = SwitchDecisionStatus.Applied,
                    )
                    host.withControlSource(command.commandId, { it is KodexAgentSettings }) {
                        llm.reconfigure(
                            frontier, previous, effectiveTargetSettings, turnPrefix, frozenPending, settled,
                            effectiveResume,
                            command.commandId,
                            revalidateTarget = {
                                target.revalidateCatalog?.invoke()
                                (target.releaseGuard as? RevalidatingDirectoryGuard)?.revalidate()
                                if (reviewedOutcomes() != reviewed) {
                                    throw RecoverableTurnInterruptionException("Await access changed during reconfiguration.")
                                }
                            },
                            decision = appliedDecision,
                        )
                    }
                }
            } finally {
                target.releaseGuard?.invoke()
            }
            if (targetUnchanged) {
                if (!isFrontierCurrent()) return ReconfigureOutcome.Retry
                val needsPause = command.resume == false &&
                    position.state.canRequestLlm && !previousWasPaused
                val needsResume = command.resume == true &&
                    (position.state is AgentState.Completed || position.state is AgentState.AwaitPending || previous.pausedThrough != null)
                if (!needsPause && !needsResume) {
                    return persistInTurnSwitchDecision(
                        frontier = frontier,
                        command = command,
                        decision = SwitchDecision(
                            agentId = agentId,
                            revertClock = revertClock,
                            commandId = command.commandId,
                            identity = command.switchIdentity(),
                            settingsIndex = settingsIndex,
                            status = SwitchDecisionStatus.Unchanged,
                        ),
                    )
                }
                val head = recoveryOperation { storage.currentHead() }
                if (head.revertClock != revertClock) throw RevertClockMismatchException(revertClock, head.revertClock)
                val upper = head.headIndex
                val prefetched = if (needsResume && frozenPending.isNotEmpty()) {
                    prefetchSpawnTerminalsForReconfigure(frozenPending.filterIsInstance<PendingSpawnTerminalAwait>())
                } else emptyMap()
                if (needsResume && frozenPending.isNotEmpty()) {
                    val exits = if (prefetched.isEmpty()) emptyMap() else {
                        val merged = recoveryOperation { controls.refresh() }.terminalExits(revertClock).toMutableMap()
                        val missing = prefetched.values
                            .filter { it.ref !in merged && !it.snapshot.isFinalExit }
                            .mapTo(mutableSetOf()) { it.ref }
                        if (storage is DynamicEventAgentStorage && missing.isNotEmpty()) {
                            for ((ref, fact) in recoveryOperation { storage.readTerminalExits(missing) }) {
                                fact.terminalExit()?.takeIf { it.terminalId == ref }?.let { merged[ref] = it }
                            }
                        }
                        merged
                    }
                    reviewed = reviewedOutcomes()
                    val now = dependencies.clock.now()
                    for (record in frozenPending) {
                        when (record) {
                            is PendingAwait -> {
                                val outcome = if (storage is DynamicEventAgentStorage) reviewed[record.callId] else record.localOutcome()
                                settled += StableAwait(
                                    callId = record.callId,
                                    itemId = record.itemId,
                                    arguments = record.arguments,
                                    result = StableAwaitEventResult.Output(outcome.awaitOutput(now)),
                                )
                            }
                            is PendingSpawnTerminalAwait -> {
                                val denied = reviewed[record.callId] as? EventOutcome.Retired
                                settled += if (denied != null) record.retired(denied) else {
                                    resolveSpawnTerminalSettlementForReconfigure(
                                        record = record,
                                        observation = prefetched.getValue(record),
                                        exit = exits[record.terminalId],
                                    )
                                }
                            }
                            else -> error("Unexpected non-await pending record.")
                        }
                    }
                    if (reviewedOutcomes() != reviewed) {
                        throw RecoverableTurnInterruptionException("Await access changed during reconfiguration.")
                    }
                }
                val appliedSettings = if (needsPause) {
                    previous.copy(pausedThrough = maxOf(upper, frontier.mainTrackIndex) + 1L)
                } else {
                    previous.copy(pausedThrough = null)
                }
                val appliedDecision = SwitchDecision(
                    agentId = agentId,
                    revertClock = revertClock,
                    commandId = command.commandId,
                    identity = command.switchIdentity(),
                    settingsIndex = settingsIndex,
                    status = SwitchDecisionStatus.Applied,
                )
                val unchangedBatch = buildList<AgentCommit> {
                    if (needsResume && frozenPending.isNotEmpty()) {
                        add(Snapshot.PendingTools(emptyList()))
                        addAll(settled)
                    }
                    add(appliedSettings)
                    add(appliedDecision.asEvidence())
                    if (needsResume) add(Resume(ResumeReason.UserRequest))
                }
                try {
                    host.withControlSource(command.commandId, { it is KodexAgentSettings }) {
                        host.commit(
                            frontier,
                            unchangedBatch,
                            replayThrough = upper,
                            expectedPending = frozenPending.takeIf { needsResume && it.isNotEmpty() },
                        )
                    }
                } catch (failure: MainTrackFrontierMismatchException) {
                    if (failure.isProviderWriteOwnershipLost()) throw failure
                    return ReconfigureOutcome.Retry
                }
                val receipt = storage.reconfigureReceipt(command, revertClock, appliedSettings)
                    ?: throw RecoverableTurnInterruptionException(
                        "Missing settings receipt for unchanged-target switch ${command.commandId}.",
                    )
                if (receipt.outcome == ReconfigureReceiptOutcome.Malformed) {
                    throw malformedReconfigureException(command, receipt)
                }
                return ReconfigureOutcome.Handled(receipt)
            }
            val receipt = storage.reconfigureReceipt(command, revertClock, effectiveTargetSettings)
            if (receipt?.outcome == ReconfigureReceiptOutcome.Malformed) {
                throw malformedReconfigureException(command, receipt)
            }
            if (result is SwitchLlmResult.Rejected) {
                if (receipt != null) return ReconfigureOutcome.Handled(receipt)
                if (result.reason == SwitchLlmRejection.FrontierChanged) return ReconfigureOutcome.Retry
                if (!isFrontierCurrent()) return ReconfigureOutcome.Retry
                return persistInTurnSwitchDecision(
                    frontier = frontier,
                    command = command,
                    decision = SwitchDecision(
                        agentId = agentId,
                        revertClock = revertClock,
                        commandId = command.commandId,
                        identity = command.switchIdentity(),
                        settingsIndex = settingsIndex,
                        status = SwitchDecisionStatus.Rejected,
                        rejectionCode = safeSwitchRejectionCode(result.reason.name),
                    ),
                )
            }
            check(result is SwitchLlmResult.Applied && receipt != null) { "Missing settings receipt for ${command.commandId}." }
            if (receipt.outcome == ReconfigureReceiptOutcome.Conflict) return ReconfigureOutcome.Handled(receipt)
            val change = checkNotNull(receipt.change) {
                "Confirmed reconfigure receipt for ${command.commandId} at ${receipt.source.position} is missing change."
            }
            val persistedDecision = receipt.decision
            check(result.commitIndex > frontier.mainTrackIndex && receipt.source.commitIndex == result.commitIndex &&
                change.previous == previous && change.compacted == result.compacted && change.reused == result.continuationReused &&
                receipt.group.filterIsInstance<AgentCommit.CompletedTool>() == settled &&
                persistedDecision != null &&
                persistedDecision.matchesCommand(agentId, revertClock, command) &&
                persistedDecision.settingsIndex == settingsIndex &&
                persistedDecision.status == SwitchDecisionStatus.Applied &&
                persistedDecision.rejectionCode == null) {
                "Execution switch ${command.commandId} does not match the submitted group."
            }
            return ReconfigureOutcome.Handled(receipt)
        }

        private suspend fun completeReconfigureExecution(
            entry: QueuedControlEntry.Valid,
            controlsVersion: Long,
            command: TurnControl.ReconfigureExecution,
            frontier: MainTrackFrontier,
            receipt: ReconfigureReceipt,
            retirement: AcpRetirement?,
        ): ReconfigureCompletion {
            if (receipt.outcome == ReconfigureReceiptOutcome.Malformed) {
                throw malformedReconfigureException(command, receipt)
            }
            if (receipt.outcome == ReconfigureReceiptOutcome.Conflict) {
                report(
                    command,
                    "SOURCE_CONFLICT",
                    "Command ID belongs to a different operation at ${receipt.source.position}.",
                )
                return ReconfigureCompletion(acknowledge = true)
            }
            val decision = receipt.decision
            if (decision != null && decision.status != SwitchDecisionStatus.Applied) {
                republishRecoveredHead()
                val ackOutcome = ackSwitchDecisionReceipt(
                    entry, controlsVersion, command, frontier.revertClock, receipt,
                )
                if (decision.status == SwitchDecisionStatus.Rejected &&
                    ackOutcome == ExactAckOutcome.ConfirmedRemoved
                ) {
                    val safeCode = safeSwitchRejectionCode(decision.rejectionCode)
                    publishRejectionBestEffort(command, safeCode, safeCode)
                }
                return ReconfigureCompletion(acknowledge = false)
            }
            val change = checkNotNull(receipt.change) {
                "Confirmed reconfigure receipt for ${command.commandId} at ${receipt.source.position} is missing change."
            }
            isolatedControls = false
            var clearDispatchTools = false
            var settledWork = false
            withContext(NonCancellable) {
                host.requireActiveTurn()
                val head = storage.currentHead()
                if (head.revertClock != frontier.revertClock) {
                    throw RevertClockMismatchException(frontier.revertClock, head.revertClock)
                }
                check(head.headIndex >= receipt.source.commitIndex)
                if (receipt.source.commitIndex >= frontier.mainTrackIndex) {
                    disableTerminalNotificationsBestEffort(change.disable)
                    try {
                        executionReconfigureHooks.onReconfigured(agentId, change.previous, change.applied, change.reused)
                    } finally {
                        if (change.previous.runner is AgentRunnerSettings.Acp && !change.reused) retirement?.retire()
                    }
                    val resumed = receipt.group.any { it is Resume }
                    val pausedByThisCommit = change.applied.pausedThrough == receipt.source.commitIndex
                    if (change.previous.cwd != change.applied.cwd || !resumed || pausedByThisCommit) {
                        release.parked = true
                        release.wakeEvenIfIdle = resumed && !pausedByThisCommit
                    }
                    clearDispatchTools = true
                    if (receipt.source.partIndex > 0) settledWork = true
                }
                store.publishHead(agentId, head)
            }
            return ReconfigureCompletion(
                acknowledge = true,
                clearDispatchTools = clearDispatchTools,
                settledWork = settledWork,
                returnFromTurn = release.parked,
            )
        }

        private suspend fun ackUnavailableReconfigureRejection(
            entry: QueuedControlEntry.Valid,
            controlsVersion: Long,
            command: TurnControl.ReconfigureExecution,
            revertClock: RevertClock,
            rejection: RejectedControl,
        ) {
            val ackOutcome = try {
                controls.ackExact(entry, controlsVersion) {
                    recoveryOperation {
                        val current = storage.reconfigureReceipt(command, revertClock)
                        if (current?.outcome == ReconfigureReceiptOutcome.Malformed) {
                            throw malformedReconfigureException(command, current)
                        }
                        check(current == null) {
                            "Execution switch receipt appeared before ACK: ${command.commandId}."
                        }
                    }
                }
            } catch (e: Exception) {
                if (e is CancellationException || e is TurnInvalidException ||
                    e is TurnCancellingException || e is RecoverableTurnInterruptionException ||
                    e.isProviderWriteOwnershipLost()
                ) throw e
                throw RecoverableTurnInterruptionException(
                    "Could not confirm removal of rejected control ${command.commandId}; retaining for recovery.",
                    e,
                )
            }
            if (ackOutcome == ExactAckOutcome.ConfirmedRemoved) {
                val safeCode = safeSwitchRejectionCode(rejection.code)
                publishRejectionBestEffort(command, safeCode, safeCode)
            }
        }

        private suspend fun acknowledgeHandledControl(
            entry: QueuedControlEntry.Valid,
            controlsVersion: Long,
            revertClock: RevertClock,
            command: TurnControl,
            committedResumeSource: String?,
            switchReceipt: ReconfigureReceipt?,
        ) {
            if (committedResumeSource != null) {
                ackSource(entry, controlsVersion, revertClock, committedResumeSource)
            } else {
                controls.ackExact(
                    entry, controlsVersion,
                    refreshOnSuccess = command !is TurnControl.ProgressNote,
                ) {
                    if (command is TurnControl.ReconfigureExecution) recoveryOperation {
                        val current = storage.reconfigureReceipt(
                            command, revertClock, switchReceipt?.change?.applied,
                        )
                        if (current?.outcome == ReconfigureReceiptOutcome.Malformed) {
                            throw malformedReconfigureException(command, current)
                        }
                        check(current == switchReceipt) {
                            "Execution switch receipt changed before ACK: ${command.commandId}."
                        }
                    }
                }
            }
        }

        private suspend fun handleSteerCommand(
            command: TurnControl.Steer,
            frontier: MainTrackFrontier,
            phase: AgentState,
            liveSteer: TurnControl.Steer?,
            steerSourceId: String?,
            isPureListenerWakeup: Boolean,
            hasDeferredProgressNote: Boolean,
        ): SteerOutcome {
            val steerEvents = checkNotNull(liveSteer).events
            if (steerEvents.isEmpty()) return SteerOutcome()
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
                    it is StableScriptRunExitedEvent && it.terminalId in alreadyAbsorbedRefs
                }
            }
            if (liveEvents.isEmpty()) {
                // All events were already durably absorbed; no-op without breaking other waits or setting b.
                return SteerOutcome()
            }
            var preWriteIndex = frontier.mainTrackIndex
            val steerSourceIds = steerSourceId?.let { mapOf(0 to it) }.orEmpty()
            val interruptedBySubagentAsk = liveEvents.any { it is StableSubagentAskEvent }
            if (phase is AgentState.AwaitPending && (isPureListenerWakeup || hasDeferredProgressNote)) {
                // StableAwait alone delivers a listener event. Keep other unabsorbed inputs
                // queued so deferred ProgressNotes land at K+1 before the input at K+2.
                val settledTerminalIds = settleAwaits(
                    events = phase.events,
                    now = dependencies.clock.now(),
                    inboundOccurred = command.occurredEvent,
                    preserveInterruptedTargets = interruptedBySubagentAsk,
                ) { false }
                return SteerOutcome(
                    acknowledge = isPureListenerWakeup || liveEvents.all {
                        it is StableScriptRunExitedEvent && it.terminalId in settledTerminalIds
                    },
                    clearDispatchTools = true,
                    settledWork = true,
                )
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
                return SteerOutcome(
                    clearDispatchTools = true,
                    beforeInputs = preWriteIndex,
                    settledWork = true,
                )
            }
            var settledAwait = false
            val remainingEvents = if (phase is AgentState.AwaitPending) {
                val settledTerminalIds = settleAwaits(
                    phase.events, dependencies.clock.now(), inboundOccurred = command.occurredEvent,
                ) { false }
                settledAwait = true
                preWriteIndex = host.currentFrontier().mainTrackIndex
                liveEvents.filterNot {
                    it is StableScriptRunExitedEvent && it.terminalId in settledTerminalIds
                }
            } else liveEvents
            return if (remainingEvents.isNotEmpty()) {
                host.withSteerSourceEventId(steerSourceId) {
                    consumeSteer(remainingEvents)
                }
                SteerOutcome(
                    clearDispatchTools = true,
                    beforeInputs = preWriteIndex,
                    settledWork = settledAwait,
                )
            } else {
                // All live events were absorbed by newly settled awaits.
                SteerOutcome(
                    clearDispatchTools = true,
                    settledWork = true,
                )
            }
        }

        private suspend fun handleResumeCommand(
            command: TurnControl.Resume,
            frontier: MainTrackFrontier,
            phase: AgentState,
            stateCommit: IndexedAgentCommit?,
            resumeSourceId: String?,
        ): String? {
            if (frontier.mainTrackIndex == 0L) {
                throw RejectedControl("PRECONDITION_FAILED", "Agent is not initialized.")
            }
            var committedResumeSource: String? = null
            if (stillNeedsResume(command, frontier) &&
                (command.interruptedAtIndex == null || !phase.canPark) &&
                (command.interruptedAtIndex == null || !storage.continuationAt(
                    frontier, storage.getSettingsAt(frontier.mainTrackIndex), stateCommit,
                ).waiting) && phase !is AgentState.AwaitPending
            ) {
                val ready = host.currentFrontier()
                val readyPosition = storage.getStateAndPendingAt(ready.revertClock, ready.mainTrackIndex)
                val readyPhase = readyPosition.state
                val settings = storage.getSettingsAtOrNull(ready.mainTrackIndex)
                val wasPaused = isResumePausedAt(readyPosition.stateCommit?.commitIndex, settings?.pausedThrough)
                if (readyPhase.canResume(command.reason) &&
                    !(command.reason == ResumeReason.Recovery && wasPaused)
                ) {
                    val recorded = if (readyPhase == AgentState.Resuming && !wasPaused) resumeAt(ready) else null
                    val reason = mergeResumeReason(recorded?.reason, command.reason)
                    if (command.reason != ResumeReason.Recovery &&
                        settings != null && (settings.pausedThrough != null || wasPaused)
                    ) {
                        host.commitResumeClearingPause(ready, settings, Resume(reason), resumeSourceId)
                        committedResumeSource = resumeSourceId
                    } else if (recorded?.reason != reason) {
                        host.commitResume(ready, Resume(reason), resumeSourceId)
                        committedResumeSource = resumeSourceId
                    }
                }
            }
            return committedResumeSource
        }

        private suspend fun handleRevertCommand(
            command: TurnControl.Revert,
            frontier: MainTrackFrontier,
            onReverted: () -> Unit,
        ) {
            val head = storage.currentHead()
            if (command.untilExclusive <= 1L || command.untilExclusive - 1 > head.headIndex) {
                throw RejectedControl("INVALID_PAYLOAD", "Invalid history boundary.")
            }
            val previousSettings = if (frontier.mainTrackIndex > 0) {
                storage.getSettingsAtOrNull(frontier.mainTrackIndex)
            } else null
            val previousEnvironmentId = previousSettings?.cwd?.environmentId
            val retirement = captureRetirement()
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
                } catch (failure: DuplicateSourceEventException) {
                    throw RejectedControl(
                        "SOURCE_CONFLICT",
                        failure.message?.takeIf { it.isNotBlank() } ?: "Command ID already belongs to another control.",
                        failure,
                    )
                }
                llm.reset()
                onReverted()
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
                    retirement.retire()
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
        }

        private suspend fun compactAt(
            command: TurnControl.Compact,
            position: AgentStateAndPending,
        ): ManualCompactRunResult {
            val requestedIntent = command.resumeIntent()
            val frontier = host.currentFrontier()
            val revertClock = frontier.revertClock
            val frozenPending = position.pending
            val preState = position.state
            val preSettings = if (frontier.mainTrackIndex > 0L) {
                recoveryOperation { storage.getSettingsAtOrNull(frontier.mainTrackIndex) }
            } else null
            val preWasPaused = isResumePausedAt(position.stateCommit?.commitIndex, preSettings?.pausedThrough)
            val existingResume = if (preState == AgentState.Resuming && !preWasPaused) resumeAt(frontier) else null

            // Prepare local pending settlement delta without writing before the single atomic tx.
            val deltaCommits = mutableListOf<AgentCommit>()
            val settledToolCommits = mutableListOf<AgentCommit.CompletedTool>()
            val terminalsToDisableNotify = mutableListOf<ScriptRunRef>()
            var hasDeliveredOrTimedOutAwait = false
            var reviewedAwaits = emptyMap<String, EventOutcome>()
            val hasAwaits = frozenPending.any { it is PendingAwaitRecord }
            suspend fun reviewedAwaitOutcomes(): Map<String, EventOutcome> =
                if (storage is DynamicEventAgentStorage && hasAwaits) {
                    recoveryOperation { storage.reconfigureAwaitOutcomes(revertClock, frozenPending) }
                } else emptyMap()

            if (frozenPending.isNotEmpty()) {
                deltaCommits += Snapshot.PendingTools(emptyList())
                val starts = storage.bindingStarts(frontier, frozenPending)
                val batchDeadline = TimeSource.Monotonic.markNow() + TerminalObservationBatchBudgetMillis.milliseconds
                val ordinaryObservations = mutableMapOf<PendingSpawnTerminal, TerminalObservation>()
                val awaitPrefetched = prefetchSpawnTerminalsForReconfigure(
                    frozenPending.filterIsInstance<PendingSpawnTerminalAwait>(),
                )
                for (record in frozenPending) {
                    if (record is PendingSpawnTerminal && record.terminalId != null && record.dispatchTicket != null) {
                        val startedAt = starts[record] ?: continue
                        ordinaryObservations[record] = spawnTerminalClient.observeBinding(
                            record, startedAt, closing = true, batchDeadline = batchDeadline,
                        )
                    }
                }
                val exits = if (ordinaryObservations.isEmpty() && awaitPrefetched.isEmpty()) {
                    emptyMap()
                } else {
                    val merged = recoveryOperation { controls.refresh() }.terminalExits(revertClock).toMutableMap()
                    val missing = buildSet {
                        for (obs in ordinaryObservations.values) {
                            if (!obs.decision.isExited &&
                                obs.decision !is BoundTerminalRecoveryResult.UnknownOutcome && obs.ref !in merged
                            ) add(obs.ref)
                        }
                        for (obs in awaitPrefetched.values) {
                            if (!obs.snapshot.isFinalExit && obs.ref !in merged) add(obs.ref)
                        }
                    }
                    if (storage is DynamicEventAgentStorage && missing.isNotEmpty()) {
                        for ((ref, fact) in recoveryOperation { storage.readTerminalExits(missing) }) {
                            fact.terminalExit()?.takeIf { it.terminalId == ref }?.let { merged[ref] = it }
                        }
                    }
                    merged
                }
                reviewedAwaits = reviewedAwaitOutcomes()
                val now = dependencies.clock.now()
                for (record in frozenPending) {
                    when (record) {
                        is PendingAwait -> {
                            val outcome = if (storage is DynamicEventAgentStorage) {
                                reviewedAwaits[record.callId]
                            } else record.localOutcome()
                            if (outcome is EventOutcome.Occurred || outcome is EventOutcome.TimedOut) {
                                hasDeliveredOrTimedOutAwait = true
                            }
                            val rawOutput = outcome.awaitOutput(now)
                            val output = if (rawOutput.interrupted) {
                                rawOutput.copy(eventIds = record.arguments.eventIds)
                            } else rawOutput
                            val completed = StableAwait(
                                callId = record.callId,
                                itemId = record.itemId,
                                arguments = record.arguments,
                                result = StableAwaitEventResult.Output(output),
                            )
                            deltaCommits += completed
                            settledToolCommits += completed
                        }
                        is PendingSpawnTerminalAwait -> {
                            val denied = reviewedAwaits[record.callId] as? EventOutcome.Retired
                            val completed = if (denied != null) {
                                record.retired(denied)
                            } else {
                                resolveSpawnTerminalSettlementForReconfigure(
                                    record = record,
                                    observation = awaitPrefetched.getValue(record),
                                    exit = exits[record.terminalId],
                                ).also { settled ->
                                    val output = (settled.result as? StableSpawnTerminalResult.Output)?.value
                                    if (exits[record.terminalId] != null || output.isFinalExit) {
                                        hasDeliveredOrTimedOutAwait = true
                                    } else if (!record.arguments.notifyOnExit) {
                                        terminalsToDisableNotify += record.terminalId
                                    }
                                }
                            }
                            deltaCommits += completed
                            settledToolCommits += completed
                        }
                        is PendingSpawnTerminal -> {
                            val observed = ordinaryObservations[record]
                            if (observed != null) {
                                val decision = observed.decision
                                val result = when {
                                    decision is BoundTerminalRecoveryResult.UnknownOutcome ->
                                        StableSpawnTerminalResult.Failure(decision.message)
                                    decision.isExited ->
                                        checkNotNull(observed.output(dependencies.clock, null))
                                    else -> {
                                        val output = observed.output(dependencies.clock, exits[observed.ref])
                                        if (output != null && output.value.isFinalExit) output else {
                                            observed.error?.let {
                                                logger.warn(it) { "Could not snapshot interrupted terminal ${observed.ref.value}." }
                                            }
                                            if (!observed.arguments.notifyOnExit) terminalsToDisableNotify += observed.ref
                                            StableSpawnTerminalResult.Failure(
                                                "Tool execution interrupted before manual compaction; terminal ${observed.ref.value} may still be running.",
                                            )
                                        }
                                    }
                                }
                                val completed = StableSpawnTerminal(record.callId, record.itemId, observed.arguments, result)
                                deltaCommits += completed
                                settledToolCommits += completed
                            } else {
                                val failure = record.toInterruptedCommitOrNull("tool execution interrupted before manual compaction")
                                if (failure != null) {
                                    deltaCommits += failure
                                    if (failure is AgentCommit.CompletedTool) settledToolCommits += failure
                                }
                            }
                        }
                        else -> {
                            val failure = record.toInterruptedCommitOrNull("tool execution interrupted before manual compaction")
                            if (failure != null) {
                                deltaCommits += failure
                                if (failure is AgentCommit.CompletedTool) settledToolCommits += failure
                            }
                        }
                    }
                }
            }

            val shouldResume: Boolean
            val shouldPause: Boolean
            val followup: ManualCompactionFollowup
            val resumeReason: ResumeReason
            when (preState) {
                AgentState.Empty -> {
                    shouldResume = false
                    shouldPause = false
                    followup = if (command.resume == true) {
                        ManualCompactionFollowup.Blocked
                    } else {
                        ManualCompactionFollowup.Parked
                    }
                    resumeReason = ResumeReason.UserRequest
                }
                is AgentState.Completed -> {
                    if (command.resume == true) {
                        shouldResume = true
                        shouldPause = false
                        followup = ManualCompactionFollowup.Continued
                    } else {
                        shouldResume = false
                        shouldPause = false
                        followup = ManualCompactionFollowup.Parked
                    }
                    resumeReason = ResumeReason.UserRequest
                }
                is AgentState.AwaitPending -> {
                    when (command.resume) {
                        true -> {
                            shouldResume = true
                            shouldPause = false
                            followup = ManualCompactionFollowup.Continued
                            resumeReason = ResumeReason.UserRequest
                        }
                        false -> {
                            shouldResume = false
                            shouldPause = true
                            followup = ManualCompactionFollowup.Parked
                            resumeReason = ResumeReason.Recovery
                        }
                        null -> {
                            if (preState.hasImmediateOutcome || hasDeliveredOrTimedOutAwait) {
                                shouldResume = true
                                shouldPause = false
                                followup = ManualCompactionFollowup.Continued
                            } else {
                                shouldResume = false
                                shouldPause = true
                                followup = ManualCompactionFollowup.Parked
                            }
                            resumeReason = ResumeReason.Recovery
                        }
                    }
                }
                is AgentState.ToolPending -> {
                    when (command.resume) {
                        true -> {
                            shouldResume = true
                            shouldPause = false
                            followup = ManualCompactionFollowup.Continued
                            resumeReason = ResumeReason.UserRequest
                        }
                        null -> {
                            shouldResume = true
                            shouldPause = false
                            followup = ManualCompactionFollowup.Continued
                            resumeReason = ResumeReason.Recovery
                        }
                        false -> {
                            shouldResume = false
                            shouldPause = true
                            followup = ManualCompactionFollowup.Parked
                            resumeReason = ResumeReason.Recovery
                        }
                    }
                }
                else -> {
                    when (command.resume) {
                        true -> {
                            shouldResume = true
                            shouldPause = false
                            followup = ManualCompactionFollowup.Continued
                            resumeReason = mergeResumeReason(existingResume?.reason, ResumeReason.UserRequest)
                        }
                        false -> {
                            shouldResume = false
                            shouldPause = true
                            followup = ManualCompactionFollowup.Parked
                            resumeReason = ResumeReason.Recovery
                        }
                        null -> {
                            if (!preWasPaused) {
                                shouldResume = true
                                shouldPause = false
                                followup = ManualCompactionFollowup.Continued
                                resumeReason = mergeResumeReason(
                                    existingResume?.reason,
                                    existingResume?.reason ?: ResumeReason.Recovery,
                                )
                            } else {
                                shouldResume = false
                                shouldPause = true
                                followup = ManualCompactionFollowup.Parked
                                resumeReason = ResumeReason.Recovery
                            }
                        }
                    }
                }
            }

            val pendingFence = if (frozenPending.isNotEmpty()) {
                ManualCompactionPendingFence.Settle(frozenPending)
            } else {
                ManualCompactionPendingFence.CompareOnly(emptyList())
            }

            suspend fun ensureAwaitsUnchanged() {
                if (storage is DynamicEventAgentStorage && hasAwaits && reviewedAwaitOutcomes() != reviewedAwaits) {
                    throw RecoverableTurnInterruptionException("Await access changed during manual compaction.")
                }
            }

            suspend fun commitAtomicManualCompact(
                expected: MainTrackFrontier,
                commits: List<AgentCommit>,
                replayThrough: Long?,
                outcome: ManualCompactionWriteOutcome,
                sourceEventIds: Map<Int, String>,
            ): ManualCompactionCommitResult {
                ensureAwaitsUnchanged()
                return host.commitManualCompaction(
                    commandId = command.commandId,
                    targetRevertClock = command.targetRevertClock?.value,
                    resumeIntent = requestedIntent,
                    outcome = outcome,
                    executionFollowup = followup,
                    expected = expected,
                    commits = commits,
                    replayThrough = replayThrough,
                    sourceEventIds = sourceEventIds,
                    pendingFence = pendingFence,
                )
            }

            suspend fun reconcileAfterUnknownCommit(failure: Exception): ManualCompactionCommitResult? {
                val receipt = try {
                    recoveryOperation { storage.getManualCompactionReceipt(agentId, command.commandId) }
                } catch (readFailure: Exception) {
                    if (readFailure !== failure) failure.addSuppressed(readFailure)
                    if (readFailure is CancellationException || readFailure is TurnInvalidException ||
                        readFailure is TurnCancellingException || readFailure.isProviderWriteOwnershipLost()
                    ) throw readFailure
                    return null
                } ?: return null
                if (receipt.resumeIntent != requestedIntent) {
                    throw ManualCompactionReceiptConflictException(
                        agentId, command.commandId, receipt.resumeIntent, requestedIntent,
                    )
                }
                return ManualCompactionCommitResult(receipt = receipt, commitIndex = null, replayed = true)
            }

            if (preState == AgentState.Empty || preSettings == null) {
                val emptyOutcome = ManualCompactionWriteOutcome.Unchanged("empty_history")
                val emptyHead = recoveryOperation { storage.currentHead() }
                if (emptyHead.revertClock != revertClock) {
                    throw RevertClockMismatchException(revertClock, emptyHead.revertClock)
                }
                val emptyReplayThrough = maxOf(frontier.mainTrackIndex, emptyHead.headIndex)
                val committed = try {
                    commitAtomicManualCompact(
                        expected = frontier,
                        commits = emptyList(),
                        replayThrough = emptyReplayThrough,
                        outcome = emptyOutcome,
                        sourceEventIds = emptyMap(),
                    )
                } catch (conflict: ManualCompactionReceiptConflictException) {
                    publishRejection(command, "SOURCE_CONFLICT", conflict.message ?: "Command ID conflict.")
                    return ManualCompactRunResult(parkAfterCompact = false, settledPending = false, resumed = false)
                } catch (failure: Exception) {
                    if (failure is CancellationException || failure is RecoverableTurnInterruptionException ||
                        failure.isProviderWriteOwnershipLost() || failure is TurnInvalidException ||
                        failure is TurnCancellingException || failure is TurnErrorAlreadyCommittedException ||
                        failure is MainTrackFrontierMismatchException || failure is RevertClockMismatchException ||
                        failure is TurnStoreException
                    ) throw failure
                    val reconciled = try {
                        reconcileAfterUnknownCommit(failure)
                    } catch (conflict: ManualCompactionReceiptConflictException) {
                        publishRejection(command, "SOURCE_CONFLICT", conflict.message ?: "Command ID conflict.")
                        return ManualCompactRunResult(parkAfterCompact = false, settledPending = false, resumed = false)
                    }
                    reconciled?.also { republishRecoveredHead() }
                        ?: throw RecoverableTurnInterruptionException(
                            "Manual compaction ${command.commandId} has no confirmed receipt; retaining the command.",
                            failure,
                        )
                }
                return ManualCompactRunResult(
                    parkAfterCompact = committed.receipt.executionFollowup != ManualCompactionFollowup.Continued,
                    settledPending = false,
                    resumed = committed.receipt.executionFollowup == ManualCompactionFollowup.Continued,
                )
            }

            var commitAttempted = false
            var committedResult: ManualCompactionCommitResult? = null
            val checkpoint: CheckpointCommit = { expected, commits, replayThrough, _ ->
                require(commits.count { it is CompactionPoint } == 1) { "Expected one manual checkpoint." }
                val headNow = storage.currentHead()
                if (headNow.revertClock != expected.revertClock) {
                    throw RevertClockMismatchException(expected.revertClock, headNow.revertClock)
                }
                val effectiveReplayThrough = replayThrough ?: maxOf(expected.mainTrackIndex, headNow.headIndex)
                val plannedIndex = effectiveReplayThrough + 1L
                val rewritten = commits.map { item ->
                    when (item) {
                        is CompactionPoint.Native -> item.copy(commandId = command.commandId)
                        is CompactionPoint.Summary -> item.copy(commandId = command.commandId)
                        is KodexAgentSettings -> when {
                            shouldPause -> item.copy(pausedThrough = plannedIndex)
                            shouldResume && item.pausedThrough != null -> item.copy(pausedThrough = null)
                            else -> item
                        }
                        else -> item
                    }
                }
                val settingsIncluded = rewritten.any { it is KodexAgentSettings }
                val trailingSettings = if (!settingsIncluded && (shouldPause || (shouldResume && preSettings.pausedThrough != null))) {
                    listOf(
                        preSettings.copy(
                            pausedThrough = if (shouldPause) plannedIndex else null,
                        ),
                    )
                } else emptyList()
                val batch = buildList<AgentCommit> {
                    addAll(deltaCommits)
                    addAll(rewritten)
                    addAll(trailingSettings)
                    if (shouldResume) add(Resume(resumeReason))
                }
                val cpIndex = batch.indexOfFirst { it is CompactionPoint }
                val sourceIds = if (cpIndex >= 0) mapOf(cpIndex to "control:${command.commandId}") else emptyMap()
                commitAttempted = true
                try {
                    val result = commitAtomicManualCompact(
                        expected = expected,
                        commits = batch,
                        replayThrough = effectiveReplayThrough,
                        outcome = ManualCompactionWriteOutcome.Compacted,
                        sourceEventIds = sourceIds,
                    )
                    committedResult = result
                    result.commitIndex ?: expected.mainTrackIndex
                } catch (failure: MainTrackFrontierMismatchException) {
                    if (failure.progressDrift && failure.actual == expected) {
                        commitAttempted = false
                    }
                    throw failure
                }
            }

            llm.reset()
            host.phase(TurnPhase.Compacting)
            try {
                val stepOutcome = try {
                    llm.compactManual(
                        settings = preSettings,
                        prefix = turnPrefix,
                        commandId = command.commandId,
                        checkpoint = checkpoint,
                        interruptedPending = frozenPending.isNotEmpty(),
                        settledPendingCommits = settledToolCommits,
                    )
                } catch (conflict: ManualCompactionReceiptConflictException) {
                    throw conflict
                } catch (failure: Exception) {
                    if (commitAttempted ||
                        failure is CancellationException ||
                        failure is RecoverableTurnInterruptionException ||
                        failure.isProviderWriteOwnershipLost() ||
                        failure is TurnInvalidException ||
                        failure is TurnCancellingException ||
                        failure is TurnErrorAlreadyCommittedException ||
                        failure is MainTrackFrontierMismatchException ||
                        failure is RevertClockMismatchException ||
                        failure is TurnStoreException
                    ) throw failure
                    val sanitized = failure.message?.replace("\u0000", "")?.trim()?.takeIf { it.isNotEmpty() }
                        ?: "no_safe_improvement"
                    ManualCompactionStepResult.Unchanged(sanitized)
                }

                val finalResult = when (stepOutcome) {
                    is ManualCompactionStepResult.Compacted -> {
                        committedResult ?: throw RecoverableTurnInterruptionException(
                            "Compaction ${command.commandId} returned Compacted without a confirmed receipt.",
                        )
                    }
                    is ManualCompactionStepResult.Unchanged -> {
                        val safeReason = stepOutcome.reason.replace("\u0000", "").trim().ifEmpty { "no_safe_improvement" }
                        val currentHead = storage.currentHead()
                        if (currentHead.revertClock != revertClock) {
                            throw RevertClockMismatchException(revertClock, currentHead.revertClock)
                        }
                        val effectiveReplayThrough = maxOf(frontier.mainTrackIndex, currentHead.headIndex)
                        val plannedIndex = effectiveReplayThrough + 1L
                        val needsResumeWrite = shouldResume &&
                            (preState is AgentState.Completed || preWasPaused || frozenPending.isNotEmpty())
                        val needsSettingsWrite = shouldPause || (needsResumeWrite && preSettings.pausedThrough != null)
                        val unchangedBatch = buildList<AgentCommit> {
                            addAll(deltaCommits)
                            if (needsSettingsWrite) {
                                add(preSettings.copy(pausedThrough = if (shouldPause) plannedIndex else null))
                            }
                            if (needsResumeWrite) {
                                add(Resume(resumeReason))
                            }
                        }
                        commitAttempted = true
                        commitAtomicManualCompact(
                            expected = frontier,
                            commits = unchangedBatch,
                            replayThrough = effectiveReplayThrough,
                            outcome = ManualCompactionWriteOutcome.Unchanged(safeReason),
                            sourceEventIds = emptyMap(),
                        ).also { committedResult = it }
                    }
                }
                if (finalResult.replayed) republishRecoveredHead()
                disableTerminalNotificationsBestEffort(terminalsToDisableNotify)
                return ManualCompactRunResult(
                    parkAfterCompact = finalResult.receipt.executionFollowup != ManualCompactionFollowup.Continued,
                    settledPending = frozenPending.isNotEmpty(),
                    resumed = finalResult.receipt.executionFollowup == ManualCompactionFollowup.Continued,
                )
            } catch (conflict: ManualCompactionReceiptConflictException) {
                publishRejection(command, "SOURCE_CONFLICT", conflict.message ?: "Command ID conflict.")
                return ManualCompactRunResult(parkAfterCompact = false, settledPending = false, resumed = false)
            } catch (failure: Exception) {
                if (failure is CancellationException || failure is RecoverableTurnInterruptionException ||
                    failure.isProviderWriteOwnershipLost() || failure is TurnInvalidException ||
                    failure is TurnCancellingException || failure is TurnErrorAlreadyCommittedException ||
                    failure is MainTrackFrontierMismatchException || failure is RevertClockMismatchException ||
                    failure is TurnStoreException
                ) throw failure
                val reconciled = if (commitAttempted) {
                    try {
                        reconcileAfterUnknownCommit(failure)
                    } catch (conflict: ManualCompactionReceiptConflictException) {
                        publishRejection(command, "SOURCE_CONFLICT", conflict.message ?: "Command ID conflict.")
                        return ManualCompactRunResult(parkAfterCompact = false, settledPending = false, resumed = false)
                    }
                } else null
                if (reconciled != null) {
                    republishRecoveredHead()
                    disableTerminalNotificationsBestEffort(terminalsToDisableNotify)
                    return ManualCompactRunResult(
                        parkAfterCompact = reconciled.receipt.executionFollowup != ManualCompactionFollowup.Continued,
                        settledPending = frozenPending.isNotEmpty(),
                        resumed = reconciled.receipt.executionFollowup == ManualCompactionFollowup.Continued,
                    )
                }
                throw RecoverableTurnInterruptionException(
                    "Manual compaction ${command.commandId} has no confirmed receipt; retaining the command.",
                    failure,
                )
            } finally {
                host.phase(TurnPhase.Running)
            }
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

        private suspend fun consumeSteer(events: List<AgentCommit.Steerable>): Long {
            val frontier = host.currentFrontier()
            val index = frontier.mainTrackIndex
            if (events.isEmpty()) return index
            check(index > 0) { "Steering requires initialized settings." }
            val currentSettings = storage.getLastCommitsIn(
                1L..index, setOf(CommitType.SnapshotLlmSettings), 1, frontier.revertClock,
            ).lastOrNull()?.commit as? KodexAgentSettings
            val commits = when (val state = storage.getStateAt(frontier.revertClock, index)) {
                is AgentState.ToolPending, is AgentState.AwaitPending -> error("Cannot steer while $state.")
                is AgentState.Completed -> {
                    val settings = currentSettings ?: error("No settings at $index.")
                    listOf(settings.copy(turnId = Uuid.generateV7().toString(), pausedThrough = null)) + events
                }
                else -> if (currentSettings?.pausedThrough != null) {
                    listOf(currentSettings.copy(turnId = Uuid.generateV7().toString(), pausedThrough = null)) + events
                } else events
            }
            return host.commit(frontier, commits)
        }

        private suspend fun runAutoMaintenanceAtSafepoint(
            point: AutoMaintenancePoint,
            budget: AutoMaintenanceBudget,
            incomingEvents: List<AgentCommit.Steerable> = emptyList(),
        ): Boolean {
            val mFrontier = host.currentFrontier()
            if (mFrontier.mainTrackIndex <= 0L) return false
            val mPos = storage.getStateAndPendingAt(mFrontier.revertClock, mFrontier.mainTrackIndex)
            if (mPos.state == AgentState.Empty ||
                mPos.state is AgentState.ToolPending ||
                mPos.state is AgentState.AwaitPending
            ) return false
            val mSettings = storage.getSettingsAtOrNull(mFrontier.mainTrackIndex) ?: return false
            if (mSettings.runner is AgentRunnerSettings.Acp) return false
            val outcome = try {
                llm.maintainContext(
                    settings = mSettings,
                    prefix = turnPrefix,
                    workspacePrefix = TurnContextPrefixSource(projection(waitForConnection = false)),
                    point = point,
                    budget = budget,
                    incomingEvents = incomingEvents,
                )
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure.isProviderWriteOwnershipLost() ||
                    failure is TurnInvalidException ||
                    failure is TurnCancellingException ||
                    failure is RecoverableTurnInterruptionException ||
                    failure is MainTrackFrontierMismatchException ||
                    failure is RevertClockMismatchException
                ) throw failure
                logger.debug(failure) {
                    "Automatic maintenance skipped at ${point.name} for agent $agentId."
                }
                AutoMaintenanceOutcome.NoOp
            }
            return outcome == AutoMaintenanceOutcome.Compacted
        }

        private suspend fun handleCompactControl(
            command: TurnControl.Compact,
            frontier: MainTrackFrontier,
            position: AgentStateAndPending,
        ): ManualCompactControlOutcome {
            val requestedIntent = command.resumeIntent()
            val existingReceipt = recoveryOperation {
                storage.getManualCompactionReceipt(agentId, command.commandId)
            }
            if (existingReceipt != null) {
                if (existingReceipt.resumeIntent != requestedIntent) {
                    isolatedControls = false
                    publishRejection(
                        command,
                        "SOURCE_CONFLICT",
                        "Manual compaction command '${command.commandId}' already settled with " +
                            "resumeIntent=${existingReceipt.resumeIntent.wireName}, requested=${requestedIntent.wireName}.",
                    )
                    return ManualCompactControlOutcome(handledCompact = false)
                }
                republishRecoveredHead()
                return ManualCompactControlOutcome(
                    handledCompact = false,
                    returnFromTurn = existingReceipt.executionFollowup != ManualCompactionFollowup.Continued,
                )
            }
            val currentHead = recoveryOperation { storage.currentHead() }
            if (currentHead.revertClock != frontier.revertClock) {
                throw RevertClockMismatchException(frontier.revertClock, currentHead.revertClock)
            }
            val legacy = recoveryOperation { storage.compactionReceipt(command.commandId, currentHead) }
            if (legacy.terminal != null) {
                republishRecoveredHead()
                return ManualCompactControlOutcome(handledCompact = false)
            }
            val eligible = recoveryOperation {
                storage.canManuallyCompact(position, frontier.revertClock, allowInterruptAndUnchanged = true)
            }
            if (!eligible) {
                throw RejectedControl("PRECONDITION_FAILED", "Cannot compact at the current revert clock.")
            }
            val handling = position.state.manualCompactionHandling()
            val compactResult = compactAt(command, position)
            isolatedControls = false
            return ManualCompactControlOutcome(
                handledCompact = true,
                clearDispatchTools = compactResult.settledPending ||
                    handling == ManualCompactionHandling.InterruptPendingAndCompact,
                interruptedWork = compactResult.resumed && (
                    compactResult.settledPending ||
                        handling == ManualCompactionHandling.InterruptPendingAndCompact
                    ),
                returnFromTurn = compactResult.parkAfterCompact,
            )
        }

        private suspend fun settleNonHeadCompactYieldIfNeeded(): Boolean {
            val postYieldFrontier = host.currentFrontier()
            val postYieldPosition = storage.getStateAndPendingAt(
                postYieldFrontier.revertClock, postYieldFrontier.mainTrackIndex,
            )
            val postYieldSnapshot = controls.refresh()
            val postYieldSelected = selectRunnable(
                postYieldPosition.state,
                postYieldPosition.pending,
                postYieldSnapshot,
                postYieldFrontier.revertClock,
            )
            if (postYieldPosition.state is AgentState.ToolPending &&
                postYieldSelected == null &&
                postYieldSnapshot.commands.any {
                    it is TurnControl.Compact &&
                        storage.isValidPendingManualCompact(it, postYieldFrontier)
                }
            ) {
                settleInterruptedTools(host, cleanup = false)
                return true
            }
            return false
        }

        private suspend fun advanceBoundTurn() {
            var beforeInputs: Long? = null
            // Keep the grant only for this provider-produced batch, including a rejected Revert.
            var dispatchTools: KodexToolRuntime? = null
            var obligation = ContinuationObligation.None
            var pendingSampling: SamplingContinuation? = null
            var noProgress = 0
            var lastNoProgressFact: NoProgressFact? = null
            var autoOriginKey = "initial"
            val autoMaintenanceBudgets = mutableMapOf<Pair<RevertClock, String>, AutoMaintenanceBudget>()
            var lastFinalMaintainedKey: String? = null

            fun budgetFor(revertClock: RevertClock, originKey: String): AutoMaintenanceBudget =
                autoMaintenanceBudgets.getOrPut(revertClock to originKey) { AutoMaintenanceBudget() }

            suspend fun abandonPendingSampling() {
                val active = pendingSampling ?: return
                pendingSampling = null
                withContext(NonCancellable) {
                    runCatching { llm.abandonSampling(active) }
                }
            }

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
                        storage.hasValidPreemptingHead(refreshedAfter.commands, afterFrontier, admission)
                    RequestFinish.Finish, RequestFinish.Skipped, RequestFinish.YieldedAfterWait -> false
                }
                if (hasActionable && fact != lastNoProgressFact) {
                    lastNoProgressFact = fact
                    return
                }
                lastNoProgressFact = fact
                check(++noProgress < 8) { "Provider made no progress after repeated continuations." }
            }

            try {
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
                    abandonPendingSampling()
                    val rawEntry = selected.entry
                    if (rawEntry is QueuedControlEntry.Corrupted) {
                        controls.isolateCorrupted(rawEntry, snapshot.version, selected.index)
                        noProgress = 0
                        lastNoProgressFact = null
                        continue
                    }
                    val entry = rawEntry as QueuedControlEntry.Valid
                    val command = entry.control
                    val validRevertClock = command.targetRevertClock == null || command.targetRevertClock == frontier.revertClock
                    val resumeSourceId = (command as? TurnControl.Resume)?.sourceId(entry)
                    if (validRevertClock && resumeSourceId != null &&
                        recoverSource(entry, snapshot.version, frontier.revertClock, resumeSourceId)
                    ) continue
                    if (command !is TurnControl.ReconfigureExecution && command !is TurnControl.Compact &&
                        command !is TurnControl.ProgressNote
                    ) isolatedControls = false
                    if (command is TurnControl.ProgressNote && !validRevertClock) {
                        noProgress = 0
                        lastNoProgressFact = null
                        controls.ackExact(entry, snapshot.version, refreshOnSuccess = false) {}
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
                    if (command is TurnControl.Revert && command.targetRevertClock.value < Long.MAX_VALUE &&
                        frontier.revertClock.value == command.targetRevertClock.value + 1 &&
                        receiptId in recoveryOperation { storage.findCommittedSourceEventIds(setOf(receiptId), frontier.revertClock) }
                    ) {
                        isolatedControls = false
                        val retirement = captureRetirement()
                        try {
                            executionReconfigureHooks.onEnvironmentReverted(agentId)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (failure: Exception) {
                            logger.warn(failure) { "Post-revert recovery terminal credential revocation failed for agent $agentId." }
                        }
                        retirement.retire()
                        store.publishHead(agentId, storage.currentHead())
                        store.pruneControls(agentId, command.targetRevertClock)
                        release.wakeEvenIfIdle = command.resume
                        release.parked = true
                        return
                    }
                    val steerSourceId = (command as? TurnControl.Steer)?.sourceId(entry)
                    // A bodyless revocation wakeup asks us to review the *current* wait. A prior
                    // receipt at the same event address must not swallow it.
                    val reviewWakeup = if (validRevertClock && command is TurnControl.Steer && command.occurredEvent == null) {
                        (command.events.singleOrNull() as? Work.Event.DynamicEventObserved)
                            ?.takeIf { it.notice.isEmpty() && it.payload == null }?.eventId
                    } else null
                    if (validRevertClock && reviewWakeup == null && steerSourceId != null &&
                        recoverSource(entry, snapshot.version, frontier.revertClock, steerSourceId)
                    ) {
                        continue
                    }
                    val builtinListenerEventId = reviewWakeup ?: if (validRevertClock && command is TurnControl.Steer) {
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
                    val liveSteer = if (validRevertClock && command is TurnControl.Steer) {
                        storage.liveSubagentAskSteer(command)
                    } else null
                    val containsObjectiveEvent = liveSteer.containsObjectiveEventSteer()
                    // Objective events persist durably without requiring a provider first.
                    var steerPreflightYielded = false
                    val unavailable = try {
                        if (liveSteer != null && liveSteer.events.isNotEmpty() &&
                            frontier.mainTrackIndex > 0 && !containsObjectiveEvent
                        ) {
                            steerPreflightYielded = llm.beforeConsumeSteer(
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
                    // The selected wrapper stays in the queue until the outcome is known.
                    noProgress = 0
                    lastNoProgressFact = null
                    if (command is TurnControl.AwaitTimeout) {
                        if (!command.matchesActiveAwait(phase, frontier)) {
                            controls.ackExact(entry, snapshot.version) {}
                            continue
                        }
                    } else if (!validRevertClock) {
                        if (command !is TurnControl.ReconfigureExecution) isolatedControls = false
                        report(command, "REVERT_CLOCK_MISMATCH",
                            "Revert clock mismatch: expected ${command.targetRevertClock?.value}, actual ${frontier.revertClock.value}.")
                        controls.ackExact(entry, snapshot.version) {}
                        continue
                    }
                    observation?.command(command, command is TurnControl.Resume && command.interruptedAtIndex != null)
                    var reverted = false
                    var switchReceipt: ReconfigureReceipt? = null
                    var committedResumeSource: String? = null
                    var acknowledge = true
                    try {
                        if (unavailable != null) throw unavailable
                        when (command) {
                            is TurnControl.Steer -> {
                                val steerOriginKey = "steer:${command.commandId}"
                                val steerFrontier = if (liveSteer != null && liveSteer.events.isNotEmpty() &&
                                    frontier.mainTrackIndex > 0L &&
                                    phase !is AgentState.ToolPending &&
                                    phase !is AgentState.AwaitPending
                                ) {
                                    runAutoMaintenanceAtSafepoint(
                                        point = AutoMaintenancePoint.BeforeConsumeSteer,
                                        budget = budgetFor(frontier.revertClock, steerOriginKey),
                                        incomingEvents = liveSteer.events,
                                    )
                                    host.currentFrontier()
                                } else frontier
                                val outcome = handleSteerCommand(
                                    command, steerFrontier, phase, liveSteer, steerSourceId,
                                    builtinListenerEventId != null, selected.hasDeferredProgressNote,
                                )
                                autoOriginKey = steerOriginKey
                                lastFinalMaintainedKey = null
                                acknowledge = outcome.acknowledge
                                if (outcome.clearDispatchTools) dispatchTools = null
                                if (beforeInputs == null && outcome.beforeInputs != null) beforeInputs = outcome.beforeInputs
                                if (outcome.settledWork) obligation = ContinuationObligation.SettledWork
                                continue
                            }
                            is TurnControl.AwaitTimeout -> {
                                val anchor = command.anchor as? AwaitTimeoutAnchor.Builtin
                                    ?: error("Only builtin timeouts match active waits.")
                                check(phase is AgentState.AwaitPending)
                                settleAwaits(phase.events.filter { it.callId == anchor.callId }, dependencies.clock.now()) { true }
                                dispatchTools = null
                                obligation = ContinuationObligation.SettledWork
                                continue
                            }
                            is TurnControl.Resume -> {
                                committedResumeSource = handleResumeCommand(
                                    command, frontier, phase, position.stateCommit, resumeSourceId,
                                )
                                if (command.reason != ResumeReason.Recovery) {
                                    autoOriginKey = "resume:${command.commandId}"
                                    lastFinalMaintainedKey = null
                                }
                                dispatchTools = null
                                continue
                            }
                            is TurnControl.Compact -> {
                                val compactOutcome = handleCompactControl(command, frontier, position)
                                if (compactOutcome.handledCompact) {
                                    autoOriginKey = "compact:${command.commandId}"
                                    lastFinalMaintainedKey = null
                                }
                                if (compactOutcome.clearDispatchTools) dispatchTools = null
                                if (compactOutcome.interruptedWork) obligation = ContinuationObligation.InterruptedWork
                                if (compactOutcome.returnFromTurn) {
                                    release.parked = true
                                    release.wakeEvenIfIdle = false
                                    return
                                }
                                continue
                            }
                            is TurnControl.ReconfigureExecution -> {
                                val retirement = (executionReconfigureHooks as? AcpRetirementSource)?.captureRetirement(agentId)
                                val outcome = reconfigure(command, frontier)
                                if (outcome is ReconfigureOutcome.Retry) {
                                    acknowledge = false
                                    continue
                                }
                                val receipt = (outcome as ReconfigureOutcome.Handled).receipt
                                switchReceipt = receipt
                                val completion = completeReconfigureExecution(
                                    entry, snapshot.version, command, frontier, receipt, retirement,
                                )
                                autoOriginKey = "switch:${command.commandId}"
                                lastFinalMaintainedKey = null
                                acknowledge = completion.acknowledge
                                if (completion.clearDispatchTools) dispatchTools = null
                                if (completion.settledWork) obligation = ContinuationObligation.SettledWork
                                if (completion.returnFromTurn) return
                                continue
                            }
                            is TurnControl.ProgressNote -> {
                                host.commitProgressNote(command)
                                continue
                            }
                            is TurnControl.Revert -> {
                                handleRevertCommand(command, frontier) {
                                    resetObligations(resetNoProgress = true)
                                    autoMaintenanceBudgets.clear()
                                    autoOriginKey = "initial"
                                    lastFinalMaintainedKey = null
                                    reverted = true
                                }
                                return
                            }
                        }
                    } catch (rejection: RejectedControl) {
                        acknowledge = false
                        if (switchReceipt != null) throw rejection
                        val message = rejection.displayMessage()
                        if (command is TurnControl.Steer || command is TurnControl.Resume && rejection.code != "PRECONDITION_FAILED") {
                            val confirmed = failActiveTurn(
                                host, command.commandId, "turn", rejection.code, message,
                                cleanup = false,
                                rejectedSteerId = steerSourceId,
                            )
                            if (command is TurnControl.Resume) acknowledge = true
                            else if (confirmed != null) ackSource(entry, snapshot.version, frontier.revertClock, confirmed)
                            return
                        }
                        if (command !is TurnControl.ReconfigureExecution && !rejection.unavailable) isolatedControls = false
                        if (command is TurnControl.ReconfigureExecution && rejection.unavailable) {
                            ackUnavailableReconfigureRejection(
                                entry, snapshot.version, command, frontier.revertClock, rejection,
                            )
                            continue
                        }
                        report(command, rejection.code, message, rejection)
                        acknowledge = true
                        continue
                    } catch (conflict: DuplicateSourceEventException) {
                        acknowledge = false
                        if (switchReceipt != null) throw conflict
                        val rejection = RejectedControl(
                            "SOURCE_CONFLICT",
                            conflict.message?.takeIf { it.isNotBlank() } ?: "Command ID already belongs to another control.",
                            conflict,
                        )
                        if (command !is TurnControl.ReconfigureExecution) isolatedControls = false
                        report(command, rejection.code, rejection.displayMessage(), rejection)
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
                            acknowledgeHandledControl(
                                entry, snapshot.version, frontier.revertClock, command, committedResumeSource, switchReceipt,
                            )
                        }
                    }
                }

                if (phase is AgentState.ToolPending) {
                    abandonPendingSampling()
                    val batch = dispatchTools
                    if (batch != null) {
                        host.phase(TurnPhase.ExecuteTool)
                        val dispatchOutcome = batch.handlePendingTools()
                        host.phase(TurnPhase.Running)
                        noProgress = 0
                        lastNoProgressFact = null
                        when (dispatchOutcome) {
                            ToolDispatchOutcome.YieldedForControl -> {
                                if (settleNonHeadCompactYieldIfNeeded()) {
                                    dispatchTools = null
                                    obligation = ContinuationObligation.InterruptedWork
                                }
                                continue
                            }
                            ToolDispatchOutcome.BatchCompleted -> {
                                dispatchTools = null
                                val afterToolsFrontier = host.currentFrontier()
                                val afterToolsPhase = storage.getStateAt(afterToolsFrontier.revertClock, afterToolsFrontier.mainTrackIndex)
                                when (afterToolsPhase) {
                                    is AgentState.AwaitPending -> resetObligations(resetNoProgress = true)
                                    is AgentState.ToolPending -> Unit // Non-local pending remains without permission; cleared on next loop.
                                    else -> {
                                        obligation = ContinuationObligation.SettledWork
                                        runAutoMaintenanceAtSafepoint(
                                            AutoMaintenancePoint.AfterWorkSettled,
                                            budgetFor(afterToolsFrontier.revertClock, autoOriginKey),
                                        )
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
                    val paused = isResumePausedAt(position.stateCommit?.commitIndex, settings.pausedThrough)
                    val resumeEval = storage.continuationAt(frontier, settings, position.stateCommit)
                    val unconsumedResume = resumeEval.unconsumedResume
                    if ((paused && beforeInputs == null) || resumeEval.shouldPark(beforeInputs)) {
                        abandonPendingSampling()
                        val parkSnapshot = controls.refresh()
                        if (selectRunnable(phase, position.pending, parkSnapshot, frontier.revertClock) == null &&
                            finishIfIdle(parkSnapshot.version, notifyCompleted = false, preserveSealedStream = true)
                        ) {
                            release.parked = true
                            return
                        }
                        controls.refresh()
                        continue
                    }
                    val refreshed = controls.refresh()
                    if (selectRunnable(phase, position.pending, refreshed, frontier.revertClock) != null) {
                        abandonPendingSampling()
                        continue
                    }
                    if (host.currentFrontier() != frontier) {
                        abandonPendingSampling()
                        continue
                    }
                    val resolvedObligation = when {
                        obligation == ContinuationObligation.InterruptedWork -> ContinuationObligation.InterruptedWork
                        resumeEval.unfinishedDispatch -> ContinuationObligation.InterruptedWork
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
                    val activeContinuation = pendingSampling
                    pendingSampling = null
                    val activeBudget = budgetFor(before.revertClock, autoOriginKey)
                    val outcome = llm.requestLlmStep(
                        settings, turn, turnPrefix, TurnContextPrefixSource(projection(waitForConnection = true)),
                        continuation = activeContinuation,
                        budget = activeBudget,
                    )
                    if (outcome is SamplingOutcome.Yield) {
                        if (!outcome.attempted) ranTurn = previouslyRanTurn
                        host.phase(TurnPhase.Running)
                        pendingSampling = outcome.continuation
                        val delayMs = outcome.retryDelayMs
                        if (delayMs != null && delayMs > 0L && host.awaitDelayOrPreempt(delayMs)) {
                            abandonPendingSampling()
                        }
                        if (outcome.continuation == null) {
                            val after = host.currentFrontier()
                            val nextPosition = storage.getStateAndPendingAt(after.revertClock, after.mainTrackIndex)
                            recordNoProgressCheck(
                                RequestFinish.Deferred, progress = false, after, nextPosition.state,
                                nextPosition.pending, controls.refresh(),
                            )
                        } else {
                            noProgress = 0
                            lastNoProgressFact = null
                        }
                        continue
                    }
                    val response = (outcome as SamplingOutcome.Finished).response
                    val result = response.finish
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
                    val batch = response.batch
                    dispatchTools = if (batch != null && nextPosition.pending == batch.originalBatch &&
                        (result == RequestFinish.Continue || result == RequestFinish.Finish) &&
                        after.mainTrackIndex > before.mainTrackIndex &&
                        next is AgentState.ToolPending &&
                        next.events.any { it is PendingToolCall && it !is PendingAwaitRecord }
                    ) toolBatch(batch, after) else null
                    if (result == RequestFinish.Continue || result == RequestFinish.Finish) {
                        beforeInputs = null
                        obligation = if (result == RequestFinish.Continue && next.canRequestLlm) {
                            ContinuationObligation.InterruptedWork
                        } else ContinuationObligation.None
                    }
                    if (next is AgentState.Completed) {
                        val finalKey = "${after.revertClock.value}:${after.mainTrackIndex}"
                        if (lastFinalMaintainedKey != finalKey) {
                            lastFinalMaintainedKey = finalKey
                            runAutoMaintenanceAtSafepoint(
                                AutoMaintenancePoint.BeforeExitAfterFinal,
                                budgetFor(after.revertClock, autoOriginKey),
                            )
                        }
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
                    abandonPendingSampling()
                    settleAwaits(phase.events, dependencies.clock.now()) { false }
                    dispatchTools = null
                    obligation = ContinuationObligation.SettledWork
                    noProgress = 0
                    lastNoProgressFact = null
                    runAutoMaintenanceAtSafepoint(
                        AutoMaintenancePoint.AfterWorkSettled,
                        budgetFor(frontier.revertClock, autoOriginKey),
                    )
                    continue
                }

                abandonPendingSampling()
                if (phase is AgentState.Completed) {
                    val finalKey = "${frontier.revertClock.value}:${frontier.mainTrackIndex}"
                    if (lastFinalMaintainedKey != finalKey) {
                        lastFinalMaintainedKey = finalKey
                        runAutoMaintenanceAtSafepoint(
                            AutoMaintenancePoint.BeforeExitAfterFinal,
                            budgetFor(frontier.revertClock, autoOriginKey),
                        )
                    }
                }
                val parkPaused = phase.canRequestLlm && frontier.mainTrackIndex > 0L &&
                    isResumePausedAt(
                        position.stateCommit?.commitIndex,
                        storage.getSettingsAtOrNull(frontier.mainTrackIndex)?.pausedThrough,
                    )
                if (!phase.canPark && !parkPaused && phase != AgentState.Empty && ranTurn) {
                    error("Execution cannot park in phase $phase.")
                }
                if (finishIfIdle(
                        snapshot.version,
                        notifyCompleted = phase is AgentState.Completed.Success,
                        preserveSealedStream = phase is AgentState.Completed.Success || phase is AgentState.AwaitPending || parkPaused,
                    )
                ) {
                    release.parked = phase is AgentState.AwaitPending || phase is AgentState.Completed.Failure || parkPaused
                    return
                }
                controls.refresh()
                }
            } finally {
                abandonPendingSampling()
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
            val selected = selectRunnable(
                currentPosition.state,
                currentPosition.pending,
                refreshed,
                currentFrontier.revertClock,
            )
            if (selected != null) {
                val compact = (selected.entry as? QueuedControlEntry.Valid)?.control as? TurnControl.Compact
                return compact == null || storage.isValidPendingManualCompact(compact, currentFrontier)
            }
            return refreshed.commands.any {
                it is TurnControl.Compact && storage.isValidPendingManualCompact(it, currentFrontier)
            }
        }

        // Only the current execution position can authorize a resume, never an older request.
        private suspend fun resumeAt(frontier: MainTrackFrontier): Resume? {
            val stateCommit = storage.getStateAndPendingAt(frontier.revertClock, frontier.mainTrackIndex)
                .takeIf { it.state == AgentState.Resuming }?.stateCommit ?: return null
            val resume = stateCommit.commit as? Resume ?: return null
            val settings = storage.getSettingsAtOrNull(frontier.mainTrackIndex) ?: return resume
            if (isResumePausedAt(stateCommit.commitIndex, settings.pausedThrough)) return null
            return storage.continuationAt(frontier, settings, stateCommit).unconsumedResume
        }

        private fun TurnControl?.containsObjectiveEventSteer(): Boolean =
            this is TurnControl.Steer && events.any {
                it is StableScriptRunExitedEvent || it is StableSubagentCompletedEvent || it is StableSubagentAskEvent ||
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
        ): Set<ScriptRunRef> {
            val batchDeadline = TimeSource.Monotonic.markNow() + TerminalObservationBatchBudgetMillis.milliseconds
            val prepared = events.filterIsInstance<PendingSpawnTerminalAwait>().associateWith { pending ->
                host.requireActiveTurn()
                spawnTerminalClient.observeTerminalWithBudget(
                    pending.terminalId, pending.arguments, pending.startedAt, batchDeadline, timedOut(pending),
                )
            }
            val exits = if (prepared.isEmpty()) emptyMap() else recoveryOperation {
                val revertClock = host.currentFrontier().revertClock
                controls.refresh().terminalExits(revertClock, inboundOccurred)
            }
            fun resolve(record: PendingSpawnTerminalAwait, outcome: EventOutcome?): StableSpawnTerminal {
                if (outcome is EventOutcome.Retired) return record.retired(outcome)
                val exit = outcome.terminalExit()?.takeIf { it.terminalId == record.terminalId } ?: exits[record.terminalId]
                return prepared.getValue(record).awaitCommit(record, dependencies.clock, exit, outcome is EventOutcome.TimedOut)
            }
            if (storage is DynamicEventAgentStorage) {
                val nonNotifyRunning = mutableListOf<ScriptRunRef>()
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
                                if (outcome !is EventOutcome.Retired && !record.arguments.notifyOnExit && !output?.value.isFinalExit) {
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

            val settled = mutableSetOf<ScriptRunRef>()
            for (pending in events) {
                when (pending) {
                    is PendingAwait -> host.settlePending(
                        pending,
                        StableAwait(
                            pending.callId,
                            pending.itemId,
                            pending.arguments,
                            StableAwaitEventResult.Output(
                                pending.localOutcome(inboundOccurred)?.awaitOutput(now) ?: when {
                                    timedOut(pending) -> AwaitEventOutput(now, timedOut = true)
                                    else -> AwaitEventOutput(
                                        now,
                                        interrupted = true,
                                        eventIds = if (preserveInterruptedTargets) pending.arguments.eventIds else null,
                                    )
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

        private suspend fun prefetchSpawnTerminalsForReconfigure(
            pending: List<PendingSpawnTerminalAwait>,
        ): Map<PendingSpawnTerminalAwait, TerminalObservation> {
            if (pending.isEmpty()) return emptyMap()
            val batchDeadline = TimeSource.Monotonic.markNow() + TerminalObservationBatchBudgetMillis.milliseconds
            return pending.associateWith { record ->
                host.requireActiveTurn()
                spawnTerminalClient.observeTerminalWithBudget(
                    record.terminalId, record.arguments, record.startedAt, batchDeadline,
                ).also { observation ->
                    observation.error?.let { failure ->
                        logger.warn(failure) {
                            "Could not snapshot terminal ${record.terminalId.value} while interrupting await for reconfigure."
                        }
                    }
                }
            }
        }

        private fun resolveSpawnTerminalSettlementForReconfigure(
            record: PendingSpawnTerminalAwait,
            observation: TerminalObservation,
            exit: DynamicEventBody.ScriptRunExited?,
        ): StableSpawnTerminal {
            val unknownMessage = "等待已中断，终端状态未知"
            val output = observation.output(dependencies.clock, exit)
            val result = if (output == null ||
                (output.value.status == TerminalExecutionStatus.Running && !observation.hasRunningSample)
            ) {
                StableSpawnTerminalResult.Failure(unknownMessage)
            } else {
                output
            }
            return StableSpawnTerminal(
                record.callId,
                record.itemId,
                record.arguments,
                result,
            )
        }

        private suspend fun disableTerminalNotificationsBestEffort(terminals: List<ScriptRunRef>) {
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

        private suspend fun finishIdle(
            expectedControlsVersion: Long,
            preserveSealedStream: Boolean = false,
            onConfirmed: suspend () -> Unit,
        ): Boolean = withContext(NonCancellable) {
            val attempt = CompletableDeferred<Boolean>()
            var confirmed = false
            release.finishResult = attempt
            try {
                val done = store.finishTurnIfIdle(agentId, leaseId, expectedControlsVersion, preserveSealedStream)
                if (done) {
                    confirmed = true
                    release.released = true
                    attempt.complete(true)
                    onConfirmed()
                }
                done
            } finally {
                if (!confirmed) {
                    release.finishResult = null
                    attempt.complete(false)
                }
            }
        }

        private suspend fun finishIfIdle(
            expectedControlsVersion: Long,
            notifyCompleted: Boolean,
            preserveSealedStream: Boolean = false,
        ): Boolean = finishIdle(expectedControlsVersion, preserveSealedStream) {
            closePgTurnBestEffort(release.boundTurnClock, leaseId)
            if (notifyCompleted) {
                release.completedNotified = true
                notifyTurnCompletedBestEffort(leaseId)
            }
        }

        private suspend fun stillNeedsResume(command: TurnControl.Resume, frontier: MainTrackFrontier): Boolean {
            val since = command.interruptedAtIndex ?: return true
            if (since > frontier.mainTrackIndex) return false
            val position = storage.getStateAndPendingAt(frontier.revertClock, frontier.mainTrackIndex)
            val settings = if (frontier.mainTrackIndex > 0L) {
                storage.getSettingsAtOrNull(frontier.mainTrackIndex)
            } else null
            if (isResumePausedAt(position.stateCommit?.commitIndex, settings?.pausedThrough)) return false
            return storage.getLastCommitsIn(
                since..frontier.mainTrackIndex, setOf(CommitType.AssistantMessageFinal, CommitType.CompactionPoint, CommitType.CompletedSuccess, CommitType.CompletedFailure), limit = 1,
                expectedRevertClock = frontier.revertClock,
            ).isEmpty()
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

        private fun RejectedControl.displayMessage(): String {
            val detail = message?.takeIf { it.isNotBlank() }
            val causeMessage = cause?.failureMessage()?.takeIf { it.isNotBlank() && it != detail }
            return listOfNotNull(detail, causeMessage).joinToString(" ").ifBlank { failureMessage() }
        }

        private suspend fun publishRejectionBestEffort(command: TurnControl, code: String, message: String) {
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
            } catch (e: Exception) {
                if (e.isProviderWriteOwnershipLost()) throw e
                logger.warn(e) {
                    "Failed to publish live turn error after acknowledging rejected control ${command.commandId} ($code) on agent $agentId."
                }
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
                if (command is TurnControl.ReconfigureExecution) throw RecoverableTurnInterruptionException(
                    "Could not publish rejection for ${command.commandId}; retaining command.", e,
                )
                logger.warn(e) {
                    "Failed to publish live turn error for rejected control ${command.commandId} ($code) on agent $agentId."
                }
            }
        }

        private fun QueuedControlEntry.Valid.deliverySourceId(): String? = deliveryId?.let { "control-delivery:$it" }

        private fun TurnControl.Steer.sourceId(entry: QueuedControlEntry.Valid): String =
            sourceEventId ?: entry.deliverySourceId() ?: "control:$commandId"

        private fun TurnControl.Resume.sourceId(entry: QueuedControlEntry.Valid): String? =
            if (interruptedAtIndex == null) entry.deliverySourceId() else null

        private suspend fun recoverSource(
            entry: QueuedControlEntry.Valid, version: Long, revertClock: RevertClock, sourceId: String,
        ): Boolean {
            if (sourceId !in recoveryOperation { storage.findCommittedSourceEventIds(setOf(sourceId), revertClock) }) return false
            republishRecoveredHead()
            ackSource(entry, version, revertClock, sourceId)
            return true
        }

        private suspend fun ackSource(
            entry: QueuedControlEntry.Valid, version: Long, revertClock: RevertClock, sourceId: String,
        ) = recoveryOperation {
            controls.ackExact(entry, version) {
                check(sourceId in storage.findCommittedSourceEventIds(setOf(sourceId), revertClock))
            }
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
            terminalsToDisableNotify: MutableList<ScriptRunRef>,
        ): List<AgentCommit> {
            val starts = storage.bindingStarts(frontier, pending)
            val batchDeadline = TimeSource.Monotonic.markNow() + TerminalObservationBatchBudgetMillis.milliseconds
            val observations = mutableMapOf<PendingRecord, TerminalObservation>()
            for (record in pending) {
                val observed = when (record) {
                    is PendingSpawnTerminal -> spawnTerminalClient.observeBinding(
                        record, starts[record] ?: continue, closing = true, batchDeadline = batchDeadline,
                    )
                    is PendingSpawnTerminalAwait -> spawnTerminalClient.observeTerminalWithBudget(
                        record.terminalId, record.arguments, record.startedAt, batchDeadline,
                    )
                    else -> continue
                }
                observations[record] = observed
            }
            val exits = snapshot.terminalExits(frontier.revertClock).toMutableMap()
            if (observations.isNotEmpty()) {
                exits += recoveryOperation { controls.refresh() }.terminalExits(frontier.revertClock)
                val missing = observations.values.filter {
                    !it.decision.isExited &&
                        it.decision !is BoundTerminalRecoveryResult.UnknownOutcome && it.ref !in exits
                }.mapTo(mutableSetOf()) { it.ref }
                if (storage is DynamicEventAgentStorage && missing.isNotEmpty()) {
                    for ((ref, fact) in recoveryOperation { storage.readTerminalExits(missing) }) {
                        fact.terminalExit()?.takeIf { it.terminalId == ref }?.let { exits[ref] = it }
                    }
                }
            }
            return pending.mapNotNull { record ->
                val observed = observations[record] ?: return@mapNotNull record.settleInterrupted(
                    "tool execution interrupted before completion",
                )
                val call = record as PendingToolCall
                val decision = observed.decision
                val result = when {
                    decision is BoundTerminalRecoveryResult.UnknownOutcome ->
                        StableSpawnTerminalResult.Failure(decision.message)
                    decision.isExited ->
                        checkNotNull(observed.output(dependencies.clock, null))
                    else -> {
                        val output = observed.output(dependencies.clock, exits[observed.ref])
                        if (output != null && output.value.isFinalExit) output else {
                            observed.error?.let {
                                logger.warn(it) { "Could not snapshot interrupted terminal ${observed.ref.value}." }
                            }
                            if (!observed.arguments.notifyOnExit) terminalsToDisableNotify += observed.ref
                            if (record is PendingSpawnTerminalAwait) {
                                return@mapNotNull record.settleInterrupted("tool execution interrupted before completion")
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
            version: Long,
            committedIds: Set<String>,
        ) {
            // Each confirmed FIFO removal shifts later indices by one. Never predict past a conflict.
            var removed: Int? = 0
            for ((entry, note) in notes) {
                if ("control:${note.commandId}" !in committedIds) continue
                runCatching {
                    val latest = current()
                    removed = removed?.takeUnless { latest.version > version + it }
                    val shift = removed
                    val candidate: QueuedControlEntry.Valid
                    val expectedVersion: Long
                    if (shift != null) {
                        candidate = entry.copy(index = entry.index - shift)
                        expectedVersion = version + shift
                    } else {
                        candidate = latest.entries.firstOrNull {
                            it is QueuedControlEntry.Valid && it.rawToken == entry.rawToken && it.control == note
                        } as? QueuedControlEntry.Valid ?: return@runCatching
                        expectedVersion = latest.version
                    }
                    when (ackExact(candidate, expectedVersion, refreshOnSuccess = false) { removed = null }) {
                        ExactAckOutcome.NotFound -> removed = null
                        ExactAckOutcome.ConfirmedRemoved -> {
                            removed = removed?.plus(1)
                            if (removed == null) refresh()
                        }
                    }
                }.onFailure { failure ->
                    removed = null
                    if (failure is CancellationException) throw failure
                    logger.warn(failure) {
                        "Could not ack flushed ProgressNote ${note.commandId} after Completed.Failure."
                    }
                }
            }
        }

        private suspend fun failActiveTurn(
            host: TurnOwner,
            commandId: String,
            kind: String,
            code: String,
            message: String,
            cleanup: Boolean,
            allowStoppedTurn: Boolean = false,
            handoff: Boolean = false,
            abortReason: TurnAbortReason? = null,
            rejectedSteerId: String? = null,
            cancellationTurn: TurnState.Active? = null,
        ): String? {
            require(rejectedSteerId == null || abortReason == null)
            require(abortReason == null || cancellationTurn?.phase is TurnPhase.Cancelling)
            val view = host.Settlement(cleanup, allowStoppedTurn)
            val initial = recoveryOperation { view.currentFrontier() }
            var frontier = initial
            var settledSteerId: String? = null
            while (true) {
                val snapshot = recoveryOperation { controls.refresh() }
                val notes = snapshot.entries.mapNotNull { raw ->
                    val valid = raw as? QueuedControlEntry.Valid ?: return@mapNotNull null
                    val note = valid.control as? TurnControl.ProgressNote ?: return@mapNotNull null
                    if (note.targetRevertClock == frontier.revertClock) valid to note else null
                }
                val receiptIds = notes.mapTo(mutableSetOf(frontier.failureReceipt)) { "control:${it.second.commandId}" }
                if (rejectedSteerId != null) receiptIds += rejectedSteerId
                val committedIds = recoveryOperation {
                    storage.findCommittedSourceEventIds(receiptIds, frontier.revertClock)
                }
                val committedSteer = rejectedSteerId?.takeIf { it in committedIds }
                if (frontier.failureReceipt in committedIds || committedSteer != null) {
                    controls.ackFailureNotes(notes, snapshot.version, committedIds)
                    republishRecoveredHead()
                    return committedSteer
                }
                val position = recoveryOperation {
                    storage.getStateAndPendingAt(frontier.revertClock, frontier.mainTrackIndex)
                }
                if (frontier != initial && position.state is AgentState.Completed &&
                    (position.stateCommit?.commitIndex ?: 0L) > initial.mainTrackIndex
                ) {
                    republishRecoveredHead()
                    return null
                }
                if (abortReason != null && cancellationTurn != null) {
                    val lowerBound = cancellationTurn.workBoundary?.successLowerBoundFor(frontier.revertClock)
                    val successIndex = position.stateCommit?.commitIndex
                    if (position.state is AgentState.Completed.Success &&
                        lowerBound != null &&
                        successIndex != null &&
                        successIndex > lowerBound
                    ) {
                        val live = recoveryOperation { store.getTurnState(agentId) } as? TurnState.Active
                        if (live?.leaseId != leaseId || live.turnClock != frontier.turnClock) throw TurnOwnershipLost()
                        republishRecoveredHead()
                        return null
                    }
                }
                val terminalsToDisableNotify = mutableListOf<ScriptRunRef>()
                val failedTools = interruptedToolCommits(
                    frontier, position.pending, snapshot, controls, terminalsToDisableNotify,
                )
                val active = if (handoff) recoveryOperation {
                    storage.interruptedContinuation(frontier)
                } else null
                val retirement = if (active != null) captureRetirement() else null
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
                    if (active != null) add(active)
                    if (abortReason != null) {
                        add(IndexEvent.Steer.TurnAborted(abortReason, message))
                    } else {
                        if (rejectedSteerId != null) sourceEventIds[size] = rejectedSteerId
                        add(IndexEvent.NoSteer.FailureNotice(message))
                    }
                    sourceEventIds[size] = frontier.failureReceipt
                    add(Completed.Failure(message, abortReason))
                }
                val live = recoveryOperation { store.getTurnState(agentId) } as? TurnState.Active
                if (live?.leaseId != leaseId || live.turnClock != frontier.turnClock) throw TurnOwnershipLost()
                val stopping = live.phase as? TurnPhase.Cancelling
                if (abortReason == null && stopping != null) {
                    if (!cleanup) throw TurnStopRequested()
                    settleCancellation(host, live, stopping.reason)
                    return null
                }
                var recoveredIds: Set<String>? = null
                val receipt = try {
                    view.commitFailureBatch(
                        expected = frontier,
                        commits = commits,
                        sourceEventIds = sourceEventIds,
                    ).also { recoveryProgress() }
                } catch (failure: Exception) {
                    if (failure !is RecoverableTurnInterruptionException) failure.propagateRecoveryFence()
                    if (failure is DuplicateSourceEventException && failure.sourceEventId == frontier.failureReceipt) {
                        throw failure
                    }
                    currentCoroutineContext().ensureActive()
                    // Recheck ownership before reconciling a lost write reply. A newer index alone
                    // proves neither that our batch landed nor that its pending records still apply.
                    val latest = recoveryOperation { view.currentFrontier() }
                    val confirmed = recoveryOperation {
                        storage.findCommittedSourceEventIds(receiptIds, frontier.revertClock)
                    }
                    if (frontier.failureReceipt !in confirmed) {
                        // A prior delivery proves consumption, not that this turn settled its pending tools.
                        if (rejectedSteerId != null && rejectedSteerId in confirmed) {
                            controls.ackFailureNotes(notes, snapshot.version, confirmed)
                            republishRecoveredHead()
                            return rejectedSteerId
                        }
                        if (failure is DuplicateSourceEventException) throw failure
                        if (latest.mainTrackIndex > frontier.mainTrackIndex) {
                            frontier = latest
                            continue
                        }
                        throw RecoverableTurnInterruptionException("Could not confirm failure batch for $frontier.", failure)
                    }
                    if (failure is DuplicateSourceEventException) throw failure
                    recoveredIds = confirmed
                    null
                }
                val alreadyCommitted = receipt is FailureBatchReceipt.AlreadyCommitted || recoveredIds != null
                val confirmedIds = when (receipt) {
                    is FailureBatchReceipt.Written -> committedIds + receipt.ackableSourceEventIds
                    is FailureBatchReceipt.AlreadyCommitted -> committedIds + receipt.ackableSourceEventIds
                    null -> checkNotNull(recoveredIds)
                }
                controls.ackFailureNotes(notes, snapshot.version, confirmedIds)
                if (alreadyCommitted) republishRecoveredHead()
                if (retirement != null) runCatching { retirement.retire() }
                    .onFailure {
                        if (it is CancellationException) throw it
                        logger.warn(it) { "Could not close residual provider resources for $agentId" }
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
                if (alreadyCommitted) return rejectedSteerId?.takeIf { it in confirmedIds }
                settledSteerId = rejectedSteerId?.takeIf { it in confirmedIds }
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
            return settledSteerId
        }

        private suspend fun settleCancellation(
            host: TurnOwner,
            cancellationTurn: TurnState.Active,
            reason: TurnStopReason,
            handoff: Boolean = false,
        ) {
            require(cancellationTurn.phase is TurnPhase.Cancelling) {
                "settleCancellation requires a verified Cancelling turn snapshot."
            }
            val cancelled = reason == TurnStopReason.Cancelled
            val id = leaseId.value
            failActiveTurn(
                host = host,
                commandId = id,
                kind = if (cancelled) "stop" else "fail_turn",
                code = if (cancelled) "CANCELLED" else "EXECUTION_FAILED",
                message = reason.settlementMessage(),
                cleanup = true,
                allowStoppedTurn = handoff,
                handoff = handoff,
                abortReason = reason.abortReason(),
                cancellationTurn = cancellationTurn,
            )
        }

        private suspend fun settleInterruptedTools(host: TurnOwner, cleanup: Boolean) {
            settlePendingBatchForInterruption(host, cleanup = cleanup, includeAwaits = false)
        }

        /**
         * Selective interruption settlement (Ragdoll `ClearPending` / `CancelTx` semantics) without
         * emitting a Stop `Completed.Failure`. Bound terminals are reconciled via their original
         * `(terminalId, dispatchTicket)` without killing background processes or re-dispatching;
         * `PendingPatch` and unbound terminals preserve exact dispatch evidence; when
         * [includeAwaits] is `true` (live in-turn interruption), remaining awaits are settled via
         * lock-checked `settleAwaits(..., preserveInterruptedTargets = true)`.
         */
        internal suspend fun settlePendingBatchForInterruption(
            host: TurnOwner,
            cleanup: Boolean,
            includeAwaits: Boolean,
            reason: String? = null,
        ): InterruptedBatchSettlement {
            val settlement = host.Settlement(cleanup)
            val current = recoveryOperation { settlement.currentFrontier() }
            val pending = recoveryOperation { storage.getStateAndPendingAt(current.revertClock, current.mainTrackIndex).pending }
            val starts = storage.bindingStarts(current, pending)
            var settledOrdinary = 0
            for (record in pending) if (record !is PendingAwaitRecord) {
                if (record is PendingSpawnTerminal && record.terminalId != null && record.dispatchTicket != null) {
                    recoverBoundPendingSpawnTerminal(
                        host = settlement,
                        pending = record,
                        startedAt = starts.getValue(record),
                        frontier = current,
                        spawnTerminalClient = spawnTerminalClient,
                        clock = dependencies.clock,
                        complete = { result ->
                            settlement.settlePending(
                                record,
                                StableSpawnTerminal(record.callId, record.itemId, record.arguments, result),
                            )
                        },
                    )
                } else {
                    val failure = record.toInterruptedCommitOrNull(reason)
                    settlement.settlePending(
                        record,
                        failure as? AgentCommit.CompletedTool,
                        trailingCommits = listOfNotNull(failure?.takeUnless { it is AgentCommit.CompletedTool }),
                    )
                }
                settledOrdinary++
            }
            if (!includeAwaits) {
                return InterruptedBatchSettlement(
                    settledOrdinaryCount = settledOrdinary,
                    settledAwaitCount = 0,
                    absorbedTerminalRefs = emptySet(),
                )
            }
            check(!cleanup) { "In-turn await interruption settlement requires cleanup = false." }
            val afterOrdinary = recoveryOperation { host.currentFrontier() }
            val awaits = recoveryOperation {
                storage.getStateAndPendingAt(afterOrdinary.revertClock, afterOrdinary.mainTrackIndex).pending
            }.filterIsInstance<PendingAwaitRecord>()
            val absorbed = if (awaits.isEmpty()) {
                emptySet()
            } else {
                settleAwaits(awaits, dependencies.clock.now(), preserveInterruptedTargets = true) { false }
            }
            return InterruptedBatchSettlement(
                settledOrdinaryCount = settledOrdinary,
                settledAwaitCount = awaits.size,
                absorbedTerminalRefs = absorbed,
            )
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

    private suspend fun revokeSealedStreamBestEffort(leaseId: TurnLeaseId) {
        if (turnStreamSink == null) return
        try {
            store.revokeSealedStream(agentId, expectedLeaseId = leaseId)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            logger.warn(failure) {
                "Failed to revoke sealed display stream for agent $agentId lease $leaseId during lease-retaining exit."
            }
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

    internal data class InterruptedBatchSettlement(
        val settledOrdinaryCount: Int,
        val settledAwaitCount: Int,
        val absorbedTerminalRefs: Set<ScriptRunRef>,
    )

    private class TurnRelease {
        @Volatile var finishResult: CompletableDeferred<Boolean>? = null
        @Volatile var boundTurnClock: TurnClock? = null
        @Volatile var boundInitialFrontier: MainTrackFrontier? = null
        var released = false
        var parked = false
        var completedNotified = false
        var silentIdleExit = false
        var wakeEvenIfIdle = false
    }


    private data class NoProgressFact(
        val controlsVersion: Long,
        val revertClock: RevertClock,
        val mainTrackIndex: Long,
    )
}

private data class ManualCompactRunResult(
    val parkAfterCompact: Boolean,
    val settledPending: Boolean,
    val resumed: Boolean,
)

private data class ManualCompactControlOutcome(
    val handledCompact: Boolean,
    val clearDispatchTools: Boolean = false,
    val interruptedWork: Boolean = false,
    val returnFromTurn: Boolean = false,
)

private data class IndexedCustomRoot(
    val globalIndex: Int,
    val root: AgentCwd,
)

private data class GroupedContextTargets(
    val workspaceCustomRoots: List<IndexedCustomRoot>,
    val remoteGroups: List<Pair<String, List<IndexedCustomRoot>>>,
)

private data class ContextSourceSnapshotKey(
    val baseSources: AgentContextSourceSettings,
    val customContextRoots: List<AgentCwd>,
)

private fun groupContextTargets(
    cwdEnvironmentId: String,
    customRoots: List<AgentCwd>,
): GroupedContextTargets {
    val workspaceRoots = mutableListOf<IndexedCustomRoot>()
    val remotes = LinkedHashMap<String, MutableList<IndexedCustomRoot>>()
    for ((index, root) in customRoots.withIndex()) {
        val entry = IndexedCustomRoot(index, root)
        if (root.environmentId == cwdEnvironmentId) {
            workspaceRoots += entry
        } else {
            remotes.getOrPut(root.environmentId) { mutableListOf() } += entry
        }
    }
    return GroupedContextTargets(
        workspaceCustomRoots = workspaceRoots,
        remoteGroups = remotes.entries.map { it.key to it.value },
    )
}

private suspend fun lookupOwners(
    mount: WorkspaceMount,
    remote: TurnWorkspace,
    envIds: List<String>,
): Map<String, WorkspaceOwner?> {
    val owners = LinkedHashMap<String, WorkspaceOwner?>(envIds.size)
    for (envId in envIds) {
        owners[envId] = remote.lookup(mount, envId)
    }
    return owners
}

private fun Map<String, WorkspaceOwner?>.allOnlineGenerationsOrNull(envIds: List<String>): Map<String, Long>? {
    val result = LinkedHashMap<String, Long>(envIds.size)
    for (envId in envIds) {
        val generation = this[envId]?.generation ?: return null
        result[envId] = generation
    }
    return result
}

private fun Map<String, WorkspaceOwner?>.allOnlineDisplayNamesOrNull(envIds: List<String>): Map<String, String?>? {
    val result = LinkedHashMap<String, String?>(envIds.size)
    for (envId in envIds) {
        val owner = this[envId] ?: return null
        if (owner.generation == null) return null
        result[envId] = owner.displayName
    }
    return result
}

private suspend fun scanOneContextTarget(
    mount: WorkspaceMount,
    remote: TurnWorkspace,
    envId: String,
    initialOwner: WorkspaceOwner?,
    lookupFresh: Boolean,
    waitForConnection: Boolean,
    checkAccess: suspend () -> Unit,
    invokeScan: suspend (owner: WorkspaceOwner, generation: Long) -> WorkspaceScan,
): Pair<WorkspaceOwner, WorkspaceScan>? {
    val seed = if (lookupFresh) remote.lookup(mount, envId) else initialOwner
    val owner = if (waitForConnection) remote.select(mount, envId, seed) else seed
    checkAccess()
    val firstGeneration = owner?.generation ?: return null
    val firstScan = invokeScan(owner, firstGeneration)
    checkAccess()
    if (firstScan.documents != null) return owner to firstScan
    if (!waitForConnection || !firstScan.offlineBeforeDispatch) return null
    val replacement = remote.replacement(mount, envId, firstGeneration)
    checkAccess()
    val nextGeneration = replacement?.generation ?: return null
    val secondScan = invokeScan(replacement, nextGeneration)
    checkAccess()
    return if (secondScan.documents != null) replacement to secondScan else null
}

private suspend fun verifyStableOwners(
    mount: WorkspaceMount,
    remote: TurnWorkspace,
    participatingEnvIds: List<String>,
    scannedGenerations: Map<String, Long>,
    scannedDisplayNames: Map<String, String?>,
): Boolean {
    if (scannedGenerations.size != participatingEnvIds.size) return false
    for (envId in participatingEnvIds) {
        val expectedGeneration = scannedGenerations[envId] ?: return false
        val expectedDisplayName = scannedDisplayNames[envId]
        val current = remote.lookup(mount, envId) ?: return false
        if (current.generation != expectedGeneration || current.displayName != expectedDisplayName) return false
    }
    return true
}

private fun buildAcpRemoteSnapshot(
    documents: List<RemoteContextDocument>,
    complete: Boolean,
): AcpRemoteSnapshot {
    if (documents.isEmpty()) return AcpRemoteSnapshot(complete = complete)
    val instructions = mutableListOf<AcpRemoteInstruction>()
    val uniqueSkills = linkedMapOf<String, AcpRemoteSkill>()
    for (doc in documents) {
        val envLabel = doc.environmentName?.takeIf(String::isNotBlank) ?: UnknownEnvironmentLabel
        val sourceLabel = formatEnvironmentDirectory(envLabel, doc.path)
        when (doc.kind) {
            "agents_md", "agents_override_md" -> {
                if (doc.content.isNotBlank()) {
                    instructions += AcpRemoteInstruction(source = sourceLabel, text = doc.content)
                }
            }
            "skill" -> {
                val parsed = parseRemoteSkillFrontmatter(doc.content, doc.path) ?: continue
                uniqueSkills[parsed.first] = AcpRemoteSkill(
                    name = parsed.first,
                    description = parsed.second,
                    source = sourceLabel,
                )
            }
        }
    }
    val skills = uniqueSkills.values.sortedWith(
        compareBy<AcpRemoteSkill> { it.name }.thenBy { it.source },
    )
    return AcpRemoteSnapshot(
        instructions = instructions,
        skills = skills,
        complete = complete,
    )
}

private fun parseRemoteSkillFrontmatter(contents: String, remotePath: String): Pair<String, String>? {
    val lines = contents.lineSequence().toList()
    if (lines.firstOrNull()?.trim() != "---") return null
    val closing = (1 until lines.size).firstOrNull { lines[it].trim() == "---" } ?: return null
    val fields = mutableMapOf<String, String>()
    var index = 1
    while (index < closing) {
        val line = lines[index++]
        val separator = line.indexOf(':')
        if (separator <= 0) continue
        val key = line.substring(0, separator).trim()
        val rawValue = line.substring(separator + 1).trim()
        fields[key] = if (rawValue == ">" || rawValue == "|") {
            val block = mutableListOf<String>()
            while (index < closing && lines[index].firstOrNull()?.isWhitespace() == true) {
                block += lines[index++].trim()
            }
            block.joinToString(if (rawValue == ">") " " else "\n")
        } else {
            rawValue.removeSurrounding("\"").removeSurrounding("'")
        }
    }
    val name = fields["name"]?.sanitizeRemoteSingleLine()?.takeIf(String::isNotEmpty)
        ?: remoteParentDirectoryName(remotePath)?.sanitizeRemoteSingleLine().orEmpty().ifEmpty { "skill" }
    val description = fields["description"]?.sanitizeRemoteSingleLine().orEmpty()
    if (name.length > 64 || description.isEmpty() || description.length > 1024) return null
    return name to description
}

private fun remoteParentDirectoryName(path: String): String? {
    val lastSeparator = maxOf(path.lastIndexOf('/'), path.lastIndexOf('\\'))
    if (lastSeparator <= 0) return null
    val parent = path.substring(0, lastSeparator)
    val parentSeparator = maxOf(parent.lastIndexOf('/'), parent.lastIndexOf('\\'))
    return parent.substring(parentSeparator + 1).takeIf(String::isNotEmpty)
}

private fun String.sanitizeRemoteSingleLine(): String =
    splitToSequence(Regex("\\s+")).filter(String::isNotEmpty).joinToString(" ")
