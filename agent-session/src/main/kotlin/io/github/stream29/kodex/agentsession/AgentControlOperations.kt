package io.github.stream29.kodex.agentsession

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.contract.getEffectivePendingCommitAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.progressNoteProblem

import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentsession.contract.AgentSnapshotReadScope
import io.github.stream29.kodex.agentsession.contract.InitialInputWaitTimeout
import io.github.stream29.kodex.agentsession.contract.InteractiveControlAdmissionResult
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentsession.contract.TurnApplicationService
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentStateAndPending
import io.github.stream29.kodex.agentstate.contract.canManuallyCompact
import io.github.stream29.kodex.agentstate.contract.canResume
import io.github.stream29.kodex.agentstate.contract.getStateAndPendingAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentSessionType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.AgentAccessReviewer
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.CommitGroupPageDirection
import io.github.stream29.kodex.agentstorage.contract.DeferredProgressNote
import io.github.stream29.kodex.agentstorage.contract.InvalidHistoryBoundaryException
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionOutcome
import io.github.stream29.kodex.agentstorage.contract.ManualCompactionReceipt
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.findTurnStartCommit
import io.github.stream29.kodex.agentstorage.contract.isExecutionCompletion
import io.github.stream29.kodex.agentstorage.contract.lastStreamInvalidatingIndex
import io.github.stream29.kodex.agentstorage.contract.readHistory
import io.github.stream29.kodex.agentstorage.contract.readHistoryWindow
import io.github.stream29.kodex.agentstorage.contract.requireHistoryBoundary
import io.github.stream29.kodex.agentstorage.contract.stoppableParkedAwaitSnapshotIndex
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ParkedStopLeasePrefix
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnStartInvalidatedException
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.agentturn.contract.TurnAgentDeletedException
import io.github.stream29.kodex.agentturn.contract.TurnNotAdmittedException
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.eventbus.contract.AgentControlSubmission
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentCoreView
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.CompactResult
import io.github.stream29.kodex.rpc.models.CompactResultQuery
import io.github.stream29.kodex.rpc.models.CompactResultStatus
import io.github.stream29.kodex.rpc.models.Metadata
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.TPS_WINDOW_SIZE
import io.github.stream29.kodex.rpc.models.Tps
import io.github.stream29.kodex.rpc.models.TpsObservation
import io.github.stream29.kodex.rpc.models.estimateTpsWindow
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.utils.coroutines.StorageHandoffObserver
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val agentControlLogger = KotlinLogging.logger {}

private class ParkedStopLeaseLostException : RuntimeException()

/** Point-in-time durable status snapshot for one Agent, including discoverable dynamic event IDs. */
public data class AgentStatusSnapshot(
    public val agentId: AgentId,
    public val rootAgentId: AgentId,
    public val parentAgentId: AgentId?,
    public val active: Boolean,
    public val turnClock: TurnClock,
    public val currentStopEventId: String?,
    public val lastStopEventId: String?,
    public val nextStopEventId: String?,
    public val completionEventId: String?,
)

/** Page of grouped Agent timeline commits read under a consistent storage snapshot. */
public data class AgentCommitPage(
    public val head: TimelineHead,
    public val range: LongRange,
    public val groups: List<List<IndexedAgentCommit>>,
    public val hasMore: Boolean,
)

/** Point-in-time status and configuration sample without exposing storage handles. */
public data class AgentStatusSnapshotSample(
    public val agentId: AgentId,
    public val latestIndex: Long,
    public val revertClock: RevertClock,
    public val turnClock: Long,
    public val name: String,
    public val settings: KodexAgentSettings,
    public val state: AgentStateValue,
    public val tokenMeta: LlmRequestMeta?,
    public val lifecycle: SessionLifecycle?,
    public val sessionType: String,
    public val currentStopEventId: String?,
    public val lastStopEventId: String?,
    public val nextStopEventId: String?,
    public val completionEventId: String?,
    public val pendingSnapshotIndex: Long?,
    public val observedAt: Instant,
    public val acpFrozenDefaultModel: String? = null,
    public val acpConfigOptions: List<AcpConfigOption> = emptyList(),
)

/** Same-head owner and committed settings sampled under `AgentAction.Configure` for `A61` preflight. */
public data class AgentConfigurationHead(
    public val owner: UserContext,
    public val head: TimelineHead,
    public val settings: KodexAgentSettings,
)

