package io.github.stream29.kodex.agentsession

import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentsession.contract.AgentSnapshotReadScope
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentsession.contract.TurnApplicationService
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentStateAndPending
import io.github.stream29.kodex.agentstate.contract.canCompact
import io.github.stream29.kodex.agentstate.contract.canCompactFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.canResume
import io.github.stream29.kodex.agentstate.contract.canResumeFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.errorPredecessorAt
import io.github.stream29.kodex.agentstate.contract.getStateAndPendingAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentstorage.contract.InvalidHistoryBoundaryException
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.findTurnStartCommit
import io.github.stream29.kodex.agentstorage.contract.lastStreamInvalidatingIndex
import io.github.stream29.kodex.agentstorage.contract.readHistory
import io.github.stream29.kodex.agentstorage.contract.readHistoryWindow
import io.github.stream29.kodex.agentstorage.contract.requireHistoryBoundary
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStopReason
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.eventbus.contract.AgentControlSubmission
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.TimelineHeadBus
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentCoreView
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.Metadata
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.Tps
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlin.time.Clock
import kotlin.time.Instant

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
    public val range: IntRange,
    public val groups: List<List<IndexedAgentCommit>>,
    public val hasMore: Boolean,
)

private data class InteractiveTurnSubmission(
    val accepted: TurnControlAccepted,
    val firstAdmission: Boolean,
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
) : TurnApplicationService {
    private val access = AgentAccess(sessions, checkAdmission)
    private val streams = RuntimeStreams(access, turnStore, streaming)

    public suspend fun getHead(agentId: AgentId): TimelineHead = access.storage(agentId).currentHead()

    public suspend fun snapshot(agentId: AgentId, query: AgentSnapshotQuery): AgentSnapshotResult {
        access.checkAdmission()
        val result = when (query) {
            is AgentSnapshotQuery.Core -> {
                val userAnswers = access.record(agentId).parentAgentId == null
                readSnapshot(agentId) { current ->
                    val head = query.atHead
                    current.requireHistoryBoundary(head)
                    if (head.headIndex == -1) notInitialized()
                    val updatedAt = storage.getLastCommitsIn(0..head.headIndex, AgentCommitType.All, 1, head.revertClock)
                        .lastOrNull()?.createdAt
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
                    AgentSnapshotResult.Open(
                        head = head,
                        core = storage.readCore(
                            head, selected.updatedAt, userAnswers = summary.identity.parentAgentId == null,
                            running = agentId in active,
                        ),
                        window = storage.readHistoryWindow(query.window, head),
                        metadata = Metadata(
                            selected, neighbors.parent?.toSubagentSummary(active, online), neighbors.selectedSessionLifecycle,
                        ),
                    )
                }
            }
        }
        val key = result.core.settings.acpBridgeKey(agentId) ?: return result
        val options = acp?.observeConfigOptions(key)?.first().orEmpty()
        val core = result.core.copy(acpConfigOptions = options)
        return when (result) {
            is AgentSnapshotResult.Open -> result.copy(core = core)
            is AgentSnapshotResult.Core -> result.copy(core = core)
        }
    }

    public suspend fun history(agentId: AgentId, query: AgentHistoryQuery): AgentHistoryResult {
        access.checkAdmission()
        return readSnapshot(agentId) { current ->
            val head = query.atHead ?: current
            current.requireHistoryBoundary(head)
            storage.readSettings(head, limit = 1)
            storage.readHistory(query, current)
        }
    }

    public suspend fun getAgentStatusSnapshot(agentId: AgentId): AgentStatusSnapshot {
        val record = access.record(agentId)
        val storage = access.storage(agentId)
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

    public suspend fun appendMessageCommit(agentId: AgentId, message: String): IndexedAgentCommit {
        access.record(agentId)
        val problem = when {
            message.isBlank() -> "Commit message must not be blank."
            '\u0000' in message -> "Commit message must not contain NUL."
            message.encodeToByteArray().size > 65_536 -> "Commit message must not exceed 64 KiB in UTF-8."
            else -> null
        }
        if (problem != null) throw AgentOperationRejected(BusinessErrorCode.INVALID_REQUEST, problem)

        val storage = access.mutableStorage(agentId)
        val commit = storage.appendMessageCommit(message, timestamp = clock.now())
        headBus.publishDurableHead(agentId, storage)
        return commit
    }

    public suspend fun getStateAt(agentId: AgentId, revertClock: RevertClock, commitIndex: Int): AgentStateSnapshot =
        mapRevertMismatch {
            require(commitIndex >= -1)
            val storage = access.storage(agentId)
            val head = storage.currentHead()
            if (head.revertClock != revertClock) {
                throw RevertClockMismatchException(revertClock, head.revertClock)
            }
            if (commitIndex > head.headIndex) {
                throw AgentOperationRejected(BusinessErrorCode.INVALID_HISTORY_BOUNDARY, "Position is beyond the current head.")
            }
            storage.getStateAndPendingAt(revertClock, commitIndex).toSnapshot(storage, revertClock, commitIndex)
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
        access.record(agentId)
        return controls.admitVerifiedControl(agentId, control, deduplicationScope)
    }

    public override suspend fun stop(
        agentId: AgentId,
        expectedLeaseId: TurnLeaseId?,
        reason: TurnStopReason,
    ): StopResult {
        access.record(agentId)
        return controls.stop(agentId, expectedLeaseId, reason)
    }

    public suspend fun stop(agentId: AgentId, request: AgentControlStopRequest): StopResult =
        stop(agentId, request.expectedLeaseId, TurnStopReason.Cancelled)

    public suspend fun throwTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId, message: String): StopResult {
        val caller = callerContext.currentCaller()
        if (caller == null || caller.agentId != agentId) {
            throw AgentOperationRejected(BusinessErrorCode.FORBIDDEN, "Throw requires the calling Agent's own invocation.")
        }
        invocations.requireLive(caller.agentId, caller.invocationId)
        return stop(agentId, expectedLeaseId, TurnStopReason.Failed(message))
    }

    public suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit): TurnControlAccepted {
        val prepared = sessionTitles?.prepareSubmitTitle(agentId, request.targetEpoch, request.content)
        val (accepted, firstAdmission) = submitWithAdmission(agentId, request)
        if (firstAdmission) {
            sessionTitles?.launchPreparedTitle(prepared)
        }
        return accepted
    }

    public suspend fun resume(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted =
        acceptInteractive(agentId, TurnControl.Resume(request.commandId, request.targetEpoch)).accepted

    public suspend fun compact(agentId: AgentId, request: TurnControlRequests.Compact): TurnControlAccepted =
        acceptNonInteractive(agentId, TurnControl.Compact(request.commandId, request.targetEpoch, request.resume))

    public suspend fun switchLlm(agentId: AgentId, request: TurnControlRequests.SwitchLlm): TurnControlAccepted =
        acceptNonInteractive(
            agentId,
            TurnControl.ReconfigureExecution(request.commandId, request.targetEpoch, request.intent, request.resume),
        )

    public suspend fun revertTo(agentId: AgentId, request: TurnControlRequests.RevertTo): TurnControlAccepted =
        acceptNonInteractive(
            agentId,
            TurnControl.Revert(request.commandId, request.targetEpoch, request.untilExclusive, request.resume),
        )

    public suspend fun clearPending(agentId: AgentId, request: TurnControlRequests.ClearPending): TurnControlAccepted =
        acceptNonInteractive(
            agentId,
            TurnControl.ClearPending(
                request.commandId,
                request.targetEpoch,
                includeAwaits = request.includeAwaits,
                resume = request.resume,
            ),
        )

    private suspend fun submitWithAdmission(
        agentId: AgentId,
        request: TurnControlRequests.Submit,
    ): InteractiveTurnSubmission {
        invocations.requireLive(agentId, request.expectedInvocationId)
        val events = if (request.content.isEmpty()) emptyList() else
            listOf(StableUserMessage(request.content).withVerifiedAuthor({ access.record(it) }, callerContext, invocations))
        return acceptInteractive(agentId, TurnControl.Steer(request.commandId, request.targetEpoch, events))
    }

    private suspend fun acceptInteractive(
        agentId: AgentId,
        control: TurnControl,
    ): InteractiveTurnSubmission {
        access.record(agentId)
        require(control.commandId.isNotBlank()) { "Command ID must not be blank." }
        require(control !is TurnControl.Steer || control.events.isNotEmpty()) { "Steer must contain events." }
        val result = sessions.admitInteractiveControl(agentId, control) {
            controls.admitVerifiedControl(agentId, control, ControlDeduplicationScope.Client)
        } ?: throw AgentNotFound()
        return InteractiveTurnSubmission(toAccepted(control, result.admission), result.firstAdmission)
    }

    private suspend fun acceptNonInteractive(agentId: AgentId, control: TurnControl): TurnControlAccepted {
        access.record(agentId)
        require(control.commandId.isNotBlank()) { "Command ID must not be blank." }
        return toAccepted(control, controls.admitVerifiedControl(agentId, control, ControlDeduplicationScope.Client))
    }

    private fun toAccepted(control: TurnControl, admission: ControlAdmission): TurnControlAccepted = when (admission) {
        ControlAdmission.Accepted,
        ControlAdmission.AlreadyAccepted,
        -> TurnControlAccepted(control.commandId)

        ControlAdmission.PayloadConflict -> throw AgentOperationRejected(
            BusinessErrorCode.CONTROL_PAYLOAD_CONFLICT, "Command ID was already used with a different payload.",
        )

        ControlAdmission.WindowExpired -> throw AgentOperationRejected(
            BusinessErrorCode.UNAVAILABLE, "Control admission window expired.",
        )
    }

    private suspend fun <T : Any> readSnapshot(
        agentId: AgentId,
        read: suspend AgentSnapshotReadScope.(TimelineHead) -> T,
    ): T = mapRevertMismatch {
        sessions.withAgentReadSnapshot(agentId) {
            val current = storage.currentHead()
            if (current.headIndex == -1) notInitialized()
            try {
                read(current)
            } catch (failure: AgentOperationRejected) {
                throw failure
            } catch (failure: IllegalArgumentException) {
                val code = if (failure is InvalidHistoryBoundaryException) BusinessErrorCode.INVALID_HISTORY_BOUNDARY
                else BusinessErrorCode.INVALID_REQUEST
                throw AgentOperationRejected(code, failure.message ?: "Invalid history query.").apply { initCause(failure) }
            }
        } ?: throw AgentNotFound()
    }
}

