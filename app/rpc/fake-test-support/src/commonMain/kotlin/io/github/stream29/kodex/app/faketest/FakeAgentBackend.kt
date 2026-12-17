package io.github.stream29.kodex.app.faketest

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.rpc.models.AgentReopenReceipt

import io.github.stream29.kodex.acp.contract.AcpClientConfig
import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.canCompact
import io.github.stream29.kodex.agentstate.contract.canResume
import io.github.stream29.kodex.agentstate.contract.AgentStateAndPending
import io.github.stream29.kodex.agentstate.contract.canCompactFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.canResumeFromErrorPredecessor
import io.github.stream29.kodex.agentstate.contract.errorPredecessorAt
import io.github.stream29.kodex.agentstate.contract.getStateAndPendingAt
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentReopened
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.InvalidHistoryBoundaryException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.findTurnStartCommit
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.contract.lastStreamInvalidatingIndex
import io.github.stream29.kodex.agentstorage.contract.readHistory
import io.github.stream29.kodex.agentstorage.contract.readHistoryWindow
import io.github.stream29.kodex.agentstorage.contract.requireHistoryBoundary
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent
import io.github.stream29.kodex.app.settings.contract.ProviderCatalogEntry
import io.github.stream29.kodex.app.settings.contract.chooseResponses
import io.github.stream29.kodex.app.settings.contract.llmProviderFor
import io.github.stream29.kodex.agentturn.contract.ExecutionConfigurationIntent.RunnerPatch
import io.github.stream29.kodex.agentturn.contract.runnerChangeOrNull
import io.github.stream29.kodex.agentturn.contract.workspaceOrNull
import io.github.stream29.kodex.agentturn.contract.ExecutionRunnerTarget
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnPhase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStream
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogEntry
import io.github.stream29.kodex.backend.http.BusinessErrorCode.*
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ReasoningItemContent
import io.github.stream29.kodex.openai.ReasoningItemReasoningSummary
import io.github.stream29.kodex.openai.RequestUserInputMode
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ResponseItem
import kotlinx.coroutines.flow.first
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as S
import io.github.stream29.kodex.rpc.models.AgentCompletionReceipt
import io.github.stream29.kodex.rpc.models.AgentCoreView
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.AgentTurnError
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.Metadata
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.StreamingDelta
import io.github.stream29.kodex.rpc.models.SubagentSpawnRejection
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnResult
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.Tps
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.streamingCursor
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Instant
import kotlinx.io.files.Path

internal data class FakeSessionGroupKey(val environmentId: String, val cwd: String?)

internal class FakeAgent(
    val agentId: AgentId,
    val rootAgentId: AgentId,
    val parentAgentId: AgentId?,
    val invocationId: String,
    val storage: InMemoryKodexAgentStorage,
    val createdAt: Instant,
    val environmentId: String,
    var sessionName: String? = null,
) {
    val turnMutex = Mutex()
    var archivedAt: Instant? = null
    var updatedAt: Instant = createdAt
    val turnState = MutableStateFlow<TurnState>(TurnState.NotActive)
    val running = Running()
    inner class Running { val value: Boolean get() = turnState.value is TurnState.Active }
    val controls = MutableStateFlow(ControlsSnapshot(0, emptyList()))
    val admissions = mutableMapOf<String, Any>()
    var turnJob: Job? = null
    var responseJob: Job? = null
    var content: FakeStreamingContent? = null
    var streamSequence = 0L
    var deleted = false
    val acpConfigOptions = MutableStateFlow<List<AcpConfigOption>>(emptyList())
}