/** Concrete Agent read-model, live stream, and turn-control service; reads never acquire an execution owner. */
public class AgentControlOperations(
    private val sessions: SessionApplicationService,
    private val turnStore: TurnStore,
    private val controls: AgentControlSubmission,
    private val streaming: StreamingContentReader,
    private val invocations: InvocationVerifierPort,
    private val callerContext: CallerContextPort = CallerContextPort { null },
    private val acp: AcpBridgeRegistry? = null,
    checkAdmission: () -> Unit = {},
    private val clock: Clock = Clock.System,
    private val environments: suspend () -> List<EnvironmentDescriptor> = { emptyList() },
    private val headBus: TimelineHeadBus = turnStore.asTimelineHeadBus(),
    private val sessionTitles: SessionOperations? = null,
    reviewer: AgentAccessReviewer,
) : TurnApplicationService {
    private val access = AgentAccess(sessions, checkAdmission, reviewer)
    private val streams = RuntimeStreams(access, turnStore, streaming)

    public suspend fun getHead(agentId: AgentId): TimelineHead = access.storage(agentId, AgentAction.History).currentHead()

    public suspend fun snapshot(agentId: AgentId, query: AgentSnapshotQuery): AgentSnapshotResult {
        val decision = access.require(agentId, AgentAction.History)
        val result = when (query) {
            is AgentSnapshotQuery.Core -> {
                val userAnswers = (sessions.getAgentRecord(agentId) ?: throw AgentNotFound()).parentAgentId == null
                readSnapshot(agentId) { current ->
                    val head = query.atHead
                    current.requireHistoryBoundary(head)
                    if (head.headIndex == 0L) notInitialized()
                    val updatedAt = storage.readLatestCommitTimestampAt(head)
                    AgentSnapshotResult.Core(head, storage.readCore(head, updatedAt, userAnswers))
                }
            }
            is AgentSnapshotQuery.Open -> {
                val active = turnStore.listActiveAgents()
                val online = environments().filter { it.status == EnvironmentStatus.Online }
                    .mapTo(hashSetOf()) { it.environmentId.value }
                readSnapshot(agentId) { head ->
                    val neighbors = readNeighborhood(agentId, includeChildren = false, activeAgentIds = active)
                        ?: throw AgentNotFound()
                    val summary = checkNotNull(neighbors.selected)
                    val selected = summary.toSubagentSummary(active, online)
                    val core = storage.readCore(
                        head,
                        selected.updatedAt,
                        userAnswers = summary.identity.parentAgentId == null,
                        running = agentId in active,
                        sameCutHasPendingAsk = summary.hasPendingAsk,
                    )
                    AgentSnapshotResult.Open(
                        head = head,
                        core = core,
                        window = storage.readHistoryWindow(query.window, head, knownPendingCount = core.state.pending.size),
                        metadata = Metadata(
                            selected, neighbors.parent?.toSubagentSummary(active, online), neighbors.selectedSessionLifecycle,
                        ),
                    )
                }
            }
        }
        if (decision.owner.userId != decision.caller.userId) return result
        val key = result.core.settings.acpBridgeKey(agentId) ?: return result
        val persisted = (result.core.settings.runner as AgentRunnerSettings.Acp).lastKnownConfigOptions
        val options = acp?.observeConfigOptions(key)?.first()?.takeIf {
            // A historical A67 cut must not be decorated with a successor's live session.
            sessions.getAgentStorage(agentId)?.currentHead() == result.head
        } ?: persisted
        val core = result.core.copy(acpConfigOptions = options)
        return when (result) {
            is AgentSnapshotResult.Open -> result.copy(core = core)
            is AgentSnapshotResult.Core -> result.copy(core = core)
        }
    }

    public suspend fun history(agentId: AgentId, query: AgentHistoryQuery): AgentHistoryResult {
        access.require(agentId, AgentAction.History)
        return readSnapshot(agentId) { current ->
            val head = query.atHead ?: current
            current.requireHistoryBoundary(head)
            storage.readLastCommitIndexAt(head, SettingsCommitTypes) ?: notInitialized()
            if (query is AgentHistoryQuery.ContextAxis || query is AgentHistoryQuery.ContextHover) {
                check(storage.agentId == agentId) {
                    "Context inspection requires snapshot storage bound to Agent #$agentId."
                }
            }
            storage.readHistory(query, current)
        }
    }

    public suspend fun getAgentStatusSnapshot(agentId: AgentId): AgentStatusSnapshot {
        val record = access.record(agentId, AgentAction.History)
        val storage = sessions.getAgentStorage(agentId) ?: throw AgentNotFound()
        val live = turnStore.getTurnState(agentId) as? TurnState.Active
        val stop = storage.currentTurnStop()
        val turnClock = stop.turnClock
        val active = live != null
        return AgentStatusSnapshot(
            agentId = record.agentId,
            rootAgentId = record.rootAgentId,
            parentAgentId = record.parentAgentId,
            active = active,
            turnClock = turnClock,
            currentStopEventId = live?.turnClock?.takeIf { it == turnClock && it.value > 0 }
                ?.let { DynamicEventId.Stopped(agentId, it).encode() },
            lastStopEventId = stop.lastStopped
                .takeIf { it.value > 0L }
                ?.let { DynamicEventId.Stopped(agentId, it).encode() },
            nextStopEventId = if (turnClock.value < Long.MAX_VALUE) {
                DynamicEventId.Stopped(agentId, TurnClock(turnClock.value + 1L)).encode()
            } else {
                null
            },
            completionEventId = record.completionEventId,
        )
    }

    /**
     * Samples durable status, settings, and optional live turn lease coherently across concurrent
     * main-track appends or reverts without leaking storage objects.
     */
    public suspend fun readStatusSnapshot(
        agentId: AgentId,
        includeLiveLease: Boolean = true,
        readRootLifecycle: suspend (AgentId) -> SessionLifecycle,
    ): AgentStatusSnapshotSample {
        val storage = access.storage(agentId, AgentAction.History)
        for (attempt in 1..3) {
            val initial = storage.currentHead()
            var head = initial
            var sampled: AgentStatusSnapshot? = null
            if (includeLiveLease && initial.headIndex > 0L) {
                var leaseConsistent = false
                for (leaseAttempt in 1..3) {
                    val candidate = getAgentStatusSnapshot(agentId)
                    val frontier = storage.currentMainTrackFrontier()
                    if (frontier.revertClock != initial.revertClock) break
                    if (frontier.mainTrackIndex <= head.headIndex) {
                        sampled = candidate
                        leaseConsistent = true
                        break
                    }
                    if (leaseAttempt < 3) {
                        delay(Random.nextLong(1, 6))
                        head = storage.currentHead()
                        if (head.revertClock != initial.revertClock) break
                    }
                }
                if (!leaseConsistent) {
                    if (attempt == 3) {
                        throw AgentOperationRejected(
                            SessionRejectionReason.UNAVAILABLE,
                            "Agent state changed concurrently while sampling status snapshot.",
                        )
                    }
                    delay(Random.nextLong(1, 6))
                    continue
                }
            }
            val core = try {
                snapshot(agentId, AgentSnapshotQuery.Core(head)).core
            } catch (_: RevertClockMismatchException) {
                if (attempt == 3) {
                    throw AgentOperationRejected(
                        SessionRejectionReason.UNAVAILABLE,
                        "Agent timeline changed concurrently while sampling status snapshot.",
                    )
                }
                delay(Random.nextLong(1, 6))
                continue
            } catch (rejected: AgentOperationRejected) {
                if (rejected.reason == SessionRejectionReason.REVERT_CLOCK_MISMATCH) {
                    if (attempt == 3) {
                        throw AgentOperationRejected(
                            SessionRejectionReason.UNAVAILABLE,
                            "Agent timeline changed concurrently while sampling status snapshot.",
                        )
                    }
                    delay(Random.nextLong(1, 6))
                    continue
                }
                throw rejected
            }
            val status = sampled ?: getAgentStatusSnapshot(agentId)
            val lifecycle = if (status.parentAgentId == null) readRootLifecycle(agentId) else null
            val name = sessions.getAgentName(agentId).orEmpty()
            if (storage.currentHead().revertClock != initial.revertClock) {
                if (attempt == 3) {
                    throw AgentOperationRejected(
                        SessionRejectionReason.UNAVAILABLE,
                        "Agent timeline changed concurrently while sampling status snapshot.",
                    )
                }
                delay(Random.nextLong(1, 6))
                continue
            }
            val position = core.state.value.durablePosition
            val acpRunner = core.settings.runner as? AgentRunnerSettings.Acp
            val acpConfigOptions = if (acpRunner != null) {
                core.acpConfigOptions.ifEmpty { acpRunner.lastKnownConfigOptions }
            } else {
                emptyList()
            }
            return AgentStatusSnapshotSample(
                agentId = agentId,
                latestIndex = head.headIndex,
                revertClock = head.revertClock,
                turnClock = status.turnClock.value,
                name = name,
                settings = core.settings.copy(name = name),
                state = if (status.active) AgentStateValue.Running(position) else position,
                tokenMeta = core.llmRequestMeta,
                lifecycle = lifecycle,
                sessionType = AgentSessionType.fromLifecycle(lifecycle).wireName,
                currentStopEventId = status.currentStopEventId,
                lastStopEventId = status.lastStopEventId,
                nextStopEventId = status.nextStopEventId,
                completionEventId = status.completionEventId,
                pendingSnapshotIndex = core.pendingSnapshotIndex,
                observedAt = clock.now(),
                acpFrozenDefaultModel = acpRunner?.frozenDefaultModel,
                acpConfigOptions = acpConfigOptions,
            )
        }
        throw AgentOperationRejected(
            SessionRejectionReason.UNAVAILABLE,
            "Agent timeline changed concurrently while sampling status snapshot.",
        )
    }

    /**
     * Reads the target Agent's current head and committed settings from a single read snapshot
     * under `AgentAction.Configure`, supporting `A61` Current-head preflight without leaking storage.
     */
    public suspend fun readConfigurationHead(agentId: AgentId): AgentConfigurationHead {
        val decision = access.require(agentId, AgentAction.Configure)
        return mapRevertMismatch {
            sessions.withAgentReadSnapshot(agentId) {
                val head = storage.currentHead()
                if (head.headIndex == 0L) notInitialized()
                val settings = storage.getSettingsAtOrNull(head.headIndex) ?: notInitialized()
                AgentConfigurationHead(owner = decision.owner, head = head, settings = settings)
            } ?: throw AgentNotFound()
        }
    }

    public suspend fun commitProgress(agentId: AgentId, commandId: String, message: String): TurnControlAccepted {
        val caller = callerContext.currentCaller()
        if (caller != null && caller.agentId != agentId) {
            throw AgentOperationRejected(SessionRejectionReason.FORBIDDEN, "An Agent can record progress only for itself.")
        }
        val problem = progressNoteProblem(message)
        if (problem != null) throw AgentOperationRejected(SessionRejectionReason.INVALID_REQUEST, problem)
        return access.asOwner(agentId, AgentAction.Control) {
            val revertClock = sessions.currentRevertClock(agentId) ?: throw AgentNotFound()
            val control = TurnControl.ProgressNote(commandId, revertClock, message)
            toAccepted(control, admit(agentId, control).admission)
        }
    }

    public suspend fun getStateAt(agentId: AgentId, revertClock: RevertClock, commitIndex: Long): AgentStateSnapshot =
        mapRevertMismatch {
            require(commitIndex >= 0L)
            val storage = access.storage(agentId, AgentAction.History)
            val head = storage.currentHead()
            if (head.revertClock != revertClock) {
                throw RevertClockMismatchException(revertClock, head.revertClock)
            }
            if (commitIndex > head.headIndex) {
                throw AgentOperationRejected(SessionRejectionReason.INVALID_HISTORY_BOUNDARY, "Position is beyond the current head.")
            }
            storage.getStateAndPendingAt(revertClock, commitIndex).toSnapshot(storage, revertClock)
        }

    public fun observeHead(agentId: AgentId): Flow<TimelineHead> = streams.head(agentId, acp)
    public fun observeTurnState(agentId: AgentId): Flow<TurnState> = streams.turnState(agentId)
    public fun observeControlsSnapshot(agentId: AgentId): Flow<ControlsSnapshot> = streams.controls(agentId)
    public fun observeStreamingContent(agentId: AgentId, cursor: StreamingCursor): Flow<StreamingContentFrame> =
        streams.content(agentId, cursor)

    public override suspend fun enqueue(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
    ): ControlAdmission {
        val action = if (control is TurnControl.ReconfigureExecution) AgentAction.Configure else AgentAction.Control
        return access.asOwner(agentId, action) {
            admit(agentId, control, deduplicationScope).admission
        }
    }

    public override suspend fun stop(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId?,
        reason: TurnStopReason,
    ): StopResult {
        // Preserve the submission port's record check before the final, lock-free review.
        access.record(agentId, AgentAction.Control)
        recheckAgentCaller()
        return access.asOwner(agentId, AgentAction.Control) {
            turnStore.signalCancel(agentId, expectedLeaseId, reason)
        }
    }

    public suspend fun stop(agentId: AgentId, request: AgentControlStopRequest): StopResult {
        if (request.selectCurrentTarget) {
            return stopCurrentTarget(agentId)
        }
        val expectedLeaseId = request.expectedLeaseId
        val revertClock = request.revertClock
        val pendingSnapshotIndex = request.pendingSnapshotIndex
        return when {
            expectedLeaseId != null ->
                stop(agentId, expectedLeaseId, TurnStopReason.Cancelled)

            revertClock != null && pendingSnapshotIndex != null ->
                access.asOwner(agentId, AgentAction.Control) { stopParkedAwait(agentId, revertClock, pendingSnapshotIndex) }

            else ->
                stop(agentId, null, TurnStopReason.Cancelled)
        }
    }

    /**
     * Authoritative single-selection Stop for CLI Current mode (`A65`): selects ONCE under
     * `AgentAction.Control` either the active turn's exact lease ID or a stoppable parked
     * `AwaitPending` `(revertClock, pendingSnapshotIndex)`, and fences cancellation strictly to
     * that selected target without retrying or chasing a later turn.
     */
    private suspend fun stopCurrentTarget(agentId: AgentId): StopResult {
        access.record(agentId, AgentAction.Control)
        recheckAgentCaller()
        val liveLeaseId = (turnStore.getTurnState(agentId) as? TurnState.Active)?.leaseId
        if (liveLeaseId != null) {
            return stop(agentId, liveLeaseId, TurnStopReason.Cancelled)
        }
        val storage = access.storage(agentId, AgentAction.Control)
        val head = storage.currentHead()
        if (head.headIndex == 0L) {
            return StopResult.NoActiveWork
        }
        if (turnStore.getTurnState(agentId) is TurnState.Active) {
            return StopResult.TargetChanged
        }
        val pendingSnapshotIndex = try {
            val frontier = storage.getStateAndPendingAt(head.revertClock, head.headIndex)
            when {
                frontier.state !is AgentState.AwaitPending -> return StopResult.NoActiveWork
                storage.hasPendingAskUserAt(head) -> return StopResult.NoActiveWork
                else -> stoppablePendingSnapshotIndexAt(frontier.pendingCommit, frontier.stateCommit)
            }
        } catch (_: RevertClockMismatchException) {
            return StopResult.TargetChanged
        }
        if (pendingSnapshotIndex == null || pendingSnapshotIndex <= 0L) {
            return StopResult.NoActiveWork
        }
        return access.asOwner(agentId, AgentAction.Control) {
            stopParkedAwait(agentId, head.revertClock, pendingSnapshotIndex)
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun stopParkedAwait(
        agentId: AgentId,
        revertClock: RevertClock,
        pendingSnapshotIndex: Long,
    ): StopResult {
        val storage = sessions.mutableStorage(agentId)
        val owner = currentUser()
        val snapshot = mapTurnControlErrors { turnStore.listRawControlsWithVersion(agentId) }
        val hasBlockingControl = snapshot.entries.any { entry ->
            entry !is QueuedControlEntry.Valid || entry.control !is TurnControl.ProgressNote
        }
        if (hasBlockingControl) {
            return classifyParkedStopMiss(
                agentId = agentId,
                storage = storage,
                targetRevertClock = revertClock,
                checkLiveStore = true,
            )
        }
        // A replacement turn can keep the same pending snapshot after this short lease expires.
        val turnStop = storage.currentTurnStop()
        if (turnStop.lastStopped != turnStop.turnClock) {
            return classifyParkedStopMiss(agentId, storage, revertClock, checkLiveStore = true)
        }
        val expectedTurnClock = turnStop.turnClock
        val leaseId = TurnLeaseId("$ParkedStopLeasePrefix${Uuid.random()}")
        val lease = try {
            mapTurnControlErrors {
                turnStore.acquireParkedStopLease(
                    agentId = agentId,
                    leaseId = leaseId,
                    expectedControlsVersion = snapshot.version,
                ) {
                    recheckAgentCaller()
                    access.require(agentId, AgentAction.Control)
                }
            }
        } catch (invalidated: TurnStartInvalidatedException) {
            recheckAgentCaller()
            access.require(agentId, AgentAction.Control)
            throw AgentOperationRejected(
                SessionRejectionReason.UNAVAILABLE,
                "Could not verify parked stop lease for agent $agentId.",
            ).apply { initCause(invalidated) }
        } ?: return classifyParkedStopMiss(
            agentId = agentId,
            storage = storage,
            targetRevertClock = revertClock,
            checkLiveStore = true,
        )
        var leaseLost = false
        var storageHandoff = false
        var settledCommitIndex: Long? = null
        var settlementError: Throwable? = null
        val handoffObserver = StorageHandoffObserver()
        try {
            val progressEntries = snapshot.entries.map { it as QueuedControlEntry.Valid }
            val deferredNotes = progressEntries.mapNotNull { entry ->
                val note = entry.control as TurnControl.ProgressNote
                if (note.targetRevertClock == revertClock) {
                    DeferredProgressNote(note.message, "control:${note.commandId}")
                } else {
                    null
                }
            }
            val settled = withContext(handoffObserver) {
                recheckAgentCaller()
                storage.settleParkedAwaitStopIfAt(
                    revertClock,
                    pendingSnapshotIndex,
                    expectedTurnClock,
                    deferredNotes,
                    verifyLease = {
                        val live = runBlocking(userContextElement(owner)) {
                            withTimeoutOrNull(2_000) { turnStore.getTurnState(agentId) }
                        } ?: throw AgentOperationRejected(
                            SessionRejectionReason.UNAVAILABLE,
                            "Timed out verifying parked stop lease for agent $agentId.",
                        )
                        if ((live as? TurnState.Active)?.leaseId != lease.leaseId) {
                            throw ParkedStopLeaseLostException()
                        }
                    },
                )
            }
            settledCommitIndex = settled
            if (settled != null) {
                withContext(NonCancellable) {
                    for (entry in progressEntries) {
                        val note = entry.control as TurnControl.ProgressNote
                        if (note.targetRevertClock.value <= revertClock.value) {
                            runCatching {
                                turnStore.ackControl(agentId, lease.leaseId, entry.rawToken)
                            }.onFailure { failure ->
                                agentControlLogger.warn(failure) {
                                    "Failed to ack ProgressNote ${note.commandId} after parked AwaitPending stop for agent $agentId."
                                }
                            }
                        }
                    }
                    runCatching {
                        headBus.publishHead(agentId, TimelineHead(revertClock, settled))
                    }.onFailure { failure ->
                        agentControlLogger.warn(failure) {
                            "Failed to publish head after parked AwaitPending stop for agent $agentId at $revertClock:$settled."
                        }
                    }
                }
                return StopResult.SettledParked
            }
        } catch (_: ParkedStopLeaseLostException) {
            leaseLost = true
        } catch (handoff: StorageHandoff) {
            storageHandoff = true
            settlementError = handoff
            throw handoff
        } catch (failure: Throwable) {
            if (handoffObserver.observed) {
                storageHandoff = true
                settlementError = failure
                if (failure is CancellationException) throw failure
                throw StorageHandoff()
            }
            settlementError = failure
            throw failure
        } finally {
            val settled = settledCommitIndex
            val primaryError = settlementError
            val fenced = storageHandoff || handoffObserver.observed
            withContext(NonCancellable) {
                if (leaseLost || fenced) return@withContext
                runCatching {
                    turnStore.releaseAndWake(agentId, lease.leaseId)
                }.onFailure { releaseFailure ->
                    if (settled != null) {
                        agentControlLogger.warn(releaseFailure) {
                            "Failed to release parked stop lease ${lease.leaseId} for agent $agentId after durable settlement at $revertClock:$settled."
                        }
                    } else if (primaryError != null) {
                        if (primaryError !== releaseFailure) {
                            primaryError.addSuppressed(releaseFailure)
                        }
                    } else {
                        agentControlLogger.warn(releaseFailure) {
                            "Failed to release parked stop lease ${lease.leaseId} for agent $agentId."
                        }
                    }
                }
            }
        }
        return classifyParkedStopMiss(agentId, storage, revertClock, checkLiveStore = true)
    }

    private suspend fun classifyParkedStopMiss(
        agentId: AgentId,
        storage: KodexAgentStorage,
        targetRevertClock: RevertClock,
        checkLiveStore: Boolean,
    ): StopResult {
        if (checkLiveStore) {
            val recovery = turnStore.inspectTurnRecoveryState(agentId)
            val hasLiveOrRecovery = recovery.liveTurn != null ||
                recovery.retainedState != null ||
                recovery.hasActiveClaim
            if (hasLiveOrRecovery || mapTurnControlErrors { turnStore.listRawControlsWithVersion(agentId) }.entries.isNotEmpty()) {
                return StopResult.TargetChanged
            }
        }
        return try {
            val head = storage.currentHead()
            if (head.revertClock != targetRevertClock) {
                return StopResult.TargetChanged
            }
            val frontier = storage.getStateAndPendingAt(head.revertClock, head.headIndex)
            if (storage.hasPendingAskUserAt(head)) {
                return StopResult.NoActiveWork
            }
            when (frontier.state) {
                is AgentState.Empty,
                is AgentState.Completed,
                -> StopResult.NoActiveWork

                is AgentState.AwaitPending -> {
                    val pendingIndex = if (head.headIndex > 0L) {
                        val pendingCommit = storage.getEffectivePendingCommitAt(head.headIndex, head.revertClock)
                        stoppablePendingSnapshotIndexAt(pendingCommit, frontier.stateCommit)
                    } else {
                        null
                    }
                    if (pendingIndex == null) StopResult.NoActiveWork else StopResult.TargetChanged
                }

                is AgentState.ToolPending,
                AgentState.UserMessage,
                AgentState.AssistantCommentary,
                AgentState.ToolCompleted,
                AgentState.Resuming,
                -> StopResult.TargetChanged
            }
        } catch (_: RevertClockMismatchException) {
            StopResult.TargetChanged
        }
    }

    /**
     * Verifies the calling Agent's own live invocation and captures its active turn lease
     * before reading any remote throw message input, so a later turn is never chased.
     */
    public suspend fun activeTurnLeaseForThrow(agentId: AgentId): TurnLeaseId? {
        val caller = callerContext.currentCaller()
        if (caller == null || caller.agentId != agentId) {
            throw AgentOperationRejected(SessionRejectionReason.FORBIDDEN, "Throw requires the calling Agent's own invocation.")
        }
        access.require(agentId, AgentAction.Control)
        invocations.requireLive(caller.agentId, caller.invocationId)
        return (turnStore.getTurnState(agentId) as? TurnState.Active)?.leaseId
    }

    public suspend fun throwTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId, message: String): StopResult {
        val caller = callerContext.currentCaller()
        if (caller == null || caller.agentId != agentId) {
            throw AgentOperationRejected(SessionRejectionReason.FORBIDDEN, "Throw requires the calling Agent's own invocation.")
        }
        invocations.requireLive(caller.agentId, caller.invocationId)
        return stop(agentId, expectedLeaseId, TurnStopReason.Failed(message))
    }

    public suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit): TurnControlAccepted {
        val decision = access.require(agentId, AgentAction.Control)
        invocations.requireLive(agentId, request.expectedInvocationId)
        require(request.content.isNotEmpty()) { "Steer must contain events." }
        val events = listOf(StableUserMessage(request.content).withVerifiedAuthor({
            access.require(it, AgentAction.Personal)
        }, callerContext, invocations))
        val control = TurnControl.Steer(request.commandId, request.targetRevertClock, events)
        return decision.asOwner {
            val record = sessions.getAgentRecord(agentId) ?: throw AgentNotFound()
            val prepared = if (record.parentAgentId == null) {
                sessionTitles?.prepareSubmitTitle(agentId, request.targetRevertClock, request.content)
            } else {
                null
            }
            val result = admit(agentId, control)
            val accepted = toAccepted(control, result.admission)
            if (result.firstAdmission) sessionTitles?.launchPreparedTitle(prepared)
            accepted
        }
    }

    public suspend fun resume(agentId: AgentId, request: TurnControlRequests.AtRevertClock): TurnControlAccepted =
        accept(agentId, TurnControl.Resume(request.commandId, request.targetRevertClock))

    public suspend fun compact(agentId: AgentId, request: TurnControlRequests.Compact): TurnControlAccepted =
        accept(agentId, TurnControl.Compact(request.commandId, request.targetRevertClock, request.resume))

    /** CLI-only entry: binds once to the target's current revert clock under owner authorization. */
    public suspend fun compactAtCurrentClock(
        agentId: AgentId,
        commandId: String,
        resume: Boolean?,
    ): TurnControlAccepted = access.asOwner(agentId, AgentAction.Control) {
        val revertClock = sessions.currentRevertClock(agentId) ?: throw AgentNotFound()
        val control = TurnControl.Compact(commandId, revertClock, resume)
        toAccepted(control, admit(agentId, control).admission)
    }

    /**
     * Read-only outcome lookup for a manual `compact` command (`A71`).
     *
     * Checks the authoritative narrow receipt first (survives `revertTo`, not copied by fork),
     * then native `source_event_id`-bound legacy checkpoints/rejections (never sourceless scans,
     * which cannot distinguish fork-copied history after a revert past the fork boundary).
     * Reads the control queue outside the storage read snapshot to avoid holding a PG transaction
     * across Redis.
     */
    public suspend fun compactResult(agentId: AgentId, query: CompactResultQuery): CompactResult {
        if (query.commandId.isBlank() || '\u0000' in query.commandId) {
            throw AgentOperationRejected(SessionRejectionReason.INVALID_REQUEST, "commandId must not be blank or contain NUL.")
        }
        access.require(agentId, AgentAction.History)
        suspend fun readDurableOutcome(): Pair<TimelineHead, CompactResult?> =
            sessions.withAgentReadSnapshot(agentId) {
                val head = storage.currentHead()
                val receipt = storage.getManualCompactionReceipt(agentId, query.commandId)
                if (receipt != null) {
                    return@withAgentReadSnapshot head to receipt.toCompactResult(query.commandId, head.revertClock)
                }
                val legacy = if (query.targetRevertClock == null || head.revertClock == query.targetRevertClock) {
                    storage.findNativeLegacyCompactResult(query, head)
                } else {
                    null
                }
                head to legacy
            } ?: throw AgentNotFound()

        val (firstHead, firstDurable) = readDurableOutcome()
        if (firstDurable != null) return firstDurable

        val matchingQueued = mapTurnControlErrors {
            turnStore.listRawControlsWithVersion(agentId).entries.firstNotNullOfOrNull { entry ->
                val command = (entry as? QueuedControlEntry.Valid)?.control as? TurnControl.Compact
                command?.takeIf { it.commandId == query.commandId }
            }
        }
        if (matchingQueued != null &&
            (query.targetRevertClock == null || firstHead.revertClock == query.targetRevertClock || matchingQueued.targetRevertClock == null)
        ) {
            return CompactResult(
                commandId = query.commandId,
                targetRevertClock = query.targetRevertClock,
                observedRevertClock = firstHead.revertClock,
                status = CompactResultStatus.Queued,
            )
        }
        // Re-check durable state after queue observation to avoid missing a commit racing queue drain.
        val (secondHead, secondDurable) = readDurableOutcome()
        if (secondDurable != null) return secondDurable
        if (matchingQueued != null &&
            (query.targetRevertClock == null || secondHead.revertClock == query.targetRevertClock || matchingQueued.targetRevertClock == null)
        ) {
            return CompactResult(
                commandId = query.commandId,
                targetRevertClock = query.targetRevertClock,
                observedRevertClock = secondHead.revertClock,
                status = CompactResultStatus.Queued,
            )
        }
        val status = if (query.targetRevertClock != null && secondHead.revertClock != query.targetRevertClock) {
            CompactResultStatus.Superseded
        } else {
            CompactResultStatus.Unknown
        }
        return CompactResult(
            commandId = query.commandId,
            targetRevertClock = query.targetRevertClock,
            observedRevertClock = secondHead.revertClock,
            status = status,
        )
    }

    public suspend fun switchLlm(agentId: AgentId, request: TurnControlRequests.SwitchLlm): TurnControlAccepted {
        val intent = requireNotNull(request.intent) {
            "SwitchLlm requires a resolved ExecutionConfigurationIntent before admission."
        }
        require(!request.useCurrentRevertClock && request.rawCwd == null && request.unresolvedProvider == null) {
            "SwitchLlm Current/raw inputs must be resolved before admission."
        }
        return accept(
            agentId,
            TurnControl.ReconfigureExecution(request.commandId, request.targetRevertClock, intent, request.resume),
        )
    }

    public suspend fun revertTo(agentId: AgentId, request: TurnControlRequests.RevertTo): TurnControlAccepted {
        if (request.useCurrentRevertClock) {
            return revertAtCurrentClock(agentId, request.commandId, request.untilExclusive, request.resume)
        }
        val targetRevertClock = requireNotNull(request.targetRevertClock) {
            "RevertTo requires targetRevertClock when useCurrentRevertClock is false."
        }
        return accept(
            agentId,
            TurnControl.Revert(request.commandId, targetRevertClock, request.untilExclusive, request.resume),
        )
    }

    /** CLI-only entry: binds once to the target's current revert clock under owner authorization. */
    public suspend fun revertAtCurrentClock(
        agentId: AgentId,
        commandId: String,
        untilExclusive: Long,
        resume: Boolean,
    ): TurnControlAccepted = access.asOwner(agentId, AgentAction.Control) {
        val revertClock = sessions.currentRevertClock(agentId) ?: throw AgentNotFound()
        val control = TurnControl.Revert(commandId, revertClock, untilExclusive, resume)
        toAccepted(control, admit(agentId, control).admission)
    }

    private suspend fun accept(agentId: AgentId, control: TurnControl): TurnControlAccepted =
        toAccepted(control, enqueue(agentId, control, ControlDeduplicationScope.Client))

    // The repository fences both principals through admission, including non-interactive controls.
    private suspend fun admit(
        agentId: AgentId,
        control: TurnControl,
        scope: ControlDeduplicationScope = ControlDeduplicationScope.Client,
    ): InteractiveControlAdmissionResult = try {
        require(control.commandId.isNotBlank()) { "Command ID must not be blank." }
        sessions.admitInteractiveControl(agentId, control) {
            controls.admitVerifiedControl(agentId, control, scope)
        } ?: throw AgentNotFound()
    } catch (failure: TurnAgentDeletedException) {
        throw AgentNotFound(failure)
    } catch (failure: TurnNotAdmittedException) {
        throw AgentOperationRejected(
            SessionRejectionReason.UNAVAILABLE,
            failure.message ?: "Control admission unavailable.",
        ).apply { initCause(failure) }
    } catch (failure: InitialInputWaitTimeout) {
        throw AgentOperationRejected(SessionRejectionReason.UNAVAILABLE, "Initial input admission is still pending.")
            .apply { initCause(failure) }
    }

    private suspend inline fun <T> mapTurnControlErrors(block: () -> T): T = try {
        block()
    } catch (failure: TurnAgentDeletedException) {
        throw AgentNotFound(failure)
    } catch (failure: TurnNotAdmittedException) {
        throw AgentOperationRejected(
            SessionRejectionReason.UNAVAILABLE,
            failure.message ?: "Turn control queue is unavailable.",
        ).apply { initCause(failure) }
    }

    private fun toAccepted(control: TurnControl, admission: ControlAdmission): TurnControlAccepted = when (admission) {
        ControlAdmission.Accepted,
        ControlAdmission.AlreadyAccepted,
        -> TurnControlAccepted(control.commandId)

        ControlAdmission.PayloadConflict -> throw AgentOperationRejected(
            SessionRejectionReason.CONTROL_PAYLOAD_CONFLICT, "Command ID was already used with a different payload.",
        )

        ControlAdmission.WindowExpired -> throw AgentOperationRejected(
            SessionRejectionReason.UNAVAILABLE, "Control admission window expired.",
        )
    }

    public suspend fun readAgentCommits(
        agentId: AgentId,
        types: Set<CommitType> = CommitType.entries.toSet(),
        from: Long = 1L,
        to: Long? = null,
        first: Int? = null,
        last: Int? = null,
    ): AgentCommitPage {
        access.require(agentId, AgentAction.History)
        return sessions.withAgentReadSnapshot(agentId) {
            val head = storage.currentHead()
            val range = from..minOf(to ?: head.headIndex, head.headIndex)
            if (range.isEmpty()) return@withAgentReadSnapshot AgentCommitPage(head, range, emptyList(), hasMore = false)
            val limit = first ?: last ?: 20
            val direction = if (first != null) CommitGroupPageDirection.First else CommitGroupPageDirection.Last
            val page = storage.readCommitGroupPage(range, types, limit, direction, expectedRevertClock = head.revertClock)
            AgentCommitPage(head, range, page.groups, hasMore = page.hasMore)
        } ?: throw AgentNotFound()
    }

    private suspend fun <T : Any> readSnapshot(
        agentId: AgentId,
        read: suspend AgentSnapshotReadScope.(TimelineHead) -> T,
    ): T = mapRevertMismatch {
        sessions.withAgentReadSnapshot(agentId) {
            val current = storage.currentHead()
            if (current.headIndex == 0L) notInitialized()
            try {
                read(current)
            } catch (failure: AgentOperationRejected) {
                throw failure
            } catch (failure: IllegalArgumentException) {
                val code = if (failure is InvalidHistoryBoundaryException) SessionRejectionReason.INVALID_HISTORY_BOUNDARY
                else SessionRejectionReason.INVALID_REQUEST
                throw AgentOperationRejected(code, failure.message ?: "Invalid history query.").apply { initCause(failure) }
            }
        } ?: throw AgentNotFound()
    }
}

