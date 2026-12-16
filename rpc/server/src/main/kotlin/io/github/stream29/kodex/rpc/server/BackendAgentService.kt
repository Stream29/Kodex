package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.rpc.models.AgentReopenReceipt

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agenteventbus.AgentControlSubmission
import io.github.stream29.kodex.agenteventbus.AskUserAnswerTransaction
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.contract.AgentSnapshotReadScope
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.canCompactFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.canResumeFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.errorPredecessorAt
import io.github.stream29.kodex.agentstate.contract.getStateAndPendingAt
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.contract.InvalidHistoryBoundaryException
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstorage.contract.findTurnStartCommit
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.contract.lastStreamInvalidatingIndex
import io.github.stream29.kodex.agentstorage.contract.readHistory
import io.github.stream29.kodex.agentstorage.contract.readHistoryWindow
import io.github.stream29.kodex.agentstorage.contract.requireHistoryBoundary
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.auth.BackendProviderStore
import io.github.stream29.kodex.cli.sessiontitle.BackendSessionTitleService
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.rpc.contract.http.AgentStatePosition
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.models.AgentCompletionReceipt
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentCoreView
import io.github.stream29.kodex.rpc.models.AgentHistoryQuery
import io.github.stream29.kodex.rpc.models.AgentHistoryResult
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.Metadata
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.Tps
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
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
    public val completionEpoch: Long,
    public val completionEventId: String?,
)