private fun notInitialized(): Nothing =
    throw AgentOperationRejected(BusinessErrorCode.AGENT_NOT_INITIALIZED, "Agent timeline is missing settings.")

private suspend fun KodexAgentStorage.readSettings(head: TimelineHead, limit: Int): List<IndexedAgentCommit> =
    getLastCommitsIn(0..head.headIndex, AgentCommitType.SettingsTypes, limit, head.revertClock)
        .ifEmpty { notInitialized() }

private suspend fun KodexAgentStorage.readCore(
    head: TimelineHead,
    updatedAt: Instant?,
    userAnswers: Boolean,
    running: Boolean = false,
): AgentCoreView {
    val clock = head.revertClock
    val index = head.headIndex
    suspend fun latest(types: Set<AgentCommitType>) = getLastCommitsIn(0..index, types, 1, clock).lastOrNull()

    val settings = readSettings(head, limit = 2)
    val current = settings.last()
    val frontier = getStateAndPendingAt(clock, index)
    val meta = latest(AgentCommitType.LlmRequestMetaTypes)?.commit as? LlmRequestMeta
    val response = meta as? LlmRequestMeta.Response ?: if (meta == null) null
        else latest(setOf(AgentCommitType.LlmRequestMetaResponse))?.commit as? LlmRequestMeta.Response
    val state = frontier.toSnapshot(this, clock, index)
    return AgentCoreView(
        state = if (running) AgentStateSnapshot(AgentStateValue.Running(state.value), state.pending) else state,
        settings = current.commit as KodexAgentSettings,
        settingsCommitIndex = current.index,
        previousSettingsCwd = (settings.lastOrNull { it.index < current.index }?.commit as? KodexAgentSettings)?.cwd,
        ask = if (userAnswers) latest(AgentCommitType.AskUserTypes)?.commit as? AskUserSnapshot else null,
        pending = frontier.pending,
        llmRequestMeta = meta,
        latestResponseTpsSample = response?.let { Tps(it.outputTokens, it.elapsedNanoseconds, it.timingScope) },
        lastStreamInvalidatingIndex = lastStreamInvalidatingIndex(head),
        lastCompactionIndex = latest(AgentCommitType.CompactionCheckpointTypes)?.index,
        activeTurnStart = findTurnStartCommit(index, clock)?.createdAt,
        updatedAt = updatedAt,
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
    hasPendingAsk = identity.parentAgentId == null && hasPendingAsk,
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

private suspend fun AgentStateAndPending.toSnapshot(
    storage: KodexAgentStorage,
    revertClock: RevertClock,
    commitIndex: Int,
): AgentStateSnapshot {
    val phase = state
    val predecessor = if (phase is AgentState.Completed.Failure) storage.errorPredecessorAt(revertClock, commitIndex) else null
    return AgentStateSnapshot(
        phase.toAgentStateValue(), pending,
        canResume = predecessor?.canResumeFromErrorPredecessor ?: phase.canResume,
        canCompact = predecessor?.canCompactFromErrorPredecessor ?: phase.canCompact,
    )
}

public suspend fun SessionApplicationService.readAgentCommits(
    agentId: AgentId,
    types: Set<AgentCommitType> = AgentCommitType.All,
    from: Int = 0,
    to: Int? = null,
    first: Int? = null,
    last: Int? = null,
    expectedEpoch: RevertClock? = null,
): AgentCommitPage {
    return withAgentReadSnapshot(agentId) {
        val head = storage.currentHead()
        if (expectedEpoch != null && expectedEpoch != head.revertClock) {
            throw RevertClockMismatchException(expectedEpoch, head.revertClock)
        }
        val range = from..minOf(to ?: head.headIndex, head.headIndex)
        if (range.isEmpty()) return@withAgentReadSnapshot AgentCommitPage(head, range, emptyList(), hasMore = false)
        val limit = first ?: last ?: 20
        // Storage selects distinct indices after filtering and always returns ascending (index, ordinal).
        val commits = if (first != null) {
            storage.getFirstCommitsIn(range, types, limit + 1, expectedRevertClock = head.revertClock)
        } else {
            storage.getLastCommitsIn(range, types, limit + 1, expectedRevertClock = head.revertClock)
        }
        val groups = commits.groupBy { it.index }.values.toList()
        val visible = if (first != null) groups.take(limit) else groups.takeLast(limit)
        AgentCommitPage(head, range, visible, hasMore = groups.size > limit)
    } ?: throw AgentNotFound()
}