private fun notInitialized(): Nothing =
    throw AgentOperationRejected(SessionRejectionReason.AGENT_NOT_INITIALIZED, "Agent timeline is missing settings.")

private val SettingsCommitTypes: Set<CommitType> = setOf(CommitType.SnapshotLlmSettings)

/**
 * Callers must exclude pending AskUser snapshots before using this helper.
 *
 * @param pendingCommit Effective pending snapshot commit, or `null` when none exists at the cut.
 * @param stateCommit Independent selected state-bearing commit, or `null` when none exists.
 * @return The stop fence index, or `null` when the pending snapshot is absent, empty, contains a
 * non-await record, or is covered by a later/equal execution completion.
 */
private fun stoppablePendingSnapshotIndexAt(
    pendingCommit: IndexedAgentCommit?,
    stateCommit: IndexedAgentCommit?,
): Long? {
    if (pendingCommit == null) return null
    return stoppableParkedAwaitSnapshotIndex(
        pendingSnapshotIndex = pendingCommit.commitIndex,
        pendingItems = (pendingCommit.commit as? Snapshot.PendingTools)?.items.orEmpty(),
        stateCommitIndex = stateCommit?.commitIndex,
        stateIsExecutionCompletion = stateCommit?.commit?.isExecutionCompletion() == true,
        hasPendingAsk = false,
    )
}