/** The v0.15 facade. The narrower services own writes; reads never acquire an execution owner. */
public class BackendAgentService internal constructor(
    private val sessions: SessionApplicationService,
    private val turnStore: TurnStore,
    controls: AgentControlSubmission,
    answerTransaction: AskUserAnswerTransaction,
    streaming: StreamingContentReader,
    private val invocations: AgentInvocationVerifier,
    private val acp: AcpBridgeRegistry?,
    private val subagents: BackendSubagentSpawner,
    checkAdmission: () -> Unit,
    onNotification: (Notification) -> Unit,
    private val clock: Clock,
    private val environments: suspend () -> List<EnvironmentDescriptor>,
    private val client: OpenAiClient? = null,
    private val providerStore: BackendProviderStore? = null,
    private val sessionTitles: BackendSessionTitleService? = null,
) {
    private val access = AgentAccess(sessions, checkAdmission)
    private val streams = RuntimeStreams(access, turnStore, streaming)
    internal val turns = BackendTurnService(access, sessions, controls, invocations)
    internal val asks = BackendAskUserService(access, answerTransaction, turnStore, onNotification)

    public suspend fun getHead(agentId: AgentId): TimelineHead = access.storage(agentId).currentHead()

    public suspend fun snapshot(agentId: AgentId, query: AgentSnapshotQuery): AgentSnapshotResult {
        access.checkAdmission()
        return when (query) {
            is AgentSnapshotQuery.Core -> readSnapshot(agentId) { current ->
                val head = query.atHead
                current.requireHistoryBoundary(head)
                if (head.headIndex == -1) notInitialized()
                val updatedAt = storage.getLastCommitsIn(0..head.headIndex, AgentCommitType.All, 1, head.revertClock)
                    .lastOrNull()?.createdAt
                AgentSnapshotResult.Core(head, storage.readCore(head, updatedAt))
            }
            is AgentSnapshotQuery.Open -> {
                val active = turnStore.listActiveAgents()
                val online = environments().filter { it.status == EnvironmentStatus.Online }
                    .mapTo(hashSetOf()) { it.environmentId.value }
                readSnapshot(agentId) { head ->
                    val neighbors = readNeighborhood(agentId, includeChildren = false, activeAgentIds = active)
                        ?: throw AgentNotFound()
                    val selected = checkNotNull(neighbors.selected).toSubagentSummary(active, online)
                    AgentSnapshotResult.Open(
                        head = head,
                        core = storage.readCore(head, selected.updatedAt),
                        window = storage.readHistoryWindow(query.window, head),
                        metadata = Metadata(
                            selected, neighbors.parent?.toSubagentSummary(active, online), neighbors.selectedSessionLifecycle,
                        ),
                    )
                }
            }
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

    public suspend fun getAgentStatusSnapshot(agentId: AgentId): AgentStatusSnapshot {
        val record = access.record(agentId)
        val storage = access.storage(agentId)
        val barrier = storage.currentTurnBarrier()
        val active = barrier.activeLeaseId != null
        val turnClock = barrier.turnClock
        return AgentStatusSnapshot(
            agentId = record.agentId,
            rootAgentId = record.rootAgentId,
            parentAgentId = record.parentAgentId,
            active = active,
            turnClock = turnClock,
            currentStopEventId = if (active) DynamicEventId.Stopped(agentId, turnClock).encode() else null,
            lastStopEventId = barrier.stoppedThrough
                .takeIf { it.value > 0L }
                ?.let { DynamicEventId.Stopped(agentId, it).encode() },
            nextStopEventId = if (turnClock.value < Long.MAX_VALUE) {
                DynamicEventId.Stopped(agentId, TurnClock(turnClock.value + 1L)).encode()
            } else {
                null
            },
            completionEpoch = record.completionEpoch,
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
        turnStore.publishDurableHead(agentId, storage)
        return commit
    }

    public suspend fun getStateAt(position: AgentStatePosition): AgentStateSnapshot = mapRevertMismatch {
        val storage = access.storage(position.agentId)
        val head = storage.currentHead()
        if (head.revertClock != position.revertClock) {
            throw RevertClockMismatchException(position.revertClock, head.revertClock)
        }
        if (position.commitIndex > head.headIndex) {
            throw AgentOperationRejected(BusinessErrorCode.INVALID_HISTORY_BOUNDARY, "Position is beyond the current head.")
        }
        storage.getStateAt(position.revertClock, position.commitIndex)
            .toSnapshot(storage, position.revertClock, position.commitIndex)
    }

    public fun observeHead(agentId: AgentId): Flow<TimelineHead> = streams.head(agentId)
    public fun observeTurnState(agentId: AgentId): Flow<TurnState> = streams.turnState(agentId)
    public fun observeControlsSnapshot(agentId: AgentId): Flow<ControlsSnapshot> = streams.controls(agentId)
    public fun observeStreamingContent(agentId: AgentId, cursor: StreamingCursor): Flow<StreamingContentFrame> =
        streams.content(agentId, cursor)

    public suspend fun countCommitsIn(agentId: AgentId, request: BusinessRequests.HistoryCount): Int =
        mapRevertMismatch(BusinessErrorCode.CACHE_NONCE_MISMATCH) {
            access.storage(agentId).countCommitsIn(
                request.fromInclusive..request.toInclusive, request.types, RevertClock(request.cacheNonce),
            )
        }

    public suspend fun getFirstCommitsIn(agentId: AgentId, request: BusinessRequests.HistoryPage): List<IndexedAgentCommit> =
        mapRevertMismatch(BusinessErrorCode.CACHE_NONCE_MISMATCH) {
            access.storage(agentId).getFirstCommitsIn(
                request.fromInclusive..request.toInclusive, request.types, request.limit, RevertClock(request.cacheNonce),
            )
        }

    public suspend fun getLastCommitsIn(agentId: AgentId, request: BusinessRequests.HistoryPage): List<IndexedAgentCommit> =
        mapRevertMismatch(BusinessErrorCode.CACHE_NONCE_MISMATCH) {
            access.storage(agentId).getLastCommitsIn(
                request.fromInclusive..request.toInclusive, request.types, request.limit, RevertClock(request.cacheNonce),
            )
        }

    public suspend fun summarizeWorkIntervals(agentId: AgentId, request: BusinessRequests.WorkIntervals): List<WorkIntervalSummary> =
        mapRevertMismatch(BusinessErrorCode.CACHE_NONCE_MISMATCH) {
            val storage = access.storage(agentId)
            val expected = RevertClock(request.cacheNonce)
            suspend fun verifyGeneration() {
                val actual = storage.currentHead().revertClock
                if (actual != expected) throw RevertClockMismatchException(expected, actual)
            }
            verifyGeneration()
            storage.summarizeWorkIntervals(request.ranges).also { verifyGeneration() }
        }

    public suspend fun getSessionName(agentId: AgentId): String? {
        if (access.record(agentId).parentAgentId != null) throw SessionNotFound()
        return sessions.getSessionName(agentId)
    }

    public suspend fun renameSession(agentId: AgentId, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) throw AgentOperationRejected(BusinessErrorCode.INVALID_REQUEST, "Session name must not be blank.")
        if (access.record(agentId).parentAgentId != null) throw SessionNotFound()
        sessions.renameSession(agentId, trimmed)
    }

    public suspend fun compareAndSetSettings(
        agentId: AgentId,
        expect: KodexAgentSettings,
        update: KodexAgentSettings,
    ): Boolean {
        val record = access.record(agentId)
        val storage = access.mutableStorage(agentId)
        return withContext(NonCancellable) {
            var matched = false
            try {
                val index = storage.patchSettingsIfAt(storage.currentHead().revertClock, timestamp = clock.now()) { current ->
                    if (current != expect) return@patchSettingsIfAt null
                    require(expect.cwd == update.cwd && expect.runner == update.runner) { "Use SwitchLlm for execution settings." }
                    if (record.parentAgentId == null && expect.name != update.name) {
                        throw AgentOperationRejected(BusinessErrorCode.INVALID_SETTINGS, "Use renameSession to rename a Session.")
                    }
                    matched = true
                    update
                }
                if (index != null) turnStore.publishDurableHead(agentId, storage)
            } catch (_: RevertClockMismatchException) {
                return@withContext false
            }
            matched
        }
    }

    public suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit): TurnControlAccepted {
        val prepared = sessionTitles?.prepareSubmitTitle(agentId, request.targetEpoch, request.content)
        val (accepted, firstAdmission) = turns.submitWithAdmission(agentId, request)
        if (firstAdmission) {
            sessionTitles?.launchPreparedTitle(prepared)
        }
        return accepted
    }

    public suspend fun resume(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted = turns.resume(agentId, request)
    public suspend fun compact(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted = turns.compact(agentId, request)
    public suspend fun switchLlm(agentId: AgentId, request: TurnControlRequests.SwitchLlm): TurnControlAccepted =
        turns.switchLlm(agentId, request)
    public suspend fun revertTo(agentId: AgentId, request: TurnControlRequests.RevertTo): TurnControlAccepted =
        turns.revertTo(agentId, request)
    public suspend fun clearPending(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted =
        turns.clearPending(agentId, request)
    public suspend fun stop(agentId: AgentId, request: AgentControlStopRequest): StopResult = turns.stop(agentId, request.expectedLeaseId)

    public suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult = subagents.spawn(request)

    public suspend fun completeAgent(
        agentId: AgentId,
        request: BusinessRequests.CompleteAgent,
    ): AgentCompletionReceipt {
        val record = access.record(agentId)
        if (record.parentAgentId == null) {
            throw AgentOperationRejected(
                BusinessErrorCode.INVALID_REQUEST,
                "Root Sessions cannot be completed; use session archive instead.",
            )
        }
        invocations.requireLive(agentId, request.expectedInvocationId)
        val reason = request.reason
        require(reason == null || request.outcome == AgentCompletionOutcome.Failure && '\u0000' !in reason) {
            "A completion reason is only valid for failure and must not contain NUL."
        }
        return withContext(NonCancellable) {
            val completion = sessions.completeAgent(agentId, request.outcome, reason)
            AgentCompletionReceipt(agentId, completion.outcome, completion.completionEventId)
        }
    }

    public suspend fun reopenAgent(agentId: AgentId): AgentReopenReceipt {
        val record = access.record(agentId)
        if (record.parentAgentId == null) {
            throw AgentOperationRejected(
                BusinessErrorCode.INVALID_REQUEST,
                "Root Sessions cannot be reopened; use session unarchive instead.",
            )
        }
        val result = sessions.reopenAgentWithResult(agentId)
        return AgentReopenReceipt(agentId, result.transitioned, result.completionEventId)
    }

    public suspend fun createAskUser(agentId: AgentId, request: BusinessRequests.CreateAsk): AskUserEntry =
        asks.create(agentId, request.arguments, request.deliveryMode)

    public suspend fun createAskUserWithRevertClock(
        agentId: AgentId,
        request: BusinessRequests.CreateAsk,
    ): Pair<AskUserEntry, RevertClock> = asks.createWithRevertClock(agentId, request.arguments, request.deliveryMode)

    public suspend fun readAskUserAtCurrentEpoch(agentId: AgentId, askId: AskId): Pair<AskUserEntry, RevertClock>? =
        asks.readEntryAtCurrentEpoch(agentId, askId)

    public suspend fun readAskUserAtEpoch(
        agentId: AgentId,
        askId: AskId,
        expectedRevertClock: RevertClock,
    ): AskUserEntry? = asks.readEntryAtEpoch(agentId, askId, expectedRevertClock)

    public suspend fun submitAskUserAnswer(
        agentId: AgentId, askId: AskId, request: BusinessRequests.SubmitAnswer,
    ): AskUserEntry = asks.submitAnswer(agentId, askId, request)

    /** Keep admission, epoch fencing and post-commit notification common to both creation transactions. */
    public suspend fun <T> createAskUserAndNotify(
        agentId: AgentId,
        create: suspend (MutableKodexAgentStorage, RevertClock) -> Pair<AskUserEntry, T>,
    ): T = asks.createAndNotify(agentId, create)

    public suspend fun cancelAskUser(
        agentId: AgentId,
        askId: AskId,
        reason: AskUserCancellationReason,
        expectedRevertClock: RevertClock,
    ): AskUserEntry? = asks.cancel(agentId, askId, reason, expectedRevertClock)

    public suspend fun runWebSearch(agentId: AgentId, commands: SearchCommands): SearchResponse {
        val record = access.record(agentId)
        val settings = access.storage(agentId).getSettingsAtOrNull(Int.MAX_VALUE) ?: throw AgentNotFound()
        val openAi = client ?: throw AgentProviderUnavailable("Web Search is not configured.")
        val route = providerStore?.resolveWebSearchTarget { throw AgentProviderUnavailable(it) }
            ?: throw AgentProviderUnavailable("No Web Search provider is configured.")
        val sessionId = settings.threadId.ifEmpty { settings.firstWindowId.ifEmpty { "agent:${record.rootAgentId}" } }
        return openAi.searchForCli(commands, sessionId, route)
    }

    public suspend fun generateImage(agentId: AgentId, arguments: ImageGenToolArguments): GeneratedImagePayload {
        access.record(agentId)
        val openAi = client ?: throw AgentProviderUnavailable("Image Generation is not configured.")
        val (target, model) = providerStore?.resolveImageTarget()
            ?: throw AgentProviderUnavailable("No Image Generation provider is configured.")
        return openAi.generateImageForCli(arguments, imageModel = model, target = target)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    public fun observeAcpConfigOptions(agentId: AgentId): Flow<List<AcpConfigOption>> = streams.head(agentId)
        .map { access.storage(agentId).getSettingsAtOrNull(it.headIndex.coerceAtLeast(0))?.acpBridgeKey(agentId) }
        .distinctUntilChanged()
        .flatMapLatest { key -> if (key == null || acp == null) flowOf(emptyList()) else acp.observeConfigOptions(key) }
        .distinctUntilChanged()

    public suspend fun getAcpConfigOptions(agentId: AgentId): List<AcpConfigOption> = observeAcpConfigOptions(agentId).first()

}

internal class AgentAccess(private val agents: AgentReadService, val checkAdmission: () -> Unit) {
    suspend fun record(agentId: AgentId): StoredAgent {
        checkAdmission()
        return agents.getAgentRecord(agentId) ?: throw AgentNotFound()
    }

    suspend fun storage(agentId: AgentId): KodexAgentStorage {
        checkAdmission()
        return agents.getAgentStorage(agentId) ?: throw AgentNotFound()
    }

    suspend fun mutableStorage(agentId: AgentId): MutableKodexAgentStorage =
        checkNotNull(storage(agentId) as? MutableKodexAgentStorage) { "Agent $agentId storage is read-only." }
}

private fun notInitialized(): Nothing =
    throw AgentOperationRejected(BusinessErrorCode.AGENT_NOT_INITIALIZED, "Agent timeline is missing settings.")

private suspend fun KodexAgentStorage.readSettings(head: TimelineHead, limit: Int): List<IndexedAgentCommit> =
    getLastCommitsIn(0..head.headIndex, AgentCommitType.SettingsTypes, limit, head.revertClock)
        .ifEmpty { notInitialized() }

private suspend fun KodexAgentStorage.readCore(head: TimelineHead, updatedAt: Instant?): AgentCoreView {
    val clock = head.revertClock
    val index = head.headIndex
    suspend fun latest(types: Set<AgentCommitType>) = getLastCommitsIn(0..index, types, 1, clock).lastOrNull()

    val settings = readSettings(head, limit = 2)
    val current = settings.last()
    val frontier = getStateAndPendingAt(clock, index)
    val meta = latest(AgentCommitType.LlmRequestMetaTypes)?.commit as? LlmRequestMeta
    val response = meta as? LlmRequestMeta.Response ?: if (meta == null) null
        else latest(setOf(AgentCommitType.LlmRequestMetaResponse))?.commit as? LlmRequestMeta.Response
    return AgentCoreView(
        state = frontier.state.toSnapshot(this, clock, index),
        settings = current.commit as KodexAgentSettings,
        settingsCommitIndex = current.index,
        previousSettingsCwd = (settings.lastOrNull { it.index < current.index }?.commit as? KodexAgentSettings)?.cwd,
        ask = latest(AgentCommitType.AskUserTypes)?.commit as? AskUserSnapshot,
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
    running = identity.agentId in activeAgentIds,
    completionStatus = identity.completionStatus,
    updatedAt = updatedAt,
    online = cwd.environmentId in onlineEnvironments,
    createdAt = createdAt,
    hasPendingAsk = hasPendingAsk,
    awaitingEvent = awaitingEvent,
    hasError = hasError,
)

private suspend fun AgentState.toSnapshot(
    storage: KodexAgentStorage,
    revertClock: RevertClock,
    commitIndex: Int,
): AgentStateSnapshot = when (this) {
    AgentState.Empty -> AgentStateSnapshot.Empty
    AgentState.UserMessage -> AgentStateSnapshot.UserMessage
    AgentState.AssistantCommentary -> AgentStateSnapshot.AssistantCommentary
    AgentState.AssistantFinal -> AgentStateSnapshot.AssistantFinal
    is AgentState.ToolPending -> AgentStateSnapshot.ToolPending(events)
    is AgentState.AwaitPending -> AgentStateSnapshot.AwaitPending(events)
    AgentState.ToolCompleted -> AgentStateSnapshot.ToolCompleted
    AgentState.Compacted -> AgentStateSnapshot.Compacted
    AgentState.Error -> {
        val predecessor = storage.errorPredecessorAt(revertClock, commitIndex)
        AgentStateSnapshot.Error(
            canResume = predecessor.canResumeFromErrorPredecessor,
            canCompact = predecessor.canCompactFromErrorPredecessor,
        )
    }
}