internal class FakeAgentBackend(
    scope: CoroutineScope,
    private val response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit,
    private val search: suspend (SearchCommands) -> SearchResponse,
    private val backendSettings: StateFlow<BackendSettings>,
    private val acpClientsFlow: StateFlow<List<AcpClientConfig>>,
    private val environmentsFlow: StateFlow<List<EnvironmentDescriptor>>,
    private val validateDirectory: (DirectoryQuery) -> DirectoryValidationResult,
) {
    private val jobs = SupervisorJob(scope.coroutineContext[Job])
    private val turnScope = CoroutineScope(scope.coroutineContext + jobs)
    internal val mutex = Mutex()
    internal val agents = linkedMapOf<AgentId, FakeAgent>()
    internal val turnErrors = MutableSharedFlow<AgentTurnError>(extraBufferCapacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    internal var nextAgentId = 1
    internal val groupsNonce = MutableStateFlow(1L)
    private val perGroupNonces = linkedMapOf<FakeSessionGroupKey, MutableStateFlow<Long>>()
    // The global fixture owns the provider catalog and supplies its current default.
    internal var responsesCatalogs: () -> List<ProviderCatalogEntry> = { emptyList() }
    internal var defaultResponsesProviderId: () -> String? = { "fixture-provider" }
    internal var hasSchedules: (AgentId) -> Boolean = { false }

    internal fun groupNonceStateLocked(key: FakeSessionGroupKey): MutableStateFlow<Long> =
        perGroupNonces.getOrPut(key) { MutableStateFlow(0L) }

    internal fun bumpGroupLocked(environmentId: String, cwd: String?) {
        groupNonceStateLocked(FakeSessionGroupKey(environmentId.trim(), cwd)).update { it + 1 }
        groupsNonce.update { it + 1 }
    }

    internal suspend fun requireAgent(agentId: AgentId): FakeAgent =
        mutex.withLock { agents[agentId] } ?: throw AgentNotFound()

    internal suspend fun requireRootAgent(agentId: AgentId): FakeAgent =
        mutex.withLock { agents[agentId]?.takeIf { it.agentId == it.rootAgentId } } ?: throw SessionNotFound()

    internal suspend fun createRootLocked(settings: KodexAgentSettings, environmentId: String): FakeAgent {
        val id = AgentId(nextAgentId++)
        val storage = InMemoryKodexAgentStorage(settings.copy(name = ""), id)
        return FakeAgent(id, id, null, "inv-${id.value}", storage, Clock.System.now(), environmentId.trim()).also {
            agents[id] = it
            bumpGroupLocked(environmentId, settings.cwd.path)
        }
    }

    internal fun creationProvider(requested: AgentProviderSelection?, inherited: AgentProviderConfig?): AgentProviderConfig? {
        if (requested == null && inherited != null) return inherited.takeIf(::providerAvailable)
        val defaults = backendSettings.value.newSession.providerConfig
        return when (val selected = requested ?: defaults) {
            is AgentProviderConfig.Acp -> selected
            is AgentProviderSelection.Responses -> {
                val id = selected.providerId ?: (inherited as? AgentProviderConfig.Responses)?.providerId
                    ?: (defaults as? AgentProviderSelection.Responses)?.providerId ?: defaultResponsesProviderId()
                id?.takeIf(String::isNotBlank)?.let(selected::bind)
            }
        }?.takeIf(::providerAvailable)
    }

    private fun providerAvailable(provider: AgentProviderConfig): Boolean = when (provider) {
        is AgentProviderConfig.Responses -> responsesCatalogs().llmProviderFor(provider.providerId) != null
        is AgentProviderConfig.Acp -> acpClientsFlow.value.any { it.id == provider.clientConfigId }
    }

    internal fun providerMatchesEnvironment(provider: AgentProviderConfig, cwd: AgentCwd): Boolean =
        provider !is AgentProviderConfig.Acp || acpClientsFlow.value.any {
            it.id == provider.clientConfigId && it.environmentId == cwd.environmentId
        }

    private fun requireAvailableProvider(provider: AgentProviderConfig) {
        if (providerAvailable(provider)) return
        when (provider) {
            is AgentProviderConfig.Responses -> controlFailure("ProviderUnavailable", "Provider '${provider.providerId}' is unavailable.")
            is AgentProviderConfig.Acp -> controlFailure("AcpClientUnavailable", "ACP client '${provider.clientConfigId}' is unavailable.")
        }
    }

    internal fun lifecycleLocked(agent: FakeAgent): SessionLifecycle? =
        if (agent.parentAgentId == null) SessionLifecycle.fromFacts(agent.archivedAt, hasSchedules(agent.rootAgentId))
        else null

    internal suspend fun catalogEntry(agent: FakeAgent): SessionCatalogEntry {
        val (cwd, provider) = agent.storage.getExecutionBinding()
        val hasError = agent.durableState() is AgentState.Completed.Failure
        return SessionCatalogEntry(
            rootAgentId = agent.rootAgentId, name = displayNameLocked(agent),
            createdAt = agent.createdAt, updatedAt = agent.updatedAt,
            lifecycle = lifecycleLocked(agent) ?: SessionLifecycle.Active,
            hasError = hasError,
            running = agent.running.value, isActive = true,
            cwd = cwd, providerConfig = provider,
        )
    }

    internal suspend fun summaryLocked(agent: FakeAgent, online: Set<String>): SubagentSummary {
        val (cwd, provider) = agent.storage.getExecutionBinding()
        return SubagentSummary(
            agentId = agent.agentId,
            parentAgentId = agent.parentAgentId,
            rootAgentId = agent.rootAgentId,
            name = displayNameLocked(agent),
            cwd = cwd,
            providerConfig = provider,
            state = agent.currentState(),
            updatedAt = agent.updatedAt,
            online = cwd.environmentId in online,
            createdAt = agent.createdAt,
            hasPendingAsk = agent.storage.hasPendingAsk(),
        )
    }

    internal suspend fun displayNameLocked(agent: FakeAgent): String? =
        if (agent.parentAgentId == null) agent.sessionName
        else agent.storage.getSettingsAtOrNull(Int.MAX_VALUE)?.name?.takeIf(String::isNotBlank)

    internal suspend fun seedHistory(cwd: Path, name: String, events: Map<Int, IndexCommit>, environmentId: String): AgentId =
        mutex.withLock {
            val id = AgentId(nextAgentId++)
            val now = Clock.System.now()
            val path = cwd.toString()
            val env = environmentId.trim()
            val settings = fakeTestSettings(cwd = path).copy(cwd = AgentCwd(env, path))
            val initial = InMemoryKodexAgentStorage(settings, id)
            require(events.keys.all { it > 0 }) { "Seed history reserves index zero for initial settings." }
            val rows = initial.getFirstCommitsIn(0..0) + events.map { (at, event) -> IndexedAgentCommit(at, event, now) }
            val storage = InMemoryKodexAgentStorage.importCommits(id, rows)
            agents[id] = FakeAgent(id, id, null, "inv-${id.value}", storage, now, env, name.trim().ifEmpty { null })
            bumpGroupLocked(env, path)
            id
        }

    internal suspend fun emitTurnError(agentId: AgentId, error: TurnError) {
        requireAgent(agentId)
        turnErrors.emit(AgentTurnError(agentId, error))
    }

    internal suspend fun setAcpConfigOptions(agentId: AgentId, options: List<AcpConfigOption>) {
        requireAgent(agentId).acpConfigOptions.value = options
    }

    internal suspend fun shutdown() = jobs.cancelAndJoin()

    internal suspend fun retire(agent: FakeAgent) {
        val job = agent.turnMutex.withLock {
            agent.deleted = true
            agent.turnJob.also { it?.cancel() }
        }
        job?.join()
    }

    fun registerAgentRoutes(routes: FakeBusinessRoutes) = with(routes) {
        unary(A.snapshot) { p, query ->
            readSnapshot(p.agentId, (query as? AgentSnapshotQuery.Core)?.atHead) { agent, head ->
                val core = agent.storage.readCore(
                    head, running = (query as? AgentSnapshotQuery.Core)?.atHead == null && agent.running.value,
                )
                when (query) {
                    is AgentSnapshotQuery.Core -> AgentSnapshotResult.Core(head, core)
                    is AgentSnapshotQuery.Open -> {
                        val window = agent.storage.readHistoryWindow(query.window, head)
                        val metadata = mutex.withLock {
                            if (agents[agent.agentId] !== agent) throw AgentNotFound()
                            val online = environmentsFlow.value.filter { it.status == EnvironmentStatus.Online }
                                .mapTo(hashSetOf()) { it.environmentId.value }
                            Metadata(
                                selected = summaryLocked(agent, online).copy(updatedAt = core.updatedAt),
                                parent = agent.parentAgentId?.let(agents::get)?.let { summaryLocked(it, online) },
                                selectedSessionLifecycle = lifecycleLocked(agent),
                            )
                        }
                        AgentSnapshotResult.Open(head, core, window, metadata)
                    }
                }
            }
        }
        unary(A.history) { p, query ->
            readSnapshot(p.agentId, query.atHead) { agent, head ->
                agent.storage.readSettings(head, limit = 1)
                agent.storage.readHistory(query, head)
            }
        }
        stream(S.headChanges) { p, _ -> observeHead(p.agentId) }
        stream(S.turnState) { p, _ -> observeAgent(p.agentId) { it.turnState } }
        stream(S.controlsSnapshot) { p, _ -> observeAgent(p.agentId) { it.controls } }
        stream(S.streamingContent) { p, cursor -> observeContent(p.agentId, cursor) }
        unary(S.submit) { p, b ->
            enqueue(
                p.agentId,
                TurnControl.Steer(
                    b.commandId, b.targetEpoch, if (b.content.isEmpty()) emptyList() else listOf(StableUserMessage(b.content)),
                ),
                b.expectedInvocationId,
            )
        }
        unary(S.submitAskUserAnswer) { p, b -> submitAnswer(p.agentId, p.askId, b) }
        unary(S.resume) { p, b -> enqueue(p.agentId, TurnControl.Resume(b.commandId, b.targetEpoch)) }
        unary(S.compact) { p, b -> enqueue(p.agentId, TurnControl.Compact(b.commandId, b.targetEpoch)) }
        unary(S.switchLlm) { p, b -> enqueue(p.agentId, TurnControl.ReconfigureExecution(b.commandId, b.targetEpoch, b.intent)) }
        unary(S.revertTo) { p, b -> enqueue(p.agentId, TurnControl.Revert(b.commandId, b.targetEpoch, b.untilExclusive)) }
        unary(S.clearPending) { p, b -> enqueue(p.agentId, TurnControl.ClearPending(b.commandId, b.targetEpoch)) }
        unary(S.stop) { p, b -> stop(p.agentId, b.expectedLeaseId) }
        unary(S.completeAgent) { p, b -> completeAgent(p.agentId, b) }
        unary(S.reopenAgent) { p, _ ->
            val agent = requireAgent(p.agentId)
            if (agent.parentAgentId == null) rejectFakeRoute(INVALID_REQUEST)
            agent.turnMutex.withLock {
                val reopened = agent.reopenChildLocked()
                if (reopened) invalidateGroup(agent, agent.storage.getWorkspace())
                AgentReopenReceipt(
                    p.agentId,
                    reopened,
                    DynamicEventId.Completed(p.agentId).encode(),
                )
            }
        }
        unary(A.compareAndSetSettings) { p, b -> compareAndSetSettings(p.agentId, b.expect, b.update) }
        unary(A.renameSession) { p, b -> rename(p.agentId, b.name) }
        stream(A.getAcpConfigOptionsFlow) { p, _ -> observeAgent(p.agentId) { it.acpConfigOptions } }
    }

    private suspend fun <R> readSnapshot(
        agentId: AgentId,
        atHead: TimelineHead?,
        read: suspend (FakeAgent, TimelineHead) -> R,
    ): R {
        val agent = requireAgent(agentId)
        return agent.turnMutex.withLock {
            if (agent.deleted) throw AgentNotFound()
            val current = agent.storage.currentHead()
            try {
                if (atHead != null) current.requireHistoryBoundary(atHead)
                val head = atHead ?: current
                if (head.headIndex == -1) rejectFakeRoute(AGENT_NOT_INITIALIZED)
                read(agent, head)
            } catch (_: RevertClockMismatchException) {
                rejectFakeRoute(REVERT_CLOCK_MISMATCH)
            } catch (_: InvalidHistoryBoundaryException) {
                rejectFakeRoute(INVALID_HISTORY_BOUNDARY)
            } catch (_: IllegalArgumentException) {
                rejectFakeRoute(INVALID_REQUEST)
            }
        }
    }

    private fun <T> observeAgent(agentId: AgentId, source: (FakeAgent) -> Flow<T>): Flow<T> =
        flow { emitAll(source(requireAgent(agentId))) }

    private fun observeHead(agentId: AgentId): Flow<TimelineHead> = flow {
        val storage = requireAgent(agentId).storage
        emitAll(combine(storage.cacheNonce, storage.latestIndexFlow) { _, _ -> storage.currentHead() }.distinctUntilChanged())
    }

    private fun observeContent(agentId: AgentId, cursor: StreamingCursor): Flow<StreamingContentFrame> = flow {
        val agent = requireAgent(agentId)
        val content = agent.turnMutex.withLock {
            val active = agent.content ?: rejectFakeRoute(STREAM_NOT_CURRENT)
            if (active.stream.streamingCursor(cursor.offset) != cursor) rejectFakeRoute(STREAM_NOT_CURRENT)
            val count = active.progress.value.count.toULong()
            if (cursor.offset > count) rejectFakeRoute(OFFSET_OUT_OF_RANGE)
            active
        }
        emit(StreamingContentFrame.Snapshot(cursor))
        var next = cursor.offset.toInt()
        while (true) {
            val progress = content.progress.first { it.count > next || it.closed }
            val batch = agent.turnMutex.withLock { content.deltas.subList(next, progress.count).toList() }
            if (batch.isNotEmpty()) {
                emit(StreamingContentFrame.Deltas(cursor.copy(offset = next.toULong()), batch))
                next = progress.count
            }
            if (progress.closed) break
        }
    }

    private suspend fun FakeAgent.reopenChildLocked(): Boolean {
        if (parentAgentId == null || durableState() !is AgentState.Completed) return false
        storage.append(listOf(StableAgentReopened()))
        updatedAt = Clock.System.now()
        return true
    }

    private suspend fun completeAgent(agentId: AgentId, request: BusinessRequests.CompleteAgent): AgentCompletionReceipt {
        val agent = requireAgent(agentId)
        if (agent.parentAgentId == null) rejectFakeRoute(INVALID_REQUEST)
        return agent.turnMutex.withLock {
            if (request.expectedInvocationId != null && request.expectedInvocationId != agent.invocationId) rejectFakeRoute(AGENT_NOT_FOUND)
            if (request.reason?.let { request.outcome != AgentCompletionOutcome.Failure || '\u0000' in it } == true) {
                rejectFakeRoute(INVALID_REQUEST)
            }
            val previous = agent.durableState() as? AgentState.Completed
            val actual = previous?.outcome() ?: request.outcome
            if (previous == null) {
                agent.appendResultLocked(StableAgentCompleted(actual, request.reason))
                invalidateGroup(agent, agent.storage.getWorkspace())
            }
            AgentCompletionReceipt(agentId, actual, DynamicEventId.Completed(agentId).encode())
        }
    }

    private fun AgentState.Completed.outcome(): AgentCompletionOutcome = when (this) {
        AgentState.Completed.Success -> AgentCompletionOutcome.Success
        is AgentState.Completed.Failure -> AgentCompletionOutcome.Failure
    }

    private suspend fun FakeAgent.appendResultLocked(commit: AgentCommit) {
        val index = storage.append(listOf(commit))
        updatedAt = Clock.System.now()
        val parentId = parentAgentId ?: return
        val result = durableState() as? AgentState.Completed ?: return
        val parent = mutex.withLock { agents[parentId] } ?: return
        val source = "completion-commit:${agentId.value}:${storage.currentHead().revertClock.value}:$index:0"
        val event = StableSubagentCompletedEvent(
            agentId, result.outcome(), (result as? AgentState.Completed.Failure)?.reason, DynamicEventId.Completed(agentId).encode(),
        )
        parent.turnMutex.withLock {
            if (parent.deleted) return
            val command = TurnControl.Steer(
                commandId = "event:$source",
                targetEpoch = parent.storage.currentHead().revertClock,
                events = listOf(event),
                sourceEventId = source,
                ownerAgentId = parentId,
            )
            if (parent.admissions.put(command.commandId, command) == null) queueLocked(parent, command, interrupt = false)
        }
    }

    internal suspend fun spawnSubagent(request: SubagentSpawnRequest): SubagentSpawnResult {
        if (request.message.isBlank()) return SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidMessage)
        val child = mutex.withLock {
            val parent = agents[request.source.agentId]?.takeIf { it.invocationId == request.source.invocationId }
                ?: return SubagentSpawnResult.Rejected(SubagentSpawnRejection.InvalidSource)
            val base = parent.storage.getSettingsAtOrNull(Int.MAX_VALUE) ?: fakeTestSettings(request.name)
            val cwd = request.cwd ?: base.cwd
            val provider = creationProvider(request.providerConfig, base.runner.providerConfig)
                ?.takeIf { providerMatchesEnvironment(it, cwd) }
                ?: return SubagentSpawnResult.Rejected(SubagentSpawnRejection.ProviderUnavailable)
            val id = AgentId(nextAgentId++)
            val settings = base.copy(
                name = request.name, cwd = cwd, runner = AgentRunnerSettings.fresh(provider),
                requestUserInputMode = request.requestUserInputMode ?: base.requestUserInputMode,
            )
            val storage = InMemoryKodexAgentStorage(settings, id)
            storage.append(listOf(StableUserMessage(listOf(ContentItem.InputText(request.message)))))
            FakeAgent(id, parent.rootAgentId, parent.agentId, "inv-${id.value}", storage, Clock.System.now(), cwd.environmentId)
                .also { agents[id] = it; groupsNonce.update { nonce -> nonce + 1 } }
        }
        startTurnIfIdle(child)
        return SubagentSpawnResult.Created(
            child.rootAgentId,
            checkNotNull(child.parentAgentId),
            child.agentId,
            completionEventId = DynamicEventId.Completed(child.agentId).encode(),
        )
    }

    private suspend fun requireSettings(agent: FakeAgent): KodexAgentSettings =
        agent.storage.getSettingsAtOrNull(Int.MAX_VALUE) ?: rejectFakeRoute(AGENT_NOT_FOUND)

    private suspend fun createAsk(agentId: AgentId, request: BusinessRequests.CreateAsk) =
        requireAgent(agentId).let { agent ->
            agent.turnMutex.withLock {
                if (requireSettings(agent).requestUserInputMode != RequestUserInputMode.AskUser) rejectFakeRoute(ASK_DISABLED)
                agent.storage.createAskUser(request.arguments, deliveryMode = request.deliveryMode).also {
                    agent.updatedAt = it.createdAt
                    invalidateGroup(agent, agent.storage.getWorkspace())
                }
            }
        }

    private suspend fun submitAnswer(agentId: AgentId, askId: AskId, request: BusinessRequests.SubmitAnswer): AskUserEntry {
        val agent = requireAgent(agentId)
        return agent.turnMutex.withLock {
            val answer = try {
                agent.storage.answerAskUser(askId, request.response, expectedRevertClock = request.expectedEpoch)
            } catch (_: AskUserEntryNotFound) {
                rejectFakeRoute(ASK_NOT_FOUND)
            } catch (_: AskUserAlreadyAnswered) {
                rejectFakeRoute(ASK_ALREADY_ANSWERED)
            } catch (_: AskUserAlreadyCancelled) {
                rejectFakeRoute(ASK_ALREADY_CANCELLED)
            } catch (_: RevertClockMismatchException) {
                rejectFakeRoute(REVERT_CLOCK_MISMATCH)
            }
            agent.reopenChildLocked()
            if (agent.parentAgentId == null && agent.archivedAt != null) agent.archivedAt = null
            val resolvedEpoch = answer.answer?.resolvedEpoch ?: request.expectedEpoch
            if (answer.deliveryMode == AskUserDeliveryMode.SteerTurn) {
                val sourceEventId = DynamicEventId.Resolved(agentId, resolvedEpoch, askId).encode()
                val steer = TurnControl.Steer(
                    commandId = "ask:${agentId.value}:${resolvedEpoch.value}:${askId.value}",
                    targetEpoch = resolvedEpoch,
                    events = listOf(StableAskUserEvent(askId, answer.questions, request.response)),
                    sourceEventId = sourceEventId,
                    ownerAgentId = agentId,
                )
                queueLocked(agent, steer, interrupt = false)
            }
            agent.updatedAt = checkNotNull(answer.answer).answeredAt
            invalidateGroup(agent, agent.storage.getWorkspace())
            answer
        }
    }

    private suspend fun rename(agentId: AgentId, name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) rejectFakeRoute(INVALID_REQUEST)
        mutex.withLock {
            val agent = requireSessionNameOwnerLocked(agentId)
            val cwd = agent.storage.getWorkspace()
            agent.sessionName = trimmed
            bumpGroupLocked(cwd.environmentId, cwd.path)
        }
    }

    private fun requireSessionNameOwnerLocked(agentId: AgentId): FakeAgent {
        val agent = agents[agentId] ?: rejectFakeRoute(AGENT_NOT_FOUND)
        if (agent.parentAgentId != null) rejectFakeRoute(SESSION_NOT_FOUND)
        return agent
    }

    private suspend fun compareAndSetSettings(agentId: AgentId, expect: KodexAgentSettings, update: KodexAgentSettings): Boolean {
        val agent = requireAgent(agentId)
        return agent.turnMutex.withLock {
            val current = requireSettings(agent)
            if (current != expect) return@withLock false
            if (expect.cwd != update.cwd || expect.runner != update.runner ||
                (agent.parentAgentId == null && expect.name != update.name)
            ) rejectFakeRoute(INVALID_SETTINGS)
            writeSettings(agent, current, update)
            true
        }
    }

    private suspend fun writeSettings(agent: FakeAgent, current: KodexAgentSettings, update: KodexAgentSettings) {
        if (current == update) return
        agent.storage.append(listOf(update))
        agent.updatedAt = Clock.System.now()
        invalidateGroup(agent, current.cwd, update.cwd)
    }

    private suspend fun invalidateGroup(agent: FakeAgent, previous: AgentCwd, updated: AgentCwd = previous) {
        if (agent.parentAgentId != null) {
            groupsNonce.update { it + 1 }
        } else {
            mutex.withLock {
                bumpGroupLocked(previous.environmentId, previous.path)
                if (previous != updated) bumpGroupLocked(updated.environmentId, updated.path)
            }
        }
    }

    private fun FakeAgent.alreadyAdmitted(commandId: String, payload: Any): Boolean {
        if (commandId.isBlank()) rejectFakeRoute(INVALID_REQUEST)
        val previous = admissions[commandId] ?: return false
        if (previous != payload) rejectFakeRoute(CONTROL_PAYLOAD_CONFLICT)
        return true
    }

    private suspend fun enqueue(agentId: AgentId, command: TurnControl, expectedInvocationId: String? = null): TurnControlAccepted {
        val agent = requireAgent(agentId)
        return agent.turnMutex.withLock {
            if (agent.deleted) rejectFakeRoute(AGENT_NOT_FOUND)
            if (expectedInvocationId != null && expectedInvocationId != agent.invocationId) rejectFakeRoute(AGENT_NOT_FOUND)
            if (agent.alreadyAdmitted(command.commandId, command)) return@withLock TurnControlAccepted(command.commandId)
            agent.admissions[command.commandId] = command
            val interactive = command is TurnControl.Steer || command is TurnControl.Resume
            if (interactive) {
                val reopened = agent.reopenChildLocked()
                val unarchived = agent.parentAgentId == null && agent.archivedAt != null
                if (unarchived) agent.archivedAt = null
                if (reopened || unarchived) invalidateGroup(agent, agent.storage.getWorkspace())
            }
            val interrupt = command is TurnControl.Steer && command.events.isNotEmpty() &&
                (command.targetEpoch == null || command.targetEpoch == agent.storage.currentHead().revertClock)
            queueLocked(agent, command, interrupt)
            TurnControlAccepted(command.commandId)
        }
    }

    private fun queueLocked(agent: FakeAgent, command: TurnControl, interrupt: Boolean) {
        val queued = agent.controls.value.commands
        agent.replaceQueue(queued + command)
        if (interrupt && queued.isEmpty()) agent.responseJob?.cancel()
        startWorkerLocked(agent)
    }

    private fun FakeAgent.replaceQueue(commands: List<TurnControl>) {
        controls.value = ControlsSnapshot(controls.value.version + 1, commands)
    }

    private suspend fun stop(agentId: AgentId, expected: TurnLeaseId?): StopResult {
        val agent = requireAgent(agentId)
        return agent.turnMutex.withLock {
            val active = agent.turnState.value as? TurnState.Active ?: return@withLock StopResult.NoActiveLease
            if (expected != active.leaseId) return@withLock StopResult.LeaseChanged
            if (active.phase == TurnPhase.Cancelling) return@withLock StopResult.AlreadyRequested
            retireContentLocked(agent)
            agent.turnState.value = active.copy(phase = TurnPhase.Cancelling)
            agent.turnJob?.cancel()
            StopResult.Requested
        }
    }

    internal suspend fun startTurnIfIdle(agent: FakeAgent) {
        agent.turnMutex.withLock { startWorkerLocked(agent, respondFirst = true) }
    }

    private fun startWorkerLocked(agent: FakeAgent, respondFirst: Boolean = false) {
        if (agent.turnJob != null || agent.deleted || !jobs.isActive) return
        agent.turnJob = turnScope.launch { runWorker(agent, respondFirst) }
    }

    private suspend fun runWorker(agent: FakeAgent, respondFirst: Boolean) {
        try {
            val lease = agent.turnMutex.withLock {
                val (_, frontier) = agent.storage.beginTurn()
                TurnState.Active(TurnLeaseId("fake-${agent.agentId.value}-${frontier.turnClock.value}"), frontier.turnClock)
                    .also { agent.turnState.value = it; groupsNonce.update { nonce -> nonce + 1 } }
            }
            if (respondFirst) {
                try {
                    runResponse(agent, lease)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    turnErrors.emit(AgentTurnError(agent.agentId, TurnError("spawn-${agent.agentId.value}", "steer", "PROVIDER_FAILED", failure.message.orEmpty())))
                }
            }
            while (true) {
                val (command, execution) = agent.turnMutex.withLock {
                    currentCoroutineContext().ensureActive()
                    val commands = agent.controls.value.commands
                    val command = commands.firstOrNull() ?: return
                    agent.replaceQueue(commands.drop(1))
                    command to runCatching { executeLocked(agent, command) }
                }
                try {
                    if (execution.getOrThrow()) runResponse(agent, lease)
                } catch (failure: CancellationException) {
                    throw failure
                } catch (failure: Exception) {
                    val code = (failure as? FakeControlFailure)?.code ?: "FAILED"
                    turnErrors.emit(AgentTurnError(agent.agentId, TurnError(command.commandId, command.kind(), code, failure.message ?: code)))
                }
            }
        } finally {
            withContext(NonCancellable) {
                agent.turnMutex.withLock {
                    retireContentLocked(agent)
                    val active = agent.turnState.value as? TurnState.Active
                    try {
                        if (!agent.deleted && active != null && active.phase == TurnPhase.Cancelling) {
                            agent.appendResultLocked(StableError("Cancelled", stopCommandId = "stop:${active.leaseId}"))
                            invalidateGroup(agent, agent.storage.getWorkspace())
                        }
                    } finally {
                        agent.turnState.value = TurnState.NotActive
                        agent.turnJob = null
                        groupsNonce.update { it + 1 }
                        if (agent.controls.value.commands.isNotEmpty()) startWorkerLocked(agent)
                    }
                }
            }
        }
    }

    private suspend fun executeLocked(agent: FakeAgent, command: TurnControl): Boolean {
        val storage = agent.storage
        val (epoch, index) = storage.currentHead()
        if (command.targetEpoch != null && command.targetEpoch != epoch) {
            controlFailure("STALE_EPOCH", "Expected timeline epoch ${command.targetEpoch}, found $epoch.")
        }
        when (command) {
            is TurnControl.Steer -> {
                if (command.events.isEmpty()) return false
                storage.append(command.events, command.sourceEventId)
                agent.updatedAt = Clock.System.now()
                invalidateGroup(agent, storage.getWorkspace())
                return true
            }
            is TurnControl.Resume -> {
                if (index < 0) controlFailure("PRECONDITION_FAILED", "Agent is not initialized.")
                return true
            }
            is TurnControl.Compact -> {
                if (!storage.getStateAt(epoch, index).canCompact) {
                    controlFailure("PRECONDITION_FAILED", "Cannot compact with empty history or pending work.")
                }
                requireAvailableProvider(requireSettings(agent).runner.providerConfig)
                // There is no provider compactor in this fixture.
            }
            is TurnControl.ClearPending -> {
                val frontier = storage.currentMainTrackFrontier()
                val snapshot = storage.getLastCommitsIn(0..index, AgentCommitType.UnstableTypes, 1)
                    .lastOrNull()?.commit as? UnstableSnapshot
                if (snapshot != null && snapshot.events.isNotEmpty()) {
                    snapshot.events.forEach { storage.settlePendingIfAt(epoch, frontier.turnClock, it, null) }
                    agent.updatedAt = Clock.System.now()
                    invalidateGroup(agent, storage.getWorkspace())
                }
            }
            is TurnControl.AwaitTimeout -> controlFailure("Unsupported", "The fixture does not schedule await timeouts.")
            is TurnControl.AcpAwaitEvent -> controlFailure("Unsupported", "The fixture has no ACP prompt host.")
            is TurnControl.BuiltinAwaitEvent -> controlFailure("Unsupported", "The fixture does not schedule builtin await events.")
            is TurnControl.FailTurn -> controlFailure("Unsupported", "Stop recovery is server-internal.")
            is TurnControl.Revert -> {
                if (command.untilExclusive < 0 || command.untilExclusive.toLong() > index.toLong() + 1) {
                    controlFailure("INVALID_HISTORY_BOUNDARY", "Invalid exclusive history boundary: ${command.untilExclusive}.")
                }
                val cwd = storage.getWorkspace()
                val frontier = storage.currentMainTrackFrontier()
                storage.revertTo(epoch, frontier.turnClock, command.untilExclusive - 1)
                agent.updatedAt = Clock.System.now()
                invalidateGroup(agent, cwd, storage.getWorkspace())
            }
            is TurnControl.ReconfigureExecution -> {
                val current = requireSettings(agent)
                val next = current.applyIntent(command.intent)
                    ?: controlFailure("Unsupported", "The execution configuration is not supported.")
                val change = command.intent.runnerChangeOrNull()
                if (change !is ExecutionRunnerTarget.Acp &&
                    next.runner is AgentRunnerSettings.Acp &&
                    next.cwd.environmentId != current.cwd.environmentId
                ) {
                    controlFailure("AcpEnvironmentMismatch", "A workspace patch cannot move an ACP client to another environment.")
                }
                if (change != null) {
                    requireAvailableProvider(next.runner.providerConfig)
                    if (!providerMatchesEnvironment(next.runner.providerConfig, next.cwd)) {
                        controlFailure("AcpEnvironmentMismatch", "The ACP client is configured for a different environment.")
                    }
                }
                if (command.intent.workspaceOrNull() != null && next.cwd != current.cwd) {
                    val normalized = normalizeWorkspace(current.cwd, next.cwd)
                    writeSettings(agent, current, next.copy(cwd = normalized))
                } else if (environmentsFlow.value.none {
                        it.environmentId.value == next.cwd.environmentId && it.status == EnvironmentStatus.Online
                    }) {
                    controlFailure("INVALID_ENVIRONMENT_OR_DIRECTORY", "The requested environment is not online.")
                } else {
                    writeSettings(agent, current, next)
                }
            }
        }
        return false
    }

    private suspend fun runResponse(agent: FakeAgent, lease: TurnState.Active) = supervisorScope {
        val child = async(start = CoroutineStart.LAZY) { produceResponse(agent, lease) }
        try {
            agent.turnMutex.withLock { agent.responseJob = child }
            child.await()
        } catch (_: CancellationException) {
            // Steer cancels only this response; Stop cancels the owning worker.
            currentCoroutineContext().ensureActive()
        } catch (failure: Exception) {
            agent.turnMutex.withLock {
                agent.appendResultLocked(StableError(failure.message ?: "Provider failed"))
                invalidateGroup(agent, agent.storage.getWorkspace())
            }
            throw failure
        } finally {
            child.cancel()
            withContext(NonCancellable) {
                agent.turnMutex.withLock { if (agent.responseJob === child) agent.responseJob = null }
            }
        }
    }

    private suspend fun produceResponse(agent: FakeAgent, lease: TurnState.Active) {
        requireAvailableProvider(requireSettings(agent).runner.providerConfig)
        val content = agent.turnMutex.withLock {
            val frontier = agent.storage.currentMainTrackFrontier()
            FakeStreamingContent(TurnStream(
                frontier.revertClock, frontier.turnClock, "flow-${agent.agentId.value}-${++agent.streamSequence}",
                frontier.mainTrackIndex,
            )).also {
                agent.content = it
                agent.turnState.value = lease.copy(phase = TurnPhase.RequestLlm(it.stream))
            }
        }
        try {
            val commits = mutableListOf<AgentCommit>()
            flow(response).collect { event ->
                agent.turnMutex.withLock {
                    if (agent.content === content) content.record(event)
                }
                when (event) {
                    is ResponsesStreamEvent.Failed -> controlFailure("PROVIDER_FAILED", "The fixture response failed.")
                    is ResponsesStreamEvent.Incomplete -> controlFailure("PROVIDER_FAILED", "The fixture response was incomplete.")
                    is ResponsesStreamEvent.OutputItemDone -> when (val item = event.item) {
                        is ResponseItem.Message -> if (item.role == MessageRole.Assistant) {
                            commits += StableAssistantMessage(item.content, item.id, item.phase ?: MessagePhase.FinalAnswer)
                        }
                        is ResponseItem.Reasoning -> commits += StableReasoning(item)
                        else -> Unit
                    }
                    else -> Unit
                }
            }
            agent.turnMutex.withLock {
                commits.forEach {
                    if (it.commitType == AgentCommitType.AssistantMessageFinal) agent.appendResultLocked(it)
                    else agent.storage.append(listOf(it))
                }
                if (commits.isNotEmpty()) {
                    agent.updatedAt = Clock.System.now()
                    invalidateGroup(agent, agent.storage.getWorkspace())
                }
            }
        } finally {
            withContext(NonCancellable) {
                agent.turnMutex.withLock {
                    if (agent.content === content) retireContentLocked(agent)
                }
            }
        }
    }

    private fun retireContentLocked(agent: FakeAgent) {
        val content = agent.content ?: return
        content.close()
        agent.content = null
        val state = agent.turnState.value as? TurnState.Active ?: return
        if (state.phase is TurnPhase.RequestLlm) agent.turnState.value = state.copy(phase = TurnPhase.Running)
    }

    private fun normalizeWorkspace(current: AgentCwd, target: AgentCwd): AgentCwd {
        val base = current.path.takeIf { current.environmentId == target.environmentId }.orEmpty()
        return when (val result = validateDirectory(DirectoryQuery(target.path, base, target.environmentId))) {
            is DirectoryValidationResult.Directory -> target.copy(path = result.path)
            is DirectoryValidationResult.Failure -> {
                val code = when (result.reason) {
                    DirectoryQueryFailure.InvalidPath, DirectoryQueryFailure.InvalidLaunchBase -> "InvalidPath"
                    DirectoryQueryFailure.NotDirectory -> "NotDirectory"
                    DirectoryQueryFailure.UnknownEnvironment -> "UnknownEnvironment"
                    DirectoryQueryFailure.EnvironmentOffline -> "EnvironmentOffline"
                    DirectoryQueryFailure.EnvironmentRevoked -> "EnvironmentRevoked"
                    else -> "DirectoryUnavailable"
                }
                controlFailure(code, result.details ?: "The requested workspace directory is unavailable.")
            }
        }
    }

    private fun KodexAgentSettings.applyIntent(intent: ExecutionConfigurationIntent): KodexAgentSettings? {
        val responses = runner as? AgentRunnerSettings.Responses
        val acp = runner as? AgentRunnerSettings.Acp
        val fallback = responses?.providerConfig?.providerId
            ?: (backendSettings.value.newSession.providerConfig as? AgentProviderSelection.Responses)?.providerId
            ?: defaultResponsesProviderId()
        val nextRunner = when (val change = intent.runnerChangeOrNull()) {
            is ExecutionRunnerTarget -> change.bind(fallback)
            is RunnerPatch.ResponsesPatch -> {
                val id = change.providerId ?: fallback ?: return null
                val entry = responsesCatalogs().llmProviderFor(id)
                    ?: controlFailure("ProviderUnavailable", "Provider '$id' is unavailable.")
                val old = responses?.providerConfig
                val selected = entry.chooseResponses(
                    old?.toSelection(), change.model, change.reasoningEffort, change.serviceTier,
                )?.bind(id) ?: return null
                change.applyTo(responses ?: AgentRunnerSettings.Responses(selected)).copy(providerConfig = selected)
            }
            is RunnerPatch.AcpOptions -> acp?.let(change::applyTo)
            null -> runner
        } ?: return null
        val nextCwd = intent.workspaceOrNull()?.let {
            if (it.path.isBlank()) controlFailure("InvalidWorkspace", "Working directory is blank.")
            AgentCwd(it.environmentId ?: cwd.environmentId, it.path)
        } ?: cwd
        return copy(cwd = nextCwd, runner = nextRunner)
    }
}