private suspend fun KodexAgentStorage.readCore(
    head: TimelineHead,
    updatedAt: Instant?,
    userAnswers: Boolean,
    running: Boolean = false,
    sameCutHasPendingAsk: Boolean? = null,
): AgentCoreView {
    val clock = head.revertClock
    val index = head.headIndex
    suspend fun latest(types: Set<CommitType>) = getLastCommitsIn(1L..index, types, 1, clock).lastOrNull()

    val settings = getLastCommitsIn(1L..index, SettingsCommitTypes, 2, clock).ifEmpty { notInitialized() }
    val current = settings.last()
    val frontier = getStateAndPendingAt(clock, index)
    val earliestPendingAsk = if (userAnswers && sameCutHasPendingAsk != false) {
        readEarliestPendingAskUserAt(head)
    } else {
        null
    }
    val hasPendingAsk = when {
        userAnswers -> earliestPendingAsk != null
        sameCutHasPendingAsk != null -> sameCutHasPendingAsk
        frontier.state is AgentState.AwaitPending -> hasPendingAskUserAt(head)
        else -> false
    }
    val pendingSnapshotIndex = if (
        index > 0L &&
        !hasPendingAsk &&
        frontier.state is AgentState.AwaitPending
    ) {
        stoppablePendingSnapshotIndexAt(frontier.pendingCommit, frontier.stateCommit)
    } else {
        null
    }
    val checkpoint = latest(setOf(CommitType.CompactionPoint))
    // Share the first page: compaction resets context usage but not the speed window.
    val providerPage = getLastCommitsIn(
        1L..index,
        setOf(CommitType.LogProviderRequest),
        limit = TPS_WINDOW_SIZE,
        expectedRevertClock = clock,
    )
    val latestMeta = providerPage.lastOrNull { checkpoint == null || it.position > checkpoint.position }?.commit as? LlmRequestMeta
    val meta: LlmRequestMeta? = when {
        latestMeta == null -> null
        latestMeta.totalTokens != null -> latestMeta
        else -> {
            val lower = checkpoint?.commitIndex ?: 1L
            var upper = index
            var known: LlmRequestMeta? = null
            while (upper >= lower && known == null) {
                val page = getLastCommitsIn(
                    lower..upper,
                    setOf(CommitType.LogProviderRequest),
                    limit = 8,
                    expectedRevertClock = clock,
                )
                if (page.isEmpty()) break
                for (row in page.asReversed()) {
                    if (checkpoint != null && row.position <= checkpoint.position) continue
                    val candidate = row.commit as? LlmRequestMeta ?: continue
                    if (candidate.totalTokens != null) {
                        known = candidate
                        break
                    }
                }
                upper = page.first().commitIndex - 1L
            }
            known?.let {
                LlmRequestMeta.Usage(
                    totalTokens = it.totalTokens,
                    contextWindowTokens = latestMeta.contextWindowTokens ?: it.contextWindowTokens,
                )
            } ?: latestMeta
        }
    }
    val speed = readResponseTps(providerPage, clock)
    val state = frontier.toSnapshot(this, clock)
    return AgentCoreView(
        state = if (running) state.copy(value = AgentStateValue.Running(state.value)) else state,
        settings = current.commit as KodexAgentSettings,
        settingsCommitIndex = current.commitIndex,
        previousSettingsCwd = (settings.lastOrNull { it.commitIndex < current.commitIndex }?.commit as? KodexAgentSettings)?.cwd,
        pendingAsk = if (userAnswers) earliestPendingAsk else null,
        llmRequestMeta = meta,
        latestResponseTpsSample = speed,
        lastStreamInvalidatingIndex = lastStreamInvalidatingIndex(head),
        lastCompactionIndex = checkpoint?.commitIndex,
        activeTurnStart = findTurnStartCommit(index, clock)?.createdAt,
        updatedAt = updatedAt,
        pendingSnapshotIndex = pendingSnapshotIndex,
    )
}

