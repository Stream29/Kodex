package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agenteventbus.AgentControlSubmission
import io.github.stream29.kodex.agenteventbus.AskUserAnswerTransaction
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentsession.contract.AgentReadService
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.auth.BackendProviderStore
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
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.AgentCompleted
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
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

/** The v0.15 facade. The narrower services own writes; reads never acquire an execution owner. */
public class BackendAgentService internal constructor(
    private val sessions: SessionApplicationService,
    private val turnStore: TurnStore,
    private val controls: AgentControlSubmission,
    answerTransaction: AskUserAnswerTransaction,
    streaming: StreamingContentReader,
    private val invocations: AgentInvocationVerifier,
    private val acp: AcpBridgeRegistry?,
    private val subagents: BackendSubagentSpawner,
    checkAdmission: () -> Unit,
    onNotification: (Notification) -> Unit,
    private val markManuallyRenamed: suspend (AgentId) -> Unit,
    private val clock: Clock,
    private val client: OpenAiClient? = null,
    private val providerStore: BackendProviderStore? = null,
) : StatelessAgentBusiness {
    private val access = AgentAccess(sessions, checkAdmission)
    private val streams = RuntimeStreams(access, turnStore, streaming)
    internal val turns = BackendTurnService(access, sessions, controls, invocations)
    internal val asks = BackendAskUserService(access, answerTransaction, turnStore, onNotification)

    override suspend fun getHead(agentId: AgentId): TimelineHead = access.storage(agentId).currentHead()

    public suspend fun appendMessageCommit(agentId: AgentId, message: String): IndexedAgentCommit {
        access.incomplete(agentId)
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
        storage.getStateAt(position.revertClock, position.commitIndex).toSnapshot()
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

    public suspend fun renameSession(agentId: AgentId, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) throw AgentOperationRejected(BusinessErrorCode.INVALID_REQUEST, "Session name must not be blank.")
        while (true) {
            val settings = access.storage(agentId).getSettingsAtOrNull(Int.MAX_VALUE) ?: throw AgentNotFound()
            if (writeSettings(agentId, settings, settings.copy(name = trimmed), markManualRename = true)) return
        }
    }

    public suspend fun compareAndSetSettings(agentId: AgentId, expect: KodexAgentSettings, update: KodexAgentSettings): Boolean =
        compareAndSetSettings(agentId, expect, update, markManualRename = expect.name != update.name)

    internal suspend fun compareAndSetSettings(
        agentId: AgentId,
        expect: KodexAgentSettings,
        update: KodexAgentSettings,
        markManualRename: Boolean,
    ): Boolean = writeSettings(agentId, expect, update, markManualRename = markManualRename)

    private suspend fun writeSettings(
        agentId: AgentId,
        expect: KodexAgentSettings,
        update: KodexAgentSettings,
        markManualRename: Boolean,
    ): Boolean {
        val record = access.record(agentId)
        val storage = access.mutableStorage(agentId)
        val frontier = storage.currentMainTrackFrontier()
        return withContext(NonCancellable) {
            try {
                val current = storage.getLastCommitsIn(
                    0..frontier.mainTrackIndex, AgentCommitType.SettingsTypes, limit = 1,
                    expectedRevertClock = frontier.revertClock,
                ).lastOrNull()?.commit
                if (current != expect) return@withContext false
                require(expect.cwd == update.cwd && expect.runner == update.runner) { "Use SwitchLlm for execution settings." }
                if (expect != update) storage.commitIfAt(
                    frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(update),
                )
            } catch (_: MainTrackFrontierMismatchException) {
                return@withContext false
            } catch (_: RevertClockMismatchException) {
                return@withContext false
            }
            if (record.parentAgentId == null && markManualRename) markManuallyRenamed(agentId)
            true
        }
    }

    override suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit): TurnControlAccepted = turns.submit(agentId, request)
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

    override suspend fun completeAgent(agentId: AgentId, request: BusinessRequests.CompleteAgent): AgentCompletionReceipt {
        val record = access.record(agentId)
        invocations.requireLive(agentId, request.expectedInvocationId)
        withContext(NonCancellable) {
            if (record.parentAgentId == null) {
                sessions.completeAgent(agentId)
                return@withContext
            }
            val completion = sessions.markChildCompleted(agentId)
            if (completion.askUsersCancelled) {
                sessions.getAgentStorage(agentId)?.let { turnStore.publishDurableHead(agentId, it) }
            }
            if (turnStore.getTurnState(agentId) == TurnState.NotActive) {
                try {
                    acp?.closeAgent(agentId)
                } catch (failure: Exception) {
                    // Completion already committed. A retirement failure must not turn it into a rejection.
                    AgentEffectsLogger.warn(failure) { "Could not retire the ACP bridge for completed Agent $agentId." }
                }
                val storage = sessions.getAgentStorage(agentId) ?: return@withContext
                val frontier = storage.currentMainTrackFrontier()
                if (frontier.mainTrackIndex < 0) return@withContext
                val pending = try {
                    storage.getLastCommitsIn(
                        0..frontier.mainTrackIndex, AgentCommitType.UnstableTypes, limit = 1,
                        expectedRevertClock = frontier.revertClock,
                    ).singleOrNull()?.commit as? UnstableSnapshot
                } catch (_: RevertClockMismatchException) {
                    // A concurrent revert superseded this cleanup boundary.
                    return@withContext
                }
                if (!pending?.events.isNullOrEmpty()) {
                    val admission = controls.submitControl(agentId, TurnControl.ClearPending(
                        commandId = "complete-clear-pending:${agentId.value}:${frontier.revertClock.value}:${frontier.mainTrackIndex}",
                        targetEpoch = frontier.revertClock,
                        includeAwaits = true,
                    ))
                    check(admission == ControlAdmission.Accepted) { "Completion cleanup command ID collision." }
                }
            }
        }
        return AgentCompletionReceipt(agentId)
    }

    override suspend fun createAskUser(agentId: AgentId, request: BusinessRequests.CreateAsk): AskUserEntry =
        asks.create(agentId, request.arguments, request.deliveryMode)

    override suspend fun submitAskUserAnswer(
        agentId: AgentId, askId: AskId, request: TurnControlRequests.SubmitAskUserAnswer,
    ): TurnControlAccepted = asks.submitAnswer(agentId, askId, request)

    public suspend fun awaitAskUserAnswer(agentId: AgentId, askId: AskId): RequestUserInputResponse =
        asks.awaitAnswer(agentId, askId)

    public suspend fun cancelAskUser(agentId: AgentId, askId: AskId, reason: AskUserCancellationReason): AskUserEntry? =
        asks.cancel(agentId, askId, reason)

    public suspend fun runWebSearch(agentId: AgentId, commands: SearchCommands): SearchResponse {
        val record = access.record(agentId)
        val settings = access.storage(agentId).getSettingsAtOrNull(Int.MAX_VALUE) ?: throw AgentNotFound()
        val openAi = client ?: throw AgentProviderUnavailable("Web Search is not configured.")
        val target = providerStore?.let {
            it.resolveWebSearchTarget() ?: throw AgentProviderUnavailable("No Web Search provider is configured.")
        }
        val sessionId = settings.threadId.ifEmpty { settings.firstWindowId.ifEmpty { "agent:${record.rootAgentId}" } }
        return openAi.searchForCli(commands, sessionId, target = target)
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

    public suspend fun setAcpConfigOption(agentId: AgentId, id: String, value: String): List<AcpConfigOption> {
        access.record(agentId)
        val key = access.storage(agentId).getSettingsAtOrNull(Int.MAX_VALUE)?.acpBridgeKey(agentId)
            ?: throw AgentOperationRejected(BusinessErrorCode.INVALID_SETTINGS, "Agent has no ACP binding.")
        val registry = acp ?: throw AgentOperationRejected(BusinessErrorCode.UNAVAILABLE, "ACP is not available.")
        return registry.setConfigOption(key, id, value)
    }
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

    suspend fun incomplete(agentId: AgentId) = record(agentId).also {
        if (it.completed) throw AgentCompleted()
    }
}

private fun AgentState.toSnapshot(): AgentStateSnapshot = when (this) {
    AgentState.Empty -> AgentStateSnapshot.Empty
    AgentState.UserMessage -> AgentStateSnapshot.UserMessage
    AgentState.AssistantCommentary -> AgentStateSnapshot.AssistantCommentary
    AgentState.AssistantFinal -> AgentStateSnapshot.AssistantFinal
    is AgentState.ToolPending -> AgentStateSnapshot.ToolPending(events)
    is AgentState.AwaitPending -> AgentStateSnapshot.AwaitPending(events)
    AgentState.ToolCompleted -> AgentStateSnapshot.ToolCompleted
    AgentState.Compacted -> AgentStateSnapshot.Compacted
}