private fun ExecutionRunnerTarget.bind(fallback: String?): AgentRunnerSettings? = when (this) {
    is ExecutionRunnerTarget.Responses -> (providerId ?: fallback)?.takeIf(String::isNotBlank)?.let {
        AgentRunnerSettings.Responses(
            AgentProviderConfig.Responses(it, model, reasoning.effort, serviceTier),
            reasoningSummary = reasoning.summary, reasoningContext = reasoning.context,
            toolChoice = toolChoice, parallelToolCalls = parallelToolCalls, include = include, text = text,
            promptCacheKey = promptCacheKey,
        )
    }
    is ExecutionRunnerTarget.Acp -> clientConfigId.takeIf(String::isNotBlank)?.let {
        AgentRunnerSettings.Acp(AgentProviderConfig.Acp(it, configOverrides))
    }
}

private suspend fun InMemoryKodexAgentStorage.append(commits: List<AgentCommit>, sourceEventId: String? = null): Int {
    val frontier = currentMainTrackFrontier()
    return commitIfAt(
        frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits,
        sourceEventIds = sourceEventId?.let { mapOf(0 to it) }.orEmpty(),
    )
}

private suspend fun InMemoryKodexAgentStorage.readSettings(head: TimelineHead, limit: Int) =
    getLastCommitsIn(0..head.headIndex, AgentCommitType.SettingsTypes, limit, head.revertClock)
        .ifEmpty { rejectFakeRoute(AGENT_NOT_INITIALIZED) }