private suspend fun KodexAgentStorage.readResponseTps(firstPage: List<IndexedAgentCommit>, clock: RevertClock): Tps? {
    val samples = mutableListOf<TpsObservation>()
    var latest: Tps? = null
    var bucket: Pair<String, String>? = null
    var remaining = 64
    var page = firstPage
    scan@ while (page.isNotEmpty()) {
        for (row in page.asReversed()) {
            // A complete commit group can contain multiple matching rows.
            if (remaining == 0) break@scan
            remaining--
            val response = row.commit as? LlmRequestMeta.Response ?: continue
            if (latest == null) latest = Tps(response.outputTokens, response.elapsedNanoseconds, response.timingScope)
            if (response.timingScope != LlmRequestMeta.ResponseTimingScope.ModelResponse) break@scan
            val diagnostics = response.diagnostics ?: break@scan
            val provider = diagnostics.responses?.providerId?.takeIf(String::isNotBlank) ?: break@scan
            val model = diagnostics.model?.takeIf(String::isNotBlank)
                ?: diagnostics.requestedModel?.takeIf(String::isNotBlank) ?: break@scan
            val key = provider to model
            if (bucket == null) bucket = key else if (bucket != key) break@scan
            val total = response.totalElapsedNanoseconds ?: response.ttftNanoseconds
                ?.takeIf { it <= Long.MAX_VALUE - response.elapsedNanoseconds }
                ?.let { it + response.elapsedNanoseconds } ?: break@scan
            samples.add(TpsObservation(response.outputTokens, total))
            if (samples.size == TPS_WINDOW_SIZE) break@scan
        }
        val upper = page.first().commitIndex - 1L
        if (remaining == 0 || upper < 1L || page.size < TPS_WINDOW_SIZE) break
        page = getLastCommitsIn(
            1L..upper,
            setOf(CommitType.LogProviderRequest),
            limit = minOf(TPS_WINDOW_SIZE, remaining),
            expectedRevertClock = clock,
        )
    }
    if (samples.isEmpty()) return latest
    val estimate = estimateTpsWindow(samples)
    return latest?.copy(
        estimateMode = estimate.estimateMode,
        decodeTps = estimate.decodeTps,
        effectiveE2eTps = estimate.effectiveE2eTps,
        fixedOverheadNs = estimate.fixedOverheadNs,
        windowSampleCount = estimate.windowSampleCount,
    )
}

