package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentcontext.prefix.impl.AgentContextPrefixResolver
import io.github.stream29.kodex.agentcontext.prefix.render.render
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.canAppendUserMessage
import io.github.stream29.kodex.agentstate.contract.canCompact
import io.github.stream29.kodex.agentstate.contract.canRequestResponseApi
import io.github.stream29.kodex.agentstate.tool.toPendingToolEvent
import io.github.stream29.kodex.agentstate.tool.visibleToolSpecs
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCustomTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpSessionStoppedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTextTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableImageGenerationCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TokenCountDiagnostics
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.callId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.codexRequestWindowId
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCustomToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingFunctionToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.ext.appendCompaction
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.answerAskUser
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.createAskUser
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.openai.CodexResponsesMetadata
import io.github.stream29.kodex.openai.CodexResponsesRequestKind
import io.github.stream29.kodex.openai.CompactionImplementation
import io.github.stream29.kodex.openai.CompactionStrategy
import io.github.stream29.kodex.openai.CompactionTurnMetadata
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.OpenAiResponseStreamIncompleteException
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.explicitModerationReason
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.withReadObservations
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/**
 * Loads a state-layer implementation from [storage] as a child of this scope.
 *
 * Construction is suspend because storage reads may be asynchronous. The
 * initial phase is reconstructed from persisted history rather than assumed
 * from the newest global index, which may belong to another timeline.
 *
 * [contextSettings] is observed for every normal Responses request. This state
 * resolves the complete context prefix internally; the prefix is never
 * persisted or included in remote compaction input.
 *
 * Client and storage are borrowed. Suspending operations execute in the
 * caller's coroutine; cancelling the created child scope does not close these
 * resources or promise cancellation/rollback of unrelated caller jobs.
 *
 * @throws kotlinx.coroutines.CancellationException when loading is cancelled.
 * Storage read failures propagate after cancelling the newly created scope.
 */
@OptIn(ExperimentalUuidApi::class)
public suspend fun CoroutineScope.KodexAgentState(
    client: OpenAiClient,
    storage: MutableKodexAgentStorage,
    contextSettings: StateFlow<AgentContextSettings>,
    turnStore: TurnStore,
    clock: Clock = Clock.System,
    remoteContextProvider: (suspend (agentId: AgentId, cwd: String, sources: AgentContextSourceSettings) -> RemoteContextScan?)? = null,
    additionalToolSpecs: List<ToolSpec> = emptyList(),
    registeredEnvironmentNames: () -> Map<String, String> = { emptyMap() },
): KodexAgentState {
    val stateScope = supervisorChildScope()
    try {
        val loadedLatestIndex = storage.latestIndex()
        return KodexAgentStateImpl(
            scope = stateScope,
            client = client,
            storage = storage,
            turnStore = turnStore,
            contextSettings = contextSettings,
            remoteContextProvider = remoteContextProvider,
            registeredEnvironmentNames = registeredEnvironmentNames,
            toolSpecs = visibleToolSpecs() + additionalToolSpecs,
            clock = clock,
            fallbackThreadId = Uuid.random().toString(),
            loadedLatestIndex = loadedLatestIndex,
            initialState = storage.stateAt(loadedLatestIndex),
        )
    } catch (failure: Throwable) {
        stateScope.cancel()
        throw failure
    }
}

/**
 * Atomic state-layer implementation of one Codex agent thread.
 *
 * This class projects persisted history into one Responses request and writes
 * the resulting completed output items. It deliberately performs neither
 * automatic compaction nor multi-request continuation; those are AgentRuntime
 * responsibilities.
 */