private suspend fun InMemoryKodexAgentStorage.readCore(head: TimelineHead, running: Boolean): AgentCoreView {
    val (clock, index) = head
    suspend fun latest(types: Set<AgentCommitType>) = getLastCommitsIn(0..index, types, 1, clock).lastOrNull()
    val settings = readSettings(head, limit = 2)
    val current = settings.last()
    val frontier = getStateAndPendingAt(clock, index)
    val meta = latest(AgentCommitType.LlmRequestMetaTypes)?.commit as? LlmRequestMeta
    val response = when (meta) {
        null -> null
        is LlmRequestMeta.Response -> meta
        else -> latest(setOf(AgentCommitType.LlmRequestMetaResponse))?.commit as? LlmRequestMeta.Response
    }
    val state = if (running) {
        AgentStateSnapshot(AgentStateValue.Running(frontier.state.toAgentStateValue()), frontier.pending)
    } else {
        frontier.toSnapshot(this, clock, index)
    }
    return AgentCoreView(
        state = state,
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
        updatedAt = latest(AgentCommitType.All)?.createdAt,
    )
}

internal suspend fun FakeAgent.durableState(): AgentState {
    val head = storage.currentHead()
    return storage.getStateAt(head.revertClock, head.headIndex)
}

internal suspend fun FakeAgent.currentState(): AgentStateValue =
    durableState().toAgentStateValue().let { if (running.value) AgentStateValue.Running(it) else it }