public fun StoredAgentSummary.toSubagentSummary(
    activeAgentIds: Set<AgentId>,
    onlineEnvironments: Set<String>,
): SubagentSummary = SubagentSummary(
    agentId = identity.agentId,
    parentAgentId = identity.parentAgentId,
    rootAgentId = identity.rootAgentId,
    name = name,
    cwd = cwd,
    providerConfig = providerConfig,
    state = state.toAgentStateValue().let { if (identity.agentId in activeAgentIds) AgentStateValue.Running(it) else it },
    updatedAt = updatedAt,
    online = cwd.environmentId in onlineEnvironments,
    createdAt = createdAt,
    hasPendingAsk = hasPendingAsk,
)

public fun AgentState.toAgentStateValue(): AgentStateValue = when (this) {
    AgentState.Empty -> AgentStateValue.Empty
    AgentState.UserMessage -> AgentStateValue.UserMessage
    AgentState.AssistantCommentary -> AgentStateValue.AssistantMessage
    AgentState.Completed.Success -> AgentStateValue.Completed.Success
    is AgentState.Completed.Failure -> AgentStateValue.Completed.Failure(reason, cancelled)
    is AgentState.ToolPending -> AgentStateValue.ToolPending(events)
    is AgentState.AwaitPending -> AgentStateValue.AwaitPending(events)
    AgentState.ToolCompleted -> AgentStateValue.ToolCompleted
    AgentState.Resuming -> AgentStateValue.Resuming
}