private class KodexAgentStateImpl(
    scope: CoroutineScope,
    private val client: OpenAiClient,
    override val storage: MutableKodexAgentStorage,
    override val turnStore: TurnStore,
    contextSettings: StateFlow<AgentContextSettings>,
    remoteContextProvider: (suspend (agentId: AgentId, cwd: String, sources: AgentContextSourceSettings) -> RemoteContextScan?)?,
    private val registeredEnvironmentNames: () -> Map<String, String>,
    private val toolSpecs: List<ToolSpec>,
    private val clock: Clock,
    private val fallbackThreadId: String,
    loadedLatestIndex: Int,
    initialState: KodexAgentStateValue,
) : KodexAgentState, CoroutineScope by scope {
    private val contextPrefixResolver = AgentContextPrefixResolver(
        contextSettings = contextSettings,
        remoteContextProvider = remoteContextProvider?.let { provider ->
            { agentId, cwd, sources -> agentId?.let { id -> provider(id, cwd, sources) } }
        },
    )
    private val writeMutex = Mutex()
    private val turnAgentId: AgentId = storage.agentId ?: AgentId(0)
    private val modifyStorage: MutableKodexAgentStorage = RevertPruningStorage(storage, turnStore, turnAgentId)
    private fun now(): Instant = clock.now()

    override var lastResponseFailure: OpenAiFailureDiagnostic? = null
        private set

    override val state: StateFlow<KodexAgentStateValue>
        field = MutableStateFlow(initialState)

    override val latestIndex: StateFlow<Int>
        field = MutableStateFlow(loadedLatestIndex)

    override suspend fun getPendingSteer(): List<AgentCommit.Steerable> =
        turnStore.listPendingSteers(turnAgentId)

    override fun subscribePendingSteer(): Flow<List<AgentCommit.Steerable>> =
        turnStore.subscribePendingSteers(turnAgentId)

    override suspend fun <T> modify(
        block: suspend (MutableKodexAgentStorage) -> T,
    ): T =
        mutate(
            validate = {},
            inFlight = KodexAgentStateValue.ExternalWrite,
            resyncOnSuccess = true,
        ) {
            block(modifyStorage)
        }

    override suspend fun requestResponseApi(): RequestFinish {
        val snapshotIndex = startRequestResponse()
        var terminalReason: RequestFinish? = null
        var responseHeaders: OpenAiResponseHeaders? = null
        var observedResponseId: String? = null
        lastResponseFailure = null
        try {
            var streamingOutput: StreamingOutput? = null
            var completed: PendingResponseMetadata? = null
            val outputEstimate = ResponseOutputEstimate()

            suspend fun acceptResponseEvent(event: ResponsesStreamEvent) {
                when (event) {
                    is ResponsesStreamEvent.OutputItemAdded -> {
                        val next = StreamingOutput(event.outputIndex, event.item)
                        streamingOutput = next
                        next.emit(event)
                        state.value = next.state
                    }

                    else -> streamingOutput?.emit(event)
                }
            }

            fun completeResponseOutput(outputIndex: Long) {
                if (streamingOutput?.outputIndex == outputIndex) {
                    streamingOutput = null
                    state.value = KodexAgentStateValue.RequestResponse.Started
                }
            }

            val settings = storage.getSettingsAt(snapshotIndex)
            val messageWindow = storage.activeMessageWindowAt(snapshotIndex)
            val durableInput = modelHistory(messageWindow)
            val contextPrefix = contextPrefixResolver.resolve(settings, storage.agentId).render()
            val threadId = settings.threadId.ifEmpty { settings.firstWindowId.ifEmpty { fallbackThreadId } }
            val windowId = settings.codexRequestWindowId(threadId)
            client.createResponse(
                model = settings.model,
                input = contextPrefix + durableInput,
                instructions = settings.instructions,
                store = false,
                previousResponseId = settings.previousResponseId,
                tools = toolSpecs,
                toolChoice = settings.toolChoice,
                parallelToolCalls = settings.parallelToolCalls,
                reasoning = settings.reasoning,
                include = settings.include,
                serviceTier = settings.serviceTier,
                promptCacheKey = settings.promptCacheKey ?: threadId,
                text = settings.text,
                installationId = settings.installationId,
                sessionId = settings.sessionId,
                threadId = threadId,
                turnId = settings.turnId,
                windowId = windowId,
                threadSource = "user",
                turnTrigger = "user",
                turnState = settings.turnState,
                onResponseHeaders = { headers ->
                    val failure = headers.failure
                    if (failure != null) {
                        lastResponseFailure = failure
                    } else {
                        responseHeaders = headers
                    }
                    try {
                        headers.turnState?.let { value ->
                            appendTurnStateIfAbsent(settings.turnId, value)
                        }
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Throwable) {
                        throw IllegalStateException(
                            "Unable to persist the Responses turn state.",
                            failure,
                        )
                    }
                },
            ).withReadObservations().collect { observed ->
                val event = observed.event
                if (event is ResponsesStreamEvent.Created || event is ResponsesStreamEvent.InProgress) {
                    lastResponseFailure = event.toFailureDiagnostic()?.copy(
                        httpStatus = responseHeaders?.httpStatus,
                        requestId = responseHeaders?.requestId?.takeIf { it.isNotEmpty() },
                    )
                }
                val responseId = when (event) {
                    is ResponsesStreamEvent.Metadata -> event.responseId
                    is ResponsesStreamEvent.Created -> event.response.id
                    is ResponsesStreamEvent.InProgress -> event.response.id
                    is ResponsesStreamEvent.Completed -> event.response.id
                    is ResponsesStreamEvent.Failed -> event.response.id
                    is ResponsesStreamEvent.Incomplete -> event.response.id
                    else -> null
                }
                if (!responseId.isNullOrEmpty() && responseId != observedResponseId) {
                    observedResponseId = responseId
                }
                val moderationReason = event.explicitModerationReason()
                if (moderationReason != null) {
                    lastResponseFailure = (event.toFailureDiagnostic() ?: OpenAiFailureDiagnostic(
                        OpenAiFailureTermination.ModerationBlocked,
                    )).copy(
                        termination = OpenAiFailureTermination.ModerationBlocked,
                        httpStatus = responseHeaders?.httpStatus,
                        reason = moderationReason,
                        requestId = responseHeaders?.requestId?.takeIf { it.isNotEmpty() },
                        responseId = observedResponseId,
                    )
                    throw OpenAiModerationBlockedException(
                        moderationReason,
                        httpStatus = responseHeaders?.httpStatus,
                        requestId = responseHeaders?.requestId?.takeIf { it.isNotEmpty() },
                        responseId = observedResponseId,
                        diagnostic = lastResponseFailure,
                    )
                }
                if (event !is ResponsesStreamEvent.OutputItemDone) {
                    acceptResponseEvent(event)
                }
                outputEstimate.observe(event)
                when (event) {
                    is ResponsesStreamEvent.OutputItemDone -> {
                        val historyItem = event.item as? ResponseItem.HistoryItem
                        if (historyItem != null) {
                            writeResponseResult {
                                appendResponseHistoryItem(historyItem, now())
                            }
                        }
                    }

                    is ResponsesStreamEvent.Completed -> {
                        if (terminalReason != null) return@collect
                        lastResponseFailure = null
                        writeResponseResult { storage.requireNoPendingServerToolSearch() }
                        val reportedOutputTokens = event.response.usage?.outputTokens ?: observed.completion?.reportedOutputTokens
                        completed = PendingResponseMetadata(
                            event.response,
                            observed.completion,
                            reportedOutputTokens ?: outputEstimate.estimatedTokens(event.response),
                        )
                        terminalReason = if (event.response.endTurn == false) {
                            RequestFinish.Continue
                        } else {
                            RequestFinish.Finish
                        }
                    }

                    is ResponsesStreamEvent.Failed -> {
                        lastResponseFailure = event.toFailureDiagnostic()?.copy(
                            httpStatus = responseHeaders?.httpStatus,
                            requestId = responseHeaders?.requestId?.takeIf { it.isNotEmpty() },
                            responseId = observedResponseId,
                        )
                        terminalReason = RequestFinish.Retryable
                    }

                    is ResponsesStreamEvent.Incomplete -> {
                        lastResponseFailure = event.toFailureDiagnostic()?.copy(
                            httpStatus = responseHeaders?.httpStatus,
                            requestId = responseHeaders?.requestId?.takeIf { it.isNotEmpty() },
                            responseId = observedResponseId,
                        )
                        throw OpenAiResponseStreamIncompleteException(event.response.incompleteDetails)
                    }

                    else -> Unit
                }
                if (event is ResponsesStreamEvent.OutputItemDone) {
                    acceptResponseEvent(event)
                    completeResponseOutput(event.outputIndex)
                }
            }
            if (lastResponseFailure == null && (terminalReason == RequestFinish.Finish || terminalReason == RequestFinish.Continue)) {
                completed?.let { result ->
                    // [C3/P1] Once a valid Completed terminal has been sealed, finish metadata commit
                    // non-cancellably so late steer preemptions wait for the next safe point.
                    withContext(NonCancellable) {
                        writeResponseResult {
                            appendResponseMetadata(result, responseHeaders, settings, windowId)
                        }
                    }
                }
            }
        } catch (failure: OpenAiRetryableStreamException) {
            lastResponseFailure = failure.diagnostic
            terminalReason = RequestFinish.Retryable
        } finally {
            finishRequestResponse()
        }

        if (terminalReason == null && lastResponseFailure == null) {
            lastResponseFailure = OpenAiFailureDiagnostic(
                OpenAiFailureTermination.MissingTerminal,
                httpStatus = responseHeaders?.httpStatus,
                requestId = responseHeaders?.requestId?.takeIf { it.isNotEmpty() },
                responseId = observedResponseId,
            )
        } else if (terminalReason == null && lastResponseFailure?.termination == OpenAiFailureTermination.MissingTerminal) {
            lastResponseFailure = lastResponseFailure?.copy(responseId = observedResponseId)
        }
        return terminalReason ?: RequestFinish.Retryable
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun compact(
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int {
        val snapshot = startCompaction()
        return try {
            val messageWindow = storage.activeMessageWindowAt(snapshot.index)
            val input = modelHistory(messageWindow)
            val threadId = snapshot.settings.threadId.ifEmpty { snapshot.settings.firstWindowId.ifEmpty { fallbackThreadId } }
            val windowId = snapshot.settings.codexRequestWindowId(threadId)
            val metadata = CodexResponsesMetadata(
                installationId = snapshot.settings.installationId,
                sessionId = snapshot.settings.sessionId,
                threadId = threadId,
                turnId = snapshot.settings.turnId,
                windowId = windowId,
                threadSource = "user",
                turnTrigger = "user",
                requestKind = CodexResponsesRequestKind.Compaction(
                    metadata = CompactionTurnMetadata(
                        trigger = trigger,
                        reason = reason,
                        implementation = CompactionImplementation.ResponsesCompactionV2,
                        phase = phase,
                        strategy = CompactionStrategy.Memento,
                    ),
                ),
            )
            val clientMetadata = metadata.toCodexClientMetadata()
            val result = client.createRemoteCompactionV2Response(
                request = snapshot.settings.toResponsesApiRequest(
                    input = input + ResponseItem.CompactionTrigger,
                    clientMetadata = clientMetadata,
                    tools = toolSpecs,
                ),
            )
            commitCompaction(
                compactionOutput = result.compactionOutput,
            )
        } finally {
            finishCompaction()
        }
    }

    private fun modelHistory(commits: List<AgentCommit>): List<ResponseItem.HistoryItem> =
        ModelHistoryProjection(registeredEnvironmentNames()).project(commits)

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun steer(events: List<AgentCommit.Steerable>): Int =
        writeMutex.withLock {
            if (events.isEmpty()) return@withLock latestIndex.value
            val frontier = storage.currentFrontier()
            require(frontier.latestIndex >= 0) { "Steer updates require an existing state index." }
            turnStore.enqueueControl(
                agentId = turnAgentId,
                control = TurnControl.Steer(
                    commandId = Uuid.generateV7().toString(),
                    targetEpoch = frontier.epoch,
                    events = events,
                ),
            )
            frontier.latestIndex
        }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun consumeSteer(): List<AgentCommit.Steerable> {
        writeMutex.lock()
        try {
            val currentState = state.value
            if (!currentState.isStable) {
                throw KodexAgentStateInvalidTransitionException("start an atomic operation", currentState)
            }
            currentState.requireCanAppendUserMessage()
            val currentFrontier = storage.currentFrontier()
            val currentLatest = currentFrontier.latestIndex
            if (currentLatest < 0) {
                return emptyList()
            }
            require(storage.pendingToolEventsAt(currentLatest).isEmpty()) {
                "Cannot consume steer while local tool calls are pending."
            }
            val leadingSteers = turnStore.listControls(turnAgentId)
                .takeWhile { it.control is TurnControl.Steer }
            if (leadingSteers.isEmpty()) {
                return emptyList()
            }
            val hasAskUserEvent = leadingSteers.any { envelope ->
                (envelope.control as TurnControl.Steer).events.any { it is StableAskUserEvent }
            }
            val committedAskUsers = if (hasAskUserEvent) {
                storage.getAskUsersAt(currentLatest).associateBy { it.askId }
            } else {
                emptyMap()
            }
            val deliveredAskIds = if (hasAskUserEvent) {
                storage.getCommitsIn(0..currentLatest, setOf(AgentCommitType.EventAskUser))
                    .mapNotNullTo(HashSet()) { (it.commit as? StableAskUserEvent)?.askId }
            } else {
                mutableSetOf()
            }
            val validEvents = ArrayList<AgentCommit.Steerable>()
            for (envelope in leadingSteers) {
                val steer = envelope.control as TurnControl.Steer
                // Canonical epoch fence: drop stale steers from reverted epochs.
                if (steer.targetEpoch != null && steer.targetEpoch != currentFrontier.epoch) {
                    continue
                }
                for (event in steer.events) {
                    if (event is StableAskUserEvent) {
                        val entry = committedAskUsers[event.askId]
                        if (entry == null || entry.answer?.response != event.response) {
                            // Provisional/rolled-back AskUser event not matching committed AskUserSnapshot.
                            continue
                        }
                        if (!deliveredAskIds.add(event.askId)) {
                            // Already durably committed (e.g. crash between commit and LREM).
                            continue
                        }
                    }
                    validEvents.add(event)
                }
            }
            if (validEvents.isEmpty()) {
                turnStore.removeControlsBatch(turnAgentId, leadingSteers.map { it.raw })
                return emptyList()
            }
            state.value = KodexAgentStateValue.ExternalWrite
            var succeeded = false
            try {
                val timestamp = now()
                var currentSettings = storage.getSettingsAt(currentLatest)
                var previousMessageStartsNewTurn = storage.startsNewTurnAfter(currentLatest)
                for (event in validEvents) {
                    val isUserTurnInput = event is StableUserMessage ||
                        event is StableAskUserEvent ||
                        event is StableScheduleEvent ||
                        event is StableSubagentCompletedEvent ||
                        event is StableTerminalExitedEvent ||
                        event is StableAcpSessionStoppedEvent
                    val startsNewTurn = isUserTurnInput && previousMessageStartsNewTurn
                    val commits = buildList<AgentCommit> {
                        if (startsNewTurn) {
                            currentSettings = currentSettings.copy(
                                turnId = Uuid.generateV7().toString(),
                            )
                            add(currentSettings)
                        }
                        add(event)
                    }
                    storage.commit(commits, timestamp)
                    previousMessageStartsNewTurn = when {
                        event is StableAssistantMessage -> event.phase != MessagePhase.Commentary
                        isUserTurnInput -> false
                        else -> previousMessageStartsNewTurn
                    }
                }
                // Remove consumed steer controls from TurnStore ONLY after durable commits succeed.
                turnStore.removeControlsBatch(turnAgentId, leadingSteers.map { it.raw })
                val index = storage.latestIndex()
                latestIndex.value = index
                state.value = storage.stateAt(index)
                succeeded = true
                return validEvents
            } finally {
                if (!succeeded) {
                    withContext(NonCancellable) {
                        val index = storage.latestIndex()
                        latestIndex.value = index
                        state.value = storage.stateAt(index)
                    }
                }
            }
        } finally {
            writeMutex.unlock()
        }
    }

    override suspend fun completeToolCall(completed: AgentCommit.CompletedTool): Int {
        var pendingEvents = emptyList<PendingToolCall>()
        return mutate(
            validate = { value ->
                val pending = value.requireToolPending()
                pendingEvents = pending.events
            },
            inFlight = KodexAgentStateValue.ExternalWrite,
        ) {
            val callId = requireNotNull(completed.callId) {
                "Completed local tool events must carry a call id."
            }
            val matchedPending = pendingEvents.requireEvent(callId)
            require(matchedPending.matchesCompletedTool(completed)) {
                "Completed tool event ${completed::class.simpleName} does not match pending call $callId (${matchedPending::class.simpleName})."
            }
            val nextState = toolPendingState(
                pendingEvents.filterNot { event -> event.callId == callId },
            )
            val previousLatest = storage.latestIndex()
            val remainingPending = storage.unstableWithoutPendingToolCall(previousLatest, callId)
            val index = storage.commit(
                listOf(
                    completed,
                    UnstableSnapshot(remainingPending),
                ),
                now(),
            )
            latestIndex.value = index
            state.value = nextState
            index
        }
    }

    override suspend fun updateSettings(settings: KodexAgentSettings): Int =
        writeMutex.withLock {
            appendSettings(settings)
        }

    override suspend fun compareAndSetSettings(
        expect: KodexAgentSettings,
        update: KodexAgentSettings,
    ): Boolean = writeMutex.withLock {
        val current = storage.getSettingsAt(storage.latestIndex())
        if (current != expect) return@withLock false
        if (current != update) appendSettings(update)
        true
    }

    override suspend fun createAskUser(
        questions: RequestUserInputArgs,
    ): AskUserEntry = writeMutex.withLock {
        val created = storage.createAskUser(questions, now())
        latestIndex.value = storage.latestIndex()
        created
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun answerAskUser(
        askId: AskId,
        response: RequestUserInputResponse,
    ): AskUserEntry = writeMutex.withLock {
        val frontier = storage.currentFrontier()
        require(frontier.latestIndex >= 0) { "Answering ask_user requires an initialized timeline." }
        val existing = storage.getAskUsersAt(frontier.latestIndex).firstOrNull { it.askId == askId }
            ?: throw AskUserEntryNotFound(askId)
        if (existing.answer != null) {
            throw AskUserAlreadyAnswered(askId)
        }
        val askEvent = StableAskUserEvent(
            askId = existing.askId,
            arguments = existing.questions,
            response = response,
        )
        // Idempotently enqueue into persistent Redis Turn.controls FIRST (if Redis fails, throws before mutating PG).
        turnStore.enqueueControl(
            agentId = turnAgentId,
            control = TurnControl.Steer(
                commandId = "ask-user:${turnAgentId.value}:${frontier.epoch}:${askId.value}",
                targetEpoch = frontier.epoch,
                events = listOf(askEvent),
            ),
        )
        val answered = storage.answerAskUser(askId, response, now())
        latestIndex.value = storage.latestIndex()
        answered
    }

    /** Caller holds [writeMutex], just as for the unconditional settings write. */
    private suspend fun appendSettings(settings: KodexAgentSettings): Int {
        require(storage.latestIndex() >= 0) { "Settings updates require an existing state index." }
        val index = storage.commit(listOf(settings), now())
        latestIndex.value = index
        return index
    }

    private suspend fun appendResponseHistoryItem(
        item: ResponseItem.HistoryItem,
        timestamp: Instant,
    ) {
        when (item) {
            is ResponseItem.ToolCall ->
                appendPendingToolEvent(item.toPendingToolEvent(timestamp), timestamp)

            is ResponseItem.ServerToolSearchCall ->
                appendPendingServerToolSearch(item, timestamp)

            is ResponseItem.ServerToolSearchOutput ->
                appendServerToolSearchOutput(item, timestamp)

            else ->
                appendConversationCommit(item.toIndependentConversationCommit(), timestamp)
        }
    }

    private suspend fun appendConversationCommit(
        event: AgentCommit,
        timestamp: Instant,
    ): Int {
        require(event.commitType in AgentCommitType.CleanEventTypes)
        val index = storage.commit(listOf(event), timestamp)
        latestIndex.value = index
        return index
    }

    private suspend fun appendPendingToolEvent(
        event: PendingToolCall,
        timestamp: Instant,
    ): Int {
        val current = storage.unstableEventsAt(storage.latestIndex())
        require(current.filterIsInstance<PendingToolCall>().none { pending -> pending.callId == event.callId }) {
            "Duplicate pending tool call id: ${event.callId}"
        }
        val index = storage.commit(listOf(UnstableSnapshot(current + event)), timestamp)
        latestIndex.value = index
        return index
    }

    private suspend fun appendPendingServerToolSearch(
        call: ResponseItem.ServerToolSearchCall,
        timestamp: Instant,
    ): Int {
        val current = storage.unstableEventsAt(storage.latestIndex())
        require(current.none { event -> event is PendingServerToolSearch }) {
            "A server tool-search call is already waiting for its output."
        }
        val index = storage.commit(
            listOf(
                UnstableSnapshot(current + PendingServerToolSearch(call)),
            ),
            timestamp,
        )
        latestIndex.value = index
        return index
    }

    private suspend fun appendServerToolSearchOutput(
        output: ResponseItem.ServerToolSearchOutput,
        timestamp: Instant,
    ): Int {
        val current = storage.unstableEventsAt(storage.latestIndex())
        val pending = current.filterIsInstance<PendingServerToolSearch>().singleOrNull()
            ?: error("Server tool-search output has no preceding call.")
        val remaining = current.toMutableList().also { events -> events.remove(pending) }
        val index = storage.commit(
            listOf(
                StableServerToolSearch(
                    call = pending.call,
                    output = output,
                ),
                UnstableSnapshot(remaining),
            ),
            timestamp,
        )
        latestIndex.value = index
        return index
    }

    private suspend fun appendTurnStateIfAbsent(
        turnId: String,
        turnState: String,
    ) {
        writeResponseResult {
            val latestSettings = storage.getSettingsAt(storage.latestIndex())
            if (latestSettings.turnId != turnId || latestSettings.turnState != null) {
                return@writeResponseResult
            }
            val index = storage.commit(
                listOf(
                    latestSettings.copy(turnState = turnState),
                ),
                now(),
            )
            latestIndex.value = index
        }
    }

    private suspend fun appendResponseMetadata(
        result: PendingResponseMetadata,
        responseHeaders: OpenAiResponseHeaders?,
        settings: KodexAgentSettings,
        requestWindowId: String,
    ) {
        val response = result.response
        val reportedTotalTokens = response.usage?.totalTokens ?: result.observation?.reportedTotalTokens
        val elapsedNanoseconds = result.observation?.elapsed?.inWholeNanoseconds?.takeIf { it in 1L until Long.MAX_VALUE }
        val outputTokens = result.outputTokens?.takeIf { it >= 0 }
        if (elapsedNanoseconds == null || outputTokens == null) {
            // Keep an independently reported context count without fabricating a response measurement.
            if (reportedTotalTokens != null) {
                latestIndex.value = storage.commit(listOf(LlmRequestMeta.Legacy(reportedTotalTokens)), now())
            }
            return
        }
        // If the provider reported no total, preserve the last visible context budget unchanged.
        val contextTokens = reportedTotalTokens ?: storage.getLlmRequestMetaAtOrNull(storage.latestIndex())?.totalTokens ?: 0L
        val index = storage.commit(
            listOf(
                LlmRequestMeta.Response(
                    totalTokens = contextTokens,
                    elapsedNanoseconds = elapsedNanoseconds,
                    outputTokens = outputTokens,
                    usage = response.usage,
                    diagnostics = TokenCountDiagnostics(
                        turnId = settings.turnId,
                        windowId = requestWindowId,
                        requestedModel = settings.model.value,
                        requestedReasoningEffort = settings.reasoning.effort.wireName,
                        requestedServiceTier = settings.serviceTier.requestValue,
                        responseId = response.id,
                        requestId = responseHeaders?.requestId,
                        model = response.model,
                        serviceTier = response.serviceTier,
                        turnStateSent = settings.turnState != null,
                        turnStateReceived = responseHeaders?.turnState != null,
                        turnStateAdopted = responseHeaders?.turnState != null && settings.turnState == null,
                    ),
                ),
            ),
            now(),
        )
        latestIndex.value = index
    }

    private data class PendingResponseMetadata(
        val response: io.github.stream29.kodex.openai.Response,
        val observation: ObservedResponseCompletion?,
        val outputTokens: Long?,
    )

    private class StreamingOutput(
        val outputIndex: Long,
        item: ResponseItem,
    ) {
        private val mutableEvents = MutableSharedFlow<ResponsesStreamEvent>(replay = Int.MAX_VALUE)
        val events = mutableEvents.asSharedFlow()
        val state: KodexAgentStateValue.RequestResponse = item.toRequestResponse(events)

        suspend fun emit(event: ResponsesStreamEvent) {
            mutableEvents.emit(event)
        }

    }

    private data class CompactionSnapshot(
        val index: Int,
        val settings: KodexAgentSettings,
    )

    private suspend fun startCompaction(): CompactionSnapshot =
        writeMutex.withLock {
            val currentState = state.value
            if (!currentState.isStable) {
                throw KodexAgentStateInvalidTransitionException(
                    "start an atomic operation",
                    currentState,
                )
            }
            currentState.requireCanCompact()
            val index = storage.latestIndex()
            check(index >= 0) { "Cannot compact an agent without initial state." }
            state.value = KodexAgentStateValue.Compacting
            CompactionSnapshot(
                index = index,
                settings = storage.getSettingsAt(index),
            )
        }

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun commitCompaction(
        compactionOutput: ResponseItem.Compaction,
    ): Int = writeMutex.withLock {
        check(state.value == KodexAgentStateValue.Compacting) {
            "Compaction ownership was lost before its result was committed."
        }
        val currentLatest = storage.latestIndex()
        val retainedItems = storage.buildCompactionRetainedItems(
            upToIndex = currentLatest,
        )
        val output = StableContextCompaction(
            id = compactionOutput.id,
            encryptedContent = compactionOutput.encryptedContent,
            retainedItems = retainedItems,
        )
        val index = storage.appendCompaction(
            output = output,
            timestamp = now(),
            nextWindowId = Uuid.generateV7().toString(),
            previousSettings = storage.getSettingsAt(currentLatest),
        )
        latestIndex.value = index
        index
    }

    private suspend fun finishCompaction() {
        withContext(NonCancellable) {
            writeMutex.withLock {
                val index = storage.latestIndex()
                latestIndex.value = index
                state.value = storage.stateAt(index)
            }
        }
    }

    private suspend fun startRequestResponse(): Int =
        writeMutex.withLock {
            val currentState = state.value
            if (!currentState.isStable) {
                throw KodexAgentStateInvalidTransitionException("start an atomic operation", currentState)
            }
            currentState.requireCanRequestResponseApi()
            val snapshotIndex = storage.latestIndex()
            check(snapshotIndex >= 0) { "Cannot request a response without initial state." }
            state.value = KodexAgentStateValue.RequestResponse.Started
            snapshotIndex
        }

    private suspend inline fun <T> writeResponseResult(block: () -> T): T =
        writeMutex.withLock {
            val currentState = state.value
            if (currentState !is KodexAgentStateValue.RequestResponse) {
                throw KodexAgentStateInvalidTransitionException("write a response result", currentState)
            }
            block()
        }

    private suspend fun finishRequestResponse() {
        withContext(NonCancellable) {
            writeMutex.withLock {
                val index = storage.latestIndex()
                latestIndex.value = index
                state.value = storage.stateAt(index)
            }
        }
    }

    private suspend inline fun <T> mutate(
        validate: (KodexAgentStateValue) -> Unit,
        inFlight: KodexAgentStateValue,
        resyncOnSuccess: Boolean = false,
        block: () -> T,
    ): T {
        writeMutex.lock()
        try {
            val currentState = state.value
            if (!currentState.isStable) {
                throw KodexAgentStateInvalidTransitionException("start an atomic operation", currentState)
            }
            validate(currentState)
            state.value = inFlight
            var succeeded = false
            try {
                return block().also { succeeded = true }
            } finally {
                if (!succeeded || resyncOnSuccess) {
                    withContext(NonCancellable) {
                        val index = storage.latestIndex()
                        latestIndex.value = index
                        state.value = storage.stateAt(index)
                    }
                }
            }
        } finally {
            writeMutex.unlock()
        }
    }
}

private val KodexAgentStateValue.isStable: Boolean
    get() = when (this) {
        KodexAgentStateValue.Empty,
        KodexAgentStateValue.UserMessage,
        KodexAgentStateValue.AssistantMessage,
        is KodexAgentStateValue.ToolPending,
        KodexAgentStateValue.ToolCompleted,
        -> true

        KodexAgentStateValue.ExternalWrite,
        is KodexAgentStateValue.RequestResponse,
        KodexAgentStateValue.Compacting,
        -> false
    }

private fun KodexAgentStateValue.requireCanRequestResponseApi() {
    if (!canRequestResponseApi) {
        throw KodexAgentStateInvalidTransitionException("request a response", this)
    }
}

private fun KodexAgentStateValue.requireCanCompact() {
    if (!canCompact) {
        throw KodexAgentStateInvalidTransitionException("compact context", this)
    }
}

private fun KodexAgentStateValue.requireCanAppendUserMessage() {
    if (!canAppendUserMessage) {
        throw KodexAgentStateInvalidTransitionException("append a user message", this)
    }
}

private fun KodexAgentStateValue.requireToolPending(): KodexAgentStateValue.ToolPending =
    this as? KodexAgentStateValue.ToolPending
        ?: throw KodexAgentStateInvalidTransitionException("complete tool calls", this)

private val StableStateByCommitType: Map<AgentCommitType, KodexAgentStateValue> = buildMap {
    for (type in listOf(
        AgentCommitType.UserMessage, AgentCommitType.AgentMessage, AgentCommitType.EventAskUser,
        AgentCommitType.EventSchedule, AgentCommitType.EventSubagentCompleted, AgentCommitType.EventTerminalExited,
        AgentCommitType.EventAcpSessionStopped,
    )) put(type, KodexAgentStateValue.UserMessage)
    for (type in listOf(
        AgentCommitType.AssistantMessageCommentary, AgentCommitType.AssistantMessageFinal,
    )) put(type, KodexAgentStateValue.AssistantMessage)
    for (type in listOf(
        AgentCommitType.ToolAwaitEvent, AgentCommitType.PlanUpdate, AgentCommitType.ToolCommandExecution,
        AgentCommitType.ToolPatch, AgentCommitType.ToolReadMedia, AgentCommitType.ToolInvalidCall,
        AgentCommitType.ToolServerSearch, AgentCommitType.ToolHostedWebSearch, AgentCommitType.ToolHostedImageGeneration,
        AgentCommitType.ToolJson, AgentCommitType.ToolText, AgentCommitType.ToolCustom,
    )) put(type, KodexAgentStateValue.ToolCompleted)
}

/** Pending work takes precedence; otherwise recover the latest stable phase from history. */
private suspend fun KodexAgentStorage.stateAt(index: Int): KodexAgentStateValue {
    if (index < 0) {
        return KodexAgentStateValue.Empty
    }

    val pending = pendingToolEventsAt(index)
    if (pending.isNotEmpty()) {
        return KodexAgentStateValue.ToolPending(pending)
    }

    val lastType = getLastCommitsIn(0..index, StableStateByCommitType.keys, limit = 1)
        .lastOrNull()
        ?.commit
        ?.commitType
    return lastType?.let(StableStateByCommitType::get) ?: KodexAgentStateValue.Empty
}

private fun List<PendingToolCall>.requireEvent(callId: String): PendingToolCall =
    firstOrNull { event -> event.callId == callId }
        ?: throw IllegalArgumentException("Tool output does not match a pending call id: $callId")

private fun PendingToolCall.matchesCompletedTool(completed: AgentCommit.CompletedTool): Boolean =
    when (this) {
        is PendingPlanUpdate -> completed is StablePlanUpdate
        is PendingCommandExecution -> completed is StableCommandExecution
        is PendingPatch -> completed is StablePatch
        is PendingReadMedia -> completed is StableReadMedia
        is PendingAwait -> completed is StableAwait
        is PendingInvalidToolCall -> completed is StableInvalidToolCall
        is PendingCustomToolCall -> completed is StableCustomTool
        is PendingFunctionToolCall -> completed is StableJsonTool || completed is StableTextTool
    }

private suspend fun KodexAgentStorage.unstableWithoutPendingToolCall(
    index: Int,
    callId: String,
): List<PendingRecord> {
    val events = unstableEventsAt(index)
    require(events.filterIsInstance<PendingToolCall>().any { event -> event.callId == callId }) {
        "Unstable clean timeline does not contain pending call id: $callId"
    }
    return events.filterNot { event -> event is PendingToolCall && event.callId == callId }
}

private suspend fun KodexAgentStorage.unstableEventsAt(index: Int): List<PendingRecord> =
    if (index < 0) emptyList() else getUnstableAtOrNull(index).orEmpty()

private suspend fun KodexAgentStorage.pendingToolEventsAt(index: Int): List<PendingToolCall> =
    unstableEventsAt(index).filterIsInstance<PendingToolCall>()

private suspend fun KodexAgentStorage.startsNewTurnAfter(index: Int): Boolean {
    if (index < 0) return false
    val last = getLastCommitsIn(0..index, AgentCommitType.TurnStartBoundaryTypes, limit = 1)
        .lastOrNull()
        ?.commit
        ?.commitType
    return last == AgentCommitType.AssistantMessageFinal
}

private suspend fun KodexAgentStorage.requireNoPendingServerToolSearch() {
    check(unstableEventsAt(latestIndex()).none { event -> event is PendingServerToolSearch }) {
        "Server tool-search call completed without an output."
    }
}

private fun ResponseItem.HistoryItem.toIndependentConversationCommit(): AgentCommit =
    when (this) {
        is ResponseItem.Message ->
            when (role) {
                MessageRole.User -> StableUserMessage(content)
                MessageRole.Developer -> StableDeveloperMessage(content)
                MessageRole.Assistant -> StableAssistantMessage(
                    content = content,
                    id = id,
                    phase = phase,
                )

                MessageRole.Tool ->
                    error("Tool-role messages are not part of the clean history model.")
            }

        is ResponseItem.AgentMessage ->
            StableAgentMessage(
                author = author,
                recipient = recipient,
                content = content,
            )

        is ResponseItem.Reasoning ->
            StableReasoning(this)

        is ResponseItem.WebSearchCall ->
            StableWebSearchCall(this)

        is ResponseItem.ImageGenerationCall ->
            StableImageGenerationCall(this)

        is ResponseItem.ToolCall,
        is ResponseItem.ToolCallOutput,
        is ResponseItem.ServerToolSearchCall,
        is ResponseItem.ServerToolSearchOutput,
        is ResponseItem.LocalShellCall,
        is ResponseItem.Compaction,
        is ResponseItem.CompactionSummary,
        is ResponseItem.ContextCompaction,
        -> error("Response item ${this::class.simpleName} requires a dedicated clean-history path.")
    }

private fun toolPendingState(events: List<PendingToolCall>): KodexAgentStateValue {
    return if (events.isEmpty()) {
        KodexAgentStateValue.ToolCompleted
    } else {
        KodexAgentStateValue.ToolPending(events)
    }
}

private fun ResponseItem.toRequestResponse(
    events: SharedFlow<ResponsesStreamEvent>,
): KodexAgentStateValue.RequestResponse {
    return when (this) {
        is ResponseItem.Message -> KodexAgentStateValue.RequestResponse.Message(events)
        is ResponseItem.AgentMessage -> KodexAgentStateValue.RequestResponse.AgentMessage(events)
        is ResponseItem.Reasoning -> KodexAgentStateValue.RequestResponse.Reasoning(events)
        is ResponseItem.ToolCall,
        is ResponseItem.ToolCallOutput,
        is ResponseItem.LocalShellCall,
        is ResponseItem.ServerToolSearchCall,
        is ResponseItem.ServerToolSearchOutput,
        is ResponseItem.WebSearchCall,
        is ResponseItem.ImageGenerationCall,
        -> KodexAgentStateValue.RequestResponse.ToolCall(events)

        else -> KodexAgentStateValue.RequestResponse.Unknown(events)
    }
}

private class RevertPruningStorage(
    private val delegate: MutableKodexAgentStorage,
    private val turnStore: TurnStore,
    private val turnAgentId: AgentId,
) : MutableKodexAgentStorage by delegate {
    override suspend fun revert(untilExclusive: Int) {
        val epochBefore = delegate.cacheNonce()
        delegate.revert(untilExclusive)
        turnStore.pruneControls(turnAgentId, epochBefore)
    }

    override suspend fun revertIfAt(expectedEpoch: Long, untilExclusive: Int): Long {
        val nextEpoch = delegate.revertIfAt(expectedEpoch, untilExclusive)
        turnStore.pruneControls(turnAgentId, expectedEpoch)
        return nextEpoch
    }
}