private fun AgentState.toAgentStateValue(): AgentStateValue = when (this) {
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
    storage: InMemoryKodexAgentStorage,
    revertClock: RevertClock,
    commitIndex: Int,
): AgentStateSnapshot {
    val phase = state
    val value = phase.toAgentStateValue()
    val predecessor = if (phase is AgentState.Completed.Failure) storage.errorPredecessorAt(revertClock, commitIndex) else null
    return AgentStateSnapshot(
        value, pending,
        canResume = predecessor?.canResumeFromErrorPredecessor ?: phase.canResume,
        canCompact = predecessor?.canCompactFromErrorPredecessor ?: phase.canCompact,
    )
}

private fun TurnControl.kind(): String = when (this) {
    is TurnControl.Steer -> "steer"
    is TurnControl.Resume -> "resume"
    is TurnControl.Compact -> "compact"
    is TurnControl.ClearPending -> "clear_pending"
    is TurnControl.AwaitTimeout -> "await_timeout"
    is TurnControl.BuiltinAwaitEvent -> "builtin_await_event"
    is TurnControl.AcpAwaitEvent -> "acp_await_event"
    is TurnControl.FailTurn -> "fail_turn"
    is TurnControl.ReconfigureExecution -> "reconfigure_execution"
    is TurnControl.Revert -> "revert"
}