private fun ManualCompactionReceipt.toCompactResult(
    requestedCommandId: String,
    observedRevertClock: RevertClock,
): CompactResult = when (val result = outcome) {
    is ManualCompactionOutcome.Compacted -> CompactResult(
        commandId = requestedCommandId,
        targetRevertClock = targetRevertClock?.let(::RevertClock),
        observedRevertClock = observedRevertClock,
        status = CompactResultStatus.Compacted,
        executedRevertClock = RevertClock(executedRevertClock),
        resumeIntent = resumeIntent,
        executionFollowup = executionFollowup,
        checkpointIndex = result.checkpointIndex,
        createdAt = createdAt,
    )
    is ManualCompactionOutcome.Unchanged -> CompactResult(
        commandId = requestedCommandId,
        targetRevertClock = targetRevertClock?.let(::RevertClock),
        observedRevertClock = observedRevertClock,
        status = CompactResultStatus.Unchanged,
        executedRevertClock = RevertClock(executedRevertClock),
        resumeIntent = resumeIntent,
        executionFollowup = executionFollowup,
        reason = result.reason,
        createdAt = createdAt,
    )
}

private suspend fun KodexAgentStorage.findNativeLegacyCompactResult(
    query: CompactResultQuery,
    head: TimelineHead,
): CompactResult? {
    // Only source_event_id proves native segment ownership: fork clears source_event_id to NULL.
    val source = findSourceRow("control:${query.commandId}", head) ?: return null
    return when (val commit = source.commit) {
        is CompactionPoint -> if (commit.commandId == null || commit.commandId == query.commandId) {
            CompactResult(
                commandId = query.commandId,
                targetRevertClock = query.targetRevertClock,
                observedRevertClock = head.revertClock,
                status = CompactResultStatus.Compacted,
                executedRevertClock = head.revertClock,
                checkpointIndex = source.commitIndex,
            )
        } else {
            null
        }
        is IndexEvent.NoSteer.CompactionRejected -> if (commit.compaction.commandId == query.commandId) {
            CompactResult(
                commandId = query.commandId,
                targetRevertClock = query.targetRevertClock,
                observedRevertClock = head.revertClock,
                status = CompactResultStatus.Rejected,
                executedRevertClock = head.revertClock,
                reason = commit.compaction.reason ?: commit.message,
            )
        } else {
            null
        }
        else -> null
    }
}

private suspend fun AgentStateAndPending.toSnapshot(
    storage: KodexAgentStorage,
    revertClock: RevertClock,
): AgentStateSnapshot = AgentStateSnapshot(
    value = state.toAgentStateValue(),
    pending = pending,
    canResume = state.canResume,
    canCompact = storage.canManuallyCompact(this, revertClock, allowInterruptAndUnchanged = true),
)
