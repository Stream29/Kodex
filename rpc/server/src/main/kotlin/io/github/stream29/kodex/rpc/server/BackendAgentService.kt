package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.rpc.models.AgentReopenReceipt

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agenteventbus.AgentControlSubmission
import io.github.stream29.kodex.agenteventbus.AskUserAnswerTransaction
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.canCompactFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.canResumeFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.errorPredecessorAt
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.auth.BackendProviderStore
import io.github.stream29.kodex.cli.sessiontitle.BackendSessionTitleService
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.rpc.contract.http.AgentStatePosition
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentBusiness
import io.github.stream29.kodex.rpc.models.AgentCompletionReceipt
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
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
    private val client: OpenAiClient? = null,
    private val providerStore: BackendProviderStore? = null,
    private val sessionTitles: BackendSessionTitleService? = null,
) : StatelessAgentBusiness {
    private val access = AgentAccess(sessions, checkAdmission)
    private val streams = RuntimeStreams(access, turnStore, streaming)
    internal val turns = BackendTurnService(access, sessions, controls, invocations)
    internal val asks = BackendAskUserService(access, answerTransaction, turnStore, onNotification)

    override suspend fun getHead(agentId: AgentId): TimelineHead = access.storage(agentId).currentHead()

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

    override suspend fun getStateAt(position: AgentStatePosition): AgentStateSnapshot = mapRevertMismatch {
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

    override fun observeHead(agentId: AgentId): Flow<TimelineHead> = streams.head(agentId)
    override fun observeTurnState(agentId: AgentId): Flow<TurnState> = streams.turnState(agentId)
    override fun observeControlsSnapshot(agentId: AgentId): Flow<ControlsSnapshot> = streams.controls(agentId)
    override fun observeTurnErrors(agentId: AgentId): Flow<TurnError> = streams.errors(agentId)
    override fun observeStreamingContent(agentId: AgentId, cursor: StreamingCursor): Flow<StreamingContentFrame> =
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

    override suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit): TurnControlAccepted {
        val prepared = sessionTitles?.prepareSubmitTitle(agentId, request.targetEpoch, request.content)
        val (accepted, firstAdmission) = turns.submitWithAdmission(agentId, request)
        if (firstAdmission) {
            sessionTitles?.launchPreparedTitle(prepared)
        }
        return accepted
    }

    override suspend fun resume(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted = turns.resume(agentId, request)
    override suspend fun compact(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted = turns.compact(agentId, request)
    override suspend fun switchLlm(agentId: AgentId, request: TurnControlRequests.SwitchLlm): TurnControlAccepted =
        turns.switchLlm(agentId, request)
    override suspend fun revertTo(agentId: AgentId, request: TurnControlRequests.RevertTo): TurnControlAccepted =
        turns.revertTo(agentId, request)
    override suspend fun clearPending(agentId: AgentId, request: TurnControlRequests.AtEpoch): TurnControlAccepted =
        turns.clearPending(agentId, request)
    override suspend fun stop(agentId: AgentId, request: AgentControlStopRequest): StopResult = turns.stop(agentId, request.expectedLeaseId)

    override suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult = subagents.spawn(request)

    override suspend fun completeAgent(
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

    override suspend fun reopenAgent(agentId: AgentId): AgentReopenReceipt {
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

    override suspend fun createAskUser(agentId: AgentId, request: BusinessRequests.CreateAsk): AskUserEntry =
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

    override suspend fun submitAskUserAnswer(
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
        val route = providerStore?.let {
            it.resolveImageTarget() ?: throw AgentProviderUnavailable("No Image Generation provider is configured.")
        }
        return openAi.generateImageForCli(arguments, imageModel = route?.second, target = route?.first)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeAcpConfigOptions(agentId: AgentId): Flow<List<AcpConfigOption>> = streams.head(agentId)
        .map { access.storage(agentId).getSettingsAtOrNull(it.headIndex.coerceAtLeast(0))?.acpBridgeKey(agentId) }
        .distinctUntilChanged()
        .flatMapLatest { key -> if (key == null || acp == null) flowOf(emptyList()) else acp.observeConfigOptions(key) }
        .distinctUntilChanged()

    public suspend fun getAcpConfigOptions(agentId: AgentId): List<AcpConfigOption> = observeAcpConfigOptions(agentId).first()

}

internal class AgentAccess(private val agents: AgentReadService, private val checkAdmission: () -> Unit) {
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