private class FakeControlFailure(val code: String, message: String) : Exception(message)
private fun controlFailure(code: String, message: String): Nothing = throw FakeControlFailure(code, message)

/** Append-only offsets; both the byte-independent watermark and retirement wake readers. */
internal class FakeStreamingContent(val stream: TurnStream) {
    data class Progress(val count: Int, val closed: Boolean)
    val progress = MutableStateFlow(Progress(0, false))
    val deltas = mutableListOf<StreamingDelta>()

    private enum class Kind { Message, Reasoning, Summary, Tool }
    private data class Key(val output: Long, val content: Long, val kind: Kind)
    private data class Part(val index: UInt, var text: String = "", var ended: Boolean = false)

    private val parts = mutableMapOf<Key, Part>()
    private val phases = mutableMapOf<Long, MessagePhase>()
    private data class Tool(val output: Long, val id: String, val name: String)
    private val tools = mutableMapOf<String, Tool>()

    fun close() {
        parts.values.forEach(::end)
        progress.value = Progress(deltas.size, true)
    }

    fun record(event: ResponsesStreamEvent) {
        when (event) {
            is ResponsesStreamEvent.OutputItemAdded -> item(event.outputIndex, event.item, done = false)
            is ResponsesStreamEvent.OutputItemDone -> item(event.outputIndex, event.item, done = true)
            is ResponsesStreamEvent.ContentPartAdded -> event.part.messageText()?.let { message(event.outputIndex, event.contentIndex, it) }
            is ResponsesStreamEvent.ContentPartDone -> event.part.messageText()?.let { message(event.outputIndex, event.contentIndex, it, done = true) }
            is ResponsesStreamEvent.OutputTextDelta -> message(event.outputIndex, event.contentIndex, event.delta)
            is ResponsesStreamEvent.OutputTextDone -> message(event.outputIndex, event.contentIndex, event.text, done = true)
            is ResponsesStreamEvent.ReasoningTextDelta -> reasoning(event.outputIndex, event.contentIndex, Kind.Reasoning, event.delta)
            is ResponsesStreamEvent.ReasoningTextDone -> reasoning(event.outputIndex, event.contentIndex, Kind.Reasoning, event.text, done = true)
            is ResponsesStreamEvent.ReasoningSummaryTextDelta -> reasoning(event.outputIndex, event.summaryIndex, Kind.Summary, event.delta)
            is ResponsesStreamEvent.ReasoningSummaryTextDone -> reasoning(event.outputIndex, event.summaryIndex, Kind.Summary, event.text, done = true)
            is ResponsesStreamEvent.ReasoningSummaryPartAdded -> {
                val text = (event.part as? ReasoningItemReasoningSummary.SummaryText)?.text.orEmpty()
                reasoning(event.outputIndex, event.summaryIndex, Kind.Summary, text)
            }
            is ResponsesStreamEvent.ToolCallInputDelta -> (event.callId?.let(tools::get) ?: event.itemId?.let(tools::get))?.let {
                tool(it, event.delta, done = false)
            }
            else -> Unit
        }
        progress.value = Progress(deltas.size, false)
    }

    private fun item(output: Long, item: ResponseItem, done: Boolean) {
        when (item) {
            is ResponseItem.Message -> if (item.role == MessageRole.Assistant) {
                phases.getOrPut(output) { item.phase ?: MessagePhase.FinalAnswer }
                item.content.forEachIndexed { index, part -> part.messageText()?.let { message(output, index.toLong(), it, done) } }
            }
            is ResponseItem.Reasoning -> {
                item.summary.forEachIndexed { index, summary ->
                    if (summary is ReasoningItemReasoningSummary.SummaryText) reasoning(output, index.toLong(), Kind.Summary, summary.text, done)
                }
                item.content.orEmpty().forEachIndexed { index, content ->
                    val text = when (content) {
                        is ReasoningItemContent.ReasoningText -> content.text
                        is ReasoningItemContent.Text -> content.text
                    }
                    reasoning(output, index.toLong(), Kind.Reasoning, text, done)
                }
            }
            is ResponseItem.FunctionCall -> registerTool(output, item.id?.value, item.callId, item.name, item.arguments, done)
            is ResponseItem.CustomToolCall -> registerTool(output, item.id?.value, item.callId, item.name, item.input, done)
            else -> Unit
        }
        if (done) parts.filterKeys { it.output == output }.values.forEach(::end)
    }

    private fun registerTool(output: Long, itemId: String?, callId: String, name: String, text: String, done: Boolean) {
        val tool = Tool(output, callId, name)
        tools[callId] = tool
        if (itemId != null) tools[itemId] = tool
        tool(tool, text, done)
    }

    private fun message(output: Long, index: Long, text: String, done: Boolean = false) =
        append(Key(output, index, Kind.Message), text, done) { part, chunk ->
            StreamingDelta.MessageDelta(part, phases[output] ?: MessagePhase.FinalAnswer, chunk)
        }

    private fun reasoning(output: Long, index: Long, kind: Kind, text: String, done: Boolean = false) =
        append(Key(output, index, kind), text, done) { part, chunk -> StreamingDelta.ReasoningDelta(part, chunk) }

    private fun tool(tool: Tool, text: String, done: Boolean) =
        append(Key(tool.output, 0, Kind.Tool), text, done) { part, chunk ->
            StreamingDelta.ToolCallDelta(part, tool.id, tool.name, chunk)
        }

    private inline fun append(key: Key, text: String, done: Boolean, delta: (UInt, String) -> StreamingDelta) {
        val part = parts.getOrPut(key) {
            Part(parts.size.toUInt()).also { deltas += StreamingDelta.PartStarted(it.index) }
        }
        if (part.ended) return
        // Done frames carry the whole payload. Replay only a suffix not already sent by deltas.
        val chunk = if (done) text.takeIf { it.startsWith(part.text) }?.drop(part.text.length).orEmpty() else text
        if (chunk.isNotEmpty()) {
            deltas += delta(part.index, chunk)
            part.text += chunk
        }
        if (done) end(part)
    }

    private fun end(part: Part) {
        if (part.ended) return
        part.ended = true
        deltas += StreamingDelta.PartEnded(part.index)
    }
}

private fun ContentItem.messageText(): String? = when (this) {
    is ContentItem.InputText -> text
    is ContentItem.OutputText -> text
    is ContentItem.InputImage -> null
}
