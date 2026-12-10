package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentcontext.contract.RemoteContextScan
import io.github.stream29.kodex.agentcontext.prefix.impl.AgentContextPrefixResolver
import io.github.stream29.kodex.agentcontext.prefix.render.render
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.AgentStreamKind
import io.github.stream29.kodex.agentstate.contract.KodexAgentState
import io.github.stream29.kodex.agentstate.contract.KodexAgentStateValue
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderUnavailableException
import io.github.stream29.kodex.agentstate.contract.ReconfigureExecutionResult
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.StreamingTurnScope
import io.github.stream29.kodex.agentstate.contract.SwitchCodec
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRejection
import io.github.stream29.kodex.agentstate.contract.SwitchLlmRequest
import io.github.stream29.kodex.agentstate.contract.SwitchLlmResult
import io.github.stream29.kodex.agentstate.contract.canAppendUserMessage
import io.github.stream29.kodex.agentstate.contract.canCompact
import io.github.stream29.kodex.agentstate.contract.canRequestResponseApi
import io.github.stream29.kodex.agentstate.contract.isStableState
import io.github.stream29.kodex.agentstate.tool.toPendingToolEvent
import io.github.stream29.kodex.agentstate.tool.visibleToolSpecs
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ContinuationCursor
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableCommitPhase
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableDeveloperMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableImageGenerationCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReasoning
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableWebSearchCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TokenCountDiagnostics
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.callId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.codexRequestWindowId
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingCommandExecution
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingInvalidToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPatch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingServerToolSearch
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSetCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ControlCommandStorage
import io.github.stream29.kodex.agentstorage.contract.ControlSettlementWrite
import io.github.stream29.kodex.agentstorage.contract.scopedOwnerFence
import io.github.stream29.kodex.agentstate.contract.commitControlEffect
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.ControlRejection
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.ext.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.ext.answerAskUser
import io.github.stream29.kodex.agentstorage.contract.ext.appendCompaction
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
import io.github.stream29.kodex.agentstorage.contract.ext.createAskUser
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.contract.getAskUsersAt
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.openai.CodexResponsesMetadata
import io.github.stream29.kodex.openai.CodexResponsesRequestKind
import io.github.stream29.kodex.openai.CompactionImplementation
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionStrategy
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.CompactionTurnMetadata
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponseStreamIncompleteException
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.effectiveContextWindow
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.contract.ObservedResponseCompletion
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.withReadObservations
import io.github.stream29.kodex.openai.client.explicitModerationReason
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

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
    providerResolver: (suspend (providerId: String) -> ProviderExecutionTarget?)? = null,
    modelResolver: ((providerId: String, model: OpenAiModelId) -> ModelInfo)? = null,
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
            providerResolver = providerResolver,
            modelResolver = modelResolver,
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

private class KodexAgentStateImpl(
    scope: CoroutineScope,
    private val client: OpenAiClient,
    override val storage: MutableKodexAgentStorage,
    override val turnStore: TurnStore,
    contextSettings: StateFlow<AgentContextSettings>,
    remoteContextProvider: (suspend (agentId: AgentId, cwd: String, sources: AgentContextSourceSettings) -> RemoteContextScan?)?,
    private val registeredEnvironmentNames: () -> Map<String, String>,
    private val providerResolver: (suspend (providerId: String) -> ProviderExecutionTarget?)?,
    modelResolver: ((providerId: String, model: OpenAiModelId) -> ModelInfo)?,
    private val toolSpecs: List<ToolSpec>,
    private val clock: Clock,
    private val fallbackThreadId: String,
    loadedLatestIndex: Int,
    initialState: KodexAgentStateValue,
) : KodexAgentState, io.github.stream29.kodex.agentstate.contract.AgentLlmProvider, CoroutineScope by scope {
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

    private val residentResponsesProvider: ResponsesLlmProvider by lazy {
        ResponsesLlmProvider(
            switchCodec = ResponsesSwitchCodec(
                providerResolver = providerResolver,
                contextBudgetTokens = { config ->
                    modelResolver?.invoke(config.providerId, config.model)?.effectiveContextWindow()
                },
                estimateRequestInput = { settings, window ->
                    estimateResponsesInputTokens(responseInput(settings, window), settings.instructions, toolSpecs)
                },
            ),
            request = { _, _, _ -> requestResponseApi() },
            compact = { _, _, trigger, reason, phase -> compact(trigger, reason, phase) },
            completeTool = { _, completed -> completeToolCall(completed) },
            clear = { _, message, includeAwaits, onCommitted ->
                healOrphanedPendingRecords(message, includeAwaits, onCommitted)
            },
        )
    }

    override val switchCodec: io.github.stream29.kodex.agentstate.contract.SwitchCodec
        get() = residentResponsesProvider.switchCodec

    override suspend fun requestLlm(
        host: io.github.stream29.kodex.agentstate.contract.ProviderHost,
        turn: io.github.stream29.kodex.agentstate.contract.ProviderTurn,
        prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem>,
    ): RequestFinish = residentResponsesProvider.requestLlm(host, turn, prefix)

    override suspend fun compact(
        host: io.github.stream29.kodex.agentstate.contract.ProviderHost,
        turn: io.github.stream29.kodex.agentstate.contract.ProviderTurn,
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int = residentResponsesProvider.compact(host, turn, trigger, reason, phase)

    override suspend fun completeToolCall(
        host: io.github.stream29.kodex.agentstate.contract.ProviderHost,
        completed: AgentCommit.CompletedTool,
    ): Int = residentResponsesProvider.completeToolCall(host, completed)

    override suspend fun clearPending(
        host: io.github.stream29.kodex.agentstate.contract.ProviderHost,
        message: String,
        includeAwaits: Boolean,
        onCommitted: (Int) -> Unit,
    ): Int = residentResponsesProvider.clearPending(host, message, includeAwaits, onCommitted)

    override fun supportsAutoCompaction(settings: KodexAgentSettings): Boolean =
        residentResponsesProvider.supportsAutoCompaction(settings)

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

    override suspend fun <T> withExecutionSettings(block: suspend (KodexAgentSettings) -> T): T =
        writeMutex.withLock {
            val current = state.value
            if (!current.isStableState && current !is KodexAgentStateValue.RequestResponse) {
                throw KodexAgentStateInvalidTransitionException("read locked execution settings", current)
            }
            block(storage.getSettingsAt(storage.latestIndex()))
        }

    override suspend fun recordSubagentCreation(event: StableSubagentCreatedEvent) {
        writeMutex.withLock {
            val current = state.value
            if (!current.isStableState && current !is KodexAgentStateValue.RequestResponse) {
                throw KodexAgentStateInvalidTransitionException("record subagent creation", current)
            }
            latestIndex.value = storage.commit(listOf(event), now())
        }
    }

    override suspend fun <T> withStreamingTurn(
        allowEmpty: Boolean,
        block: suspend StreamingTurnScope.() -> T,
    ): T {
        val (snapshotIndex, settings) = startStreamingTurn(allowEmpty)
        val turnScope = object : StreamingTurnScope {
            override val snapshotIndex: Int = snapshotIndex
            override val settings: KodexAgentSettings = settings

            override fun startOutput(kind: AgentStreamKind): MutableSharedFlow<AgentStreamEvent> {
                val flow = MutableSharedFlow<AgentStreamEvent>(replay = Int.MAX_VALUE)
                state.value = kind.toRequestResponseState(flow.asSharedFlow())
                return flow
            }

            override fun finishOutput() {
                if (state.value is KodexAgentStateValue.RequestResponse) {
                    state.value = KodexAgentStateValue.RequestResponse.Started
                }
            }

            override suspend fun commitInFlight(commits: List<AgentCommit>): Int =
                writeResponseResult {
                    val idx = storage.commit(commits, now())
                    latestIndex.value = idx
                    idx
                }

            override suspend fun updateSettingsInFlight(
                transform: (KodexAgentSettings) -> KodexAgentSettings,
            ): Int? = writeResponseResult {
                val current = storage.getSettingsAt(storage.latestIndex())
                val updated = transform(current)
                if (updated == current) return@writeResponseResult null
                val idx = storage.commit(listOf(updated), now())
                latestIndex.value = idx
                idx
            }
        }
        return try {
            turnScope.block()
        } finally {
            finishRequestResponse()
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun withCompactingTurn(
        produceCheckpoint: suspend (snapshotIndex: Int, settings: KodexAgentSettings) -> CompactionCheckpoint,
    ): Int {
        val snapshot = startCompaction()
        return try {
            val checkpoint = produceCheckpoint(snapshot.index, snapshot.settings)
            writeMutex.withLock {
                check(state.value == KodexAgentStateValue.Compacting) {
                    "Compaction ownership was lost before its result was committed."
                }
                val currentLatest = storage.latestIndex()
                val effectStorage = object : MutableKodexAgentStorage by storage {
                    override suspend fun commit(commits: List<AgentCommit>, timestamp: Instant): Int =
                        storage.commitControlEffect(commits, timestamp)
                }
                val index = effectStorage.appendCompaction(
                    output = checkpoint,
                    timestamp = now(),
                    nextWindowId = Uuid.generateV7().toString(),
                    previousSettings = storage.getSettingsAt(currentLatest),
                )
                latestIndex.value = index
                index
            }
        } finally {
            finishCompaction()
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun withProviderCompaction(
        produce: suspend (snapshotIndex: Int, settings: KodexAgentSettings) -> io.github.stream29.kodex.agentstate.contract.ProviderCompaction,
    ): Int {
        val snapshot = startCompaction()
        val frontier = storage.currentFrontier()
        return try {
            val output = produce(snapshot.index, snapshot.settings)
            writeMutex.withLock {
                check(state.value == KodexAgentStateValue.Compacting) {
                    "Compaction ownership was lost before its result was committed."
                }
                val nextSettings = snapshot.settings.copy(
                    windowNumber = snapshot.settings.windowNumber + 1,
                    previousWindowId = snapshot.settings.windowId,
                    windowId = Uuid.generateV7().toString(),
                )
                val continuation = output.continuation?.let { StableContinuation(it, revertClock = frontier.epoch) }
                    ?: StableContinuationInvalid(
                        reason = if (output.checkpoint is StableSummaryCompaction) "compaction_summary" else "compaction",
                    )
                val commits = listOf(output.checkpoint, nextSettings, output.usage, continuation)
                val index = storage.commitControlEffect(commits, now(), frontier)
                latestIndex.value = index
                state.value = storage.stateAt(index)
                index
            }
        } finally {
            finishCompaction()
        }
    }

    override suspend fun requestResponseApi(): RequestFinish {
        var terminalReason: RequestFinish? = null
        var responseHeaders: OpenAiResponseHeaders? = null
        var observedResponseId: String? = null
        lastResponseFailure = null

        withStreamingTurn {
            val responsesRunner = requireNotNull(settings.runner as? AgentRunnerSettings.Responses) {
                "requestResponseApi() requires a Responses runner, got ${settings.runner::class.simpleName}."
            }
            val revertClock = storage.currentFrontier().epoch
            val requestCursor = responsesContinuationAt(revertClock, snapshotIndex, settings)
            var responseTurnState = requestCursor?.turnState
            var turnStateReceived = false
            var turnStateAdopted = false
            try {
                var activeOutputIndex: Long? = null
                var activeFlow: MutableSharedFlow<AgentStreamEvent>? = null
                var activeToolKey: String? = null
                var completed: PendingResponseMetadata? = null
                val outputEstimate = ResponseOutputEstimate()

                suspend fun acceptResponseEvent(event: ResponsesStreamEvent) {
                    when (event) {
                        is ResponsesStreamEvent.OutputItemAdded -> {
                            activeOutputIndex = event.outputIndex
                            activeToolKey = event.item.streamingToolInputKey()
                            val flow = startOutput(event.item.toAgentStreamKind())
                            activeFlow = flow
                            for (mapped in event.toAgentStreamEvents(activeToolKey)) {
                                flow.emit(mapped)
                            }
                        }

                        else -> {
                            val flow = activeFlow ?: return
                            for (mapped in event.toAgentStreamEvents(activeToolKey)) {
                                flow.emit(mapped)
                            }
                        }
                    }
                }

                fun completeResponseOutput(outputIndex: Long) {
                    if (activeOutputIndex == outputIndex) {
                        activeOutputIndex = null
                        activeFlow = null
                        activeToolKey = null
                        finishOutput()
                    }
                }

                val messageWindow = storage.activeMessageWindowAt(snapshotIndex)
                val input = responseInput(settings, messageWindow)
                val threadId = settings.threadId.ifEmpty { settings.firstWindowId.ifEmpty { fallbackThreadId } }
                val windowId = settings.codexRequestWindowId(threadId)
                val resolvedTarget = resolveProviderOrNull(responsesRunner.providerConfig.providerId)?.target
                client.createResponse(
                    model = responsesRunner.providerConfig.model,
                    input = input,
                    instructions = settings.instructions,
                    store = false,
                    previousResponseId = requestCursor?.previousResponseId,
                    tools = toolSpecs,
                    toolChoice = responsesRunner.toolChoice,
                    parallelToolCalls = responsesRunner.parallelToolCalls,
                    reasoning = responsesRunner.reasoning,
                    include = responsesRunner.include,
                    serviceTier = responsesRunner.providerConfig.serviceTier,
                    promptCacheKey = responsesRunner.promptCacheKey ?: threadId,
                    text = responsesRunner.text,
                    installationId = responsesRunner.installationId,
                    sessionId = responsesRunner.sessionId,
                    threadId = threadId,
                    turnId = settings.turnId,
                    windowId = windowId,
                    threadSource = "user",
                    turnTrigger = "user",
                    turnState = requestCursor?.turnState,
                    target = resolvedTarget,
                    onResponseHeaders = { headers ->
                        val failure = headers.failure
                        if (failure != null) {
                            lastResponseFailure = failure
                        } else {
                            responseHeaders = headers
                            headers.turnState?.let { value ->
                                turnStateReceived = true
                                if (responseTurnState == null) {
                                    try {
                                        val cursor = ContinuationCursor.Responses(
                                            providerId = responsesRunner.providerConfig.providerId,
                                            model = responsesRunner.providerConfig.model,
                                            cwd = settings.cwd,
                                            turnState = value,
                                            previousResponseId = requestCursor?.previousResponseId,
                                        )
                                        if (appendTurnState(settings.turnId, cursor, revertClock)) {
                                            responseTurnState = value
                                            turnStateAdopted = true
                                        }
                                    } catch (failure: CancellationException) {
                                        throw failure
                                    } catch (failure: Throwable) {
                                        throw IllegalStateException("Unable to persist the Responses turn state.", failure)
                                    }
                                }
                            }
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
                        withContext(NonCancellable) {
                            writeResponseResult {
                                val continuation = StableContinuation(
                                    cursor = ContinuationCursor.Responses(
                                        providerId = responsesRunner.providerConfig.providerId,
                                        model = responsesRunner.providerConfig.model,
                                        cwd = settings.cwd,
                                        turnState = responseTurnState,
                                        previousResponseId = result.response.id,
                                    ),
                                    revertClock = revertClock,
                                )
                                appendResponseMetadata(
                                    result, responseHeaders, settings, responsesRunner, windowId, continuation,
                                    turnStateSent = requestCursor?.turnState != null,
                                    turnStateReceived = turnStateReceived,
                                    turnStateAdopted = turnStateAdopted,
                                )
                            }
                        }
                    }
                }
            } catch (failure: OpenAiRetryableStreamException) {
                lastResponseFailure = failure.diagnostic
                terminalReason = RequestFinish.Retryable
            }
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

    override suspend fun isAutoCompactionEnabled(): Boolean {
        val resolver = providerResolver ?: return true
        val latest = latestIndex.value
        if (latest < 0) return false
        val settings = storage.getSettingsAt(latest)
        return when (val runner = settings.runner) {
            is AgentRunnerSettings.Responses -> {
                val resolved = resolver(runner.providerConfig.providerId) ?: return false
                resolved.compactionMode != ResponsesCompactionMode.Disabled
            }
            is AgentRunnerSettings.Acp -> false
        }
    }

    private suspend fun resolveProviderOrNull(providerId: String): ProviderExecutionTarget? {
        val resolver = providerResolver ?: return null
        return resolver(providerId) ?: throw ProviderUnavailableException(providerId)
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun compact(
        trigger: CompactionTrigger,
        reason: CompactionReason,
        phase: CompactionPhase,
    ): Int = withCompactingTurn { snapshotIndex, snapshotSettings ->
        val responsesRunner = requireNotNull(snapshotSettings.runner as? AgentRunnerSettings.Responses) {
            "Default compact() requires a Responses runner; ACP compaction uses its resident provider."
        }
        val resolvedProvider = resolveProviderOrNull(responsesRunner.providerConfig.providerId)
        val compactionMode = resolvedProvider?.compactionMode ?: ResponsesCompactionMode.RemoteV2
        val retainedItems = storage.buildCompactionRetainedItems(upToIndex = storage.latestIndex())

        when (compactionMode) {
            ResponsesCompactionMode.Disabled -> {
                throw IllegalStateException(
                    "Context compaction is disabled for provider '${responsesRunner.providerConfig.providerId}'.",
                )
            }
            is ResponsesCompactionMode.LocalSummary -> {
                val summaryModel = compactionMode.summaryModel ?: responsesRunner.providerConfig.model
                val plaintextCommits = readPlaintextCommitsForHandoff(storage, snapshotIndex)
                val plaintextInput = projectPlaintextHistoryForCompaction(
                    commits = plaintextCommits,
                    environmentNames = registeredEnvironmentNames(),
                )
                val summary = requestLocalCompactionSummary(
                    client = client,
                    target = resolvedProvider?.target,
                    model = summaryModel,
                    historyInput = plaintextInput,
                )
                StableSummaryCompaction(
                    summary = summary,
                    retainedItems = retainedItems,
                )
            }
            ResponsesCompactionMode.RemoteV2 -> {
                val messageWindow = storage.activeMessageWindowAt(snapshotIndex)
                val input = modelHistory(messageWindow)
                val threadId = snapshotSettings.threadId.ifEmpty { snapshotSettings.firstWindowId.ifEmpty { fallbackThreadId } }
                val windowId = snapshotSettings.codexRequestWindowId(threadId)
                val metadata = CodexResponsesMetadata(
                    installationId = responsesRunner.installationId,
                    sessionId = responsesRunner.sessionId,
                    threadId = threadId,
                    turnId = snapshotSettings.turnId,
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
                    request = snapshotSettings.toResponsesApiRequest(
                        input = input + ResponseItem.CompactionTrigger,
                        clientMetadata = clientMetadata,
                        tools = toolSpecs,
                        previousResponseId = responsesContinuationAt(
                            storage.currentFrontier().epoch, snapshotIndex, snapshotSettings,
                        )?.previousResponseId,
                    ),
                    target = resolvedProvider?.target,
                )
                StableContextCompaction(
                    id = result.compactionOutput.id,
                    encryptedContent = result.compactionOutput.encryptedContent,
                    retainedItems = retainedItems,
                )
            }
        }
    }

    private fun modelHistory(commits: List<AgentCommit>): List<ResponseItem.HistoryItem> =
        ModelHistoryProjection(registeredEnvironmentNames()).project(commits)

    private suspend fun responseInput(
        settings: KodexAgentSettings,
        window: List<AgentCommit>,
    ): List<ResponseItem.HistoryItem> =
        contextPrefixResolver.resolve(settings, storage.agentId).render() + modelHistory(window)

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
        val commandStorage = storage as? ControlCommandStorage
        val owner = commandStorage?.scopedOwnerFence()
        if (commandStorage != null && owner != null) {
            return consumeOwnedSteer(commandStorage, owner)
        }
        writeMutex.lock()
        try {
            val currentState = state.value
            if (!currentState.isStableState) {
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
                if (steer.targetEpoch != null && steer.targetEpoch != currentFrontier.epoch) {
                    continue
                }
                for (event in steer.events) {
                    if (event is StableAskUserEvent) {
                        val entry = committedAskUsers[event.askId]
                        if (entry == null || entry.answer?.response != event.response) {
                            continue
                        }
                        if (!deliveredAskIds.add(event.askId)) {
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
                        event is StableTerminalExitedEvent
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

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun consumeOwnedSteer(
        commandStorage: ControlCommandStorage,
        owner: io.github.stream29.kodex.agentstorage.contract.StorageOwnerFence,
    ): List<AgentCommit.Steerable> = writeMutex.withLock {
        state.value.requireCanAppendUserMessage()
        val leaseId = checkNotNull(owner.leaseId)
        val accepted = mutableListOf<AgentCommit.Steerable>()
        while (true) {
            val envelope = turnStore.claimHead(turnAgentId, leaseId) ?: break
            val command = envelope.control as? TurnControl.Steer ?: break
            if (commandStorage.getControlResult(command.commandId) != null) {
                turnStore.ackHead(turnAgentId, leaseId, command.commandId)
                continue
            }
            val frontier = storage.currentFrontier()
            if (command.targetEpoch != null && command.targetEpoch != frontier.epoch) {
                commandStorage.settleControl(frontier, owner, command, ControlResult.Rejected(ControlRejection.StaleEpoch))
                turnStore.ackHead(turnAgentId, leaseId, command.commandId)
                continue
            }
            if (frontier.latestIndex < 0) {
                commandStorage.settleControl(frontier, owner, command, ControlResult.Rejected(ControlRejection.PreconditionFailed))
                turnStore.ackHead(turnAgentId, leaseId, command.commandId)
                continue
            }
            require(storage.pendingToolEventsAt(frontier.latestIndex).isEmpty())
            val asks = storage.getAskUsersAt(frontier.latestIndex).associateBy { it.askId }
            val delivered = storage.getCommitsIn(0..frontier.latestIndex, setOf(AgentCommitType.EventAskUser))
                .mapNotNullTo(mutableSetOf()) { (it.commit as? StableAskUserEvent)?.askId }
            val events = command.events.filter { event ->
                event !is StableAskUserEvent ||
                    (asks[event.askId]?.answer?.response == event.response && delivered.add(event.askId))
            }
            var settings = storage.getSettingsAt(frontier.latestIndex)
            var startsNewTurn = storage.startsNewTurnAfter(frontier.latestIndex)
            val batches = events.map { event ->
                val userInput = event is StableUserMessage || event is StableAskUserEvent ||
                    event is StableScheduleEvent || event is StableSubagentCompletedEvent || event is StableTerminalExitedEvent
                buildList<AgentCommit> {
                    if (userInput && startsNewTurn) {
                        settings = settings.copy(turnId = Uuid.generateV7().toString())
                        add(settings)
                    }
                    add(event)
                    startsNewTurn = when {
                        event is StableAssistantMessage -> event.phase != MessagePhase.Commentary
                        userInput -> false
                        else -> startsNewTurn
                    }
                }
            }
            val result = commandStorage.commitIfAt(frontier, owner, command, batches, now())
            if (result is ControlSettlementWrite.Recorded) {
                if (events.isNotEmpty()) kotlin.coroutines.coroutineContext[TurnExecutionObservation]?.command(command)
                accepted += events
            }
            val index = storage.latestIndex()
            latestIndex.value = index
            state.value = storage.stateAt(index)
            turnStore.ackHead(turnAgentId, leaseId, command.commandId)
        }
        accepted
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

    override suspend fun healOrphanedPendingRecords(
        message: String,
        includeAwaits: Boolean,
        onCommitted: (Int) -> Unit,
    ): Int =
        mutate(
            validate = {},
            inFlight = KodexAgentStateValue.ExternalWrite,
            resyncOnSuccess = true,
        ) {
            var currentIndex = storage.latestIndex()
            if (currentIndex < 0) return@mutate currentIndex
            val currentRecords = storage.unstableEventsAt(currentIndex)
            val orphaned = if (includeAwaits) currentRecords else currentRecords.filter { it !is PendingAwait }
            if (orphaned.isEmpty()) return@mutate currentIndex

            val remaining = currentRecords.toMutableList()
            for (record in orphaned) {
                remaining.remove(record)
                val commits: List<AgentCommit> = when (record) {
                    is PendingToolCall -> listOf(
                        record.toFailedToolEvent(message),
                        UnstableSnapshot(remaining.toList()),
                    )
                    is PendingAcpToolCall -> listOf(
                        record.toFailedStableToolCall(message),
                        UnstableSnapshot(remaining.toList()),
                    )
                    is PendingServerToolSearch -> listOf(
                        UnstableSnapshot(remaining.toList()),
                    )
                }
                currentIndex = storage.commit(commits, now())
                onCommitted(currentIndex)
            }
            currentIndex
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
        if (current == update) return@withLock true
        require(
            expect.cwd == update.cwd &&
                expect.runner == update.runner,
        ) {
            "Use reconfigureAgentExecution to change cwd or runner."
        }
        appendSettings(update)
        true
    }

    @OptIn(ExperimentalUuidApi::class)
    override suspend fun reconfigureExecution(
        expectNonce: Long?,
        targetEnvironmentId: String,
        targetCwd: String,
        targetRunner: AgentRunnerSettings,
        advanceWindow: Boolean,
        checkpoint: CompactionCheckpoint?,
    ): ReconfigureExecutionResult = writeMutex.withLock {
        val currentState = state.value
        if (!currentState.isStableState || currentState is KodexAgentStateValue.ToolPending) {
            throw KodexAgentStateInvalidTransitionException("reconfigure agent execution", currentState)
        }
        val frontier = storage.currentFrontier()
        require(frontier.latestIndex >= 0) { "Execution reconfiguration requires an initialized agent." }
        if (expectNonce != null && frontier.epoch != expectNonce) {
            return@withLock ReconfigureExecutionResult(
                matched = false,
                committedIndex = frontier.latestIndex,
                settings = storage.getSettingsAt(frontier.latestIndex),
            )
        }
        val current = storage.getSettingsAt(frontier.latestIndex)
        val nextSettings = if (advanceWindow) {
            current.copy(
                cwd = AgentCwd(targetEnvironmentId, targetCwd),
                runner = targetRunner,
                windowNumber = current.windowNumber + 1,
                previousWindowId = current.windowId,
                windowId = Uuid.generateV7().toString(),
            )
        } else {
            current.copy(
                cwd = AgentCwd(targetEnvironmentId, targetCwd),
                runner = targetRunner,
            )
        }
        if (nextSettings == current && checkpoint == null) {
            storage.commitControlEffect(emptyList(), now())
            return@withLock ReconfigureExecutionResult(
                matched = true,
                committedIndex = frontier.latestIndex,
                settings = current,
            )
        }
        val activeCursor = storage.latestActiveContinuation(frontier.epoch, frontier.latestIndex)?.cursor
        val matchesTargetBinding = when (activeCursor) {
            is ContinuationCursor.Responses -> activeCursor.matchesResponsesBinding(targetRunner.providerConfig, nextSettings.cwd)
            is ContinuationCursor.Acp -> activeCursor.clientConfigId ==
                (targetRunner.providerConfig as? AgentProviderConfig.Acp)?.clientConfigId && activeCursor.cwd == nextSettings.cwd
            null -> false
        }
        val commits = buildList<AgentCommit> {
            if (checkpoint != null) add(checkpoint)
            add(nextSettings)
            if (checkpoint != null || advanceWindow) add(LlmRequestMeta.Compaction(0L))
            if (activeCursor != null && (checkpoint != null || advanceWindow || !matchesTargetBinding)) {
                add(StableContinuationInvalid(reason = "reconfigure_execution"))
            }
        }
        val committed = storage.commitControlEffect(commits, now(), frontier)
        latestIndex.value = committed
        state.value = storage.stateAt(committed)
        ReconfigureExecutionResult(
            matched = true,
            committedIndex = committed,
            settings = nextSettings,
        )
    }

    override suspend fun switchLlm(
        request: SwitchLlmRequest,
        targetCodec: SwitchCodec,
    ): SwitchLlmResult = writeMutex.withLock {
        val currentState = state.value
        if (currentState is KodexAgentStateValue.ToolPending) {
            return@withLock SwitchLlmResult.Rejected(SwitchLlmRejection.PendingTools)
        }
        if (!currentState.isStableState) {
            return@withLock SwitchLlmResult.Rejected(SwitchLlmRejection.InvalidState)
        }

        val frontier = storage.currentFrontier()
        if (frontier.latestIndex < 0) {
            return@withLock SwitchLlmResult.Rejected(
                SwitchLlmRejection.InvalidState,
                "Execution switching requires initialized settings.",
            )
        }
        if (request.expectedEpoch != null && frontier.epoch != request.expectedEpoch) {
            return@withLock SwitchLlmResult.Rejected(SwitchLlmRejection.StaleEpoch)
        }
        val source = storage.getSettingsAt(frontier.latestIndex)
        val sourceRunner = source.runner
        val targetProviderConfig = request.providerConfig
        val targetRunner = when (targetProviderConfig) {
            is AgentProviderConfig.Responses -> {
                val sameProtocol = sourceRunner as? AgentRunnerSettings.Responses
                val sameBinding = sameProtocol?.takeIf {
                    source.cwd == request.cwd && it.providerConfig.providerId == targetProviderConfig.providerId
                }
                val options = request.responsesOptions
                AgentRunnerSettings.Responses(
                    providerConfig = targetProviderConfig,
                    reasoningSummary = options?.reasoningSummary ?: sameProtocol?.reasoningSummary
                        ?: io.github.stream29.kodex.openai.ReasoningSummary.Auto,
                    reasoningContext = options?.reasoningContext ?: sameProtocol?.reasoningContext
                        ?: io.github.stream29.kodex.openai.ReasoningContext.Auto,
                    toolChoice = options?.toolChoice ?: sameProtocol?.toolChoice
                        ?: io.github.stream29.kodex.openai.ToolChoice.Auto,
                    parallelToolCalls = options?.parallelToolCalls ?: sameProtocol?.parallelToolCalls ?: false,
                    include = options?.include ?: sameProtocol?.include.orEmpty(),
                    text = options?.text ?: sameProtocol?.text ?: io.github.stream29.kodex.openai.TextControls(),
                    promptCacheKey = if (options != null) options.promptCacheKey else sameProtocol?.promptCacheKey,
                    installationId = sameBinding?.installationId,
                    sessionId = sameBinding?.sessionId,
                )
            }
            is AgentProviderConfig.Acp ->
                AgentRunnerSettings.Acp(targetProviderConfig)
        }
        val activeContinuation = storage.latestActiveContinuation(frontier.epoch, frontier.latestIndex)
        val targetSettings = source.copy(cwd = request.cwd, runner = targetRunner)
        try {
            val reuse = activeContinuation != null &&
                targetCodec.canReuseContinuation(source, activeContinuation.cursor, request)
            if (targetSettings == source && (reuse || activeContinuation == null)) {
                storage.commitControlEffect(emptyList(), now(), frontier)
                return@withLock SwitchLlmResult.Applied(frontier.latestIndex, compacted = false, continuationReused = reuse)
            }

            // A new ACP binding onboards history when it first executes. Responses preflights
            // the same window it will send on a normal request, without writing to that window.
            if (!reuse && targetProviderConfig is AgentProviderConfig.Responses) {
                val window = storage.activeMessageWindowAt(frontier.latestIndex)
                val checkpointProviderId = if (window.any { it is StableContextCompaction }) {
                    storage.getCommitAtOrBefore(frontier.latestIndex, AgentCommitType.CompactionCheckpointTypes)
                        ?.let { storage.getSettingsAtOrNull(it.index) }
                        ?.let { (it.runner as? AgentRunnerSettings.Responses)?.providerConfig?.providerId }
                } else null
                targetCodec.validateReplay(window, request, targetSettings, checkpointProviderId)?.let { rejection ->
                    return@withLock SwitchLlmResult.Rejected(
                        SwitchLlmRejection.MigrationFailed,
                        rejection.detail,
                        rejection.reason,
                    )
                }
            }
            val commits = if (!reuse && activeContinuation != null) {
                listOf(targetSettings, StableContinuationInvalid(reason = "switch_llm"))
            } else {
                listOf(targetSettings)
            }
            val index = storage.commitControlEffect(commits, now(), frontier)
            latestIndex.value = index
            state.value = storage.stateAt(index)
            SwitchLlmResult.Applied(
                commitIndex = index,
                compacted = false,
                continuationReused = reuse,
            )
        } catch (_: io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException) {
            SwitchLlmResult.Rejected(SwitchLlmRejection.FrontierChanged)
        } catch (failure: ProviderUnavailableException) {
            SwitchLlmResult.Rejected(SwitchLlmRejection.TargetUnavailable, failure.message)
        }
    }

    override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry = writeMutex.withLock {
        val created = storage.createAskUser(questions, now(), deliveryMode)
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
        val existingList = storage.getAskUsersAt(frontier.latestIndex)
        val entryIndex = existingList.indexOfFirst { it.askId == askId }
        if (entryIndex < 0) throw AskUserEntryNotFound(askId)
        val existing = existingList[entryIndex]
        if (existing.answer != null) {
            throw AskUserAlreadyAnswered(askId)
        }
        val askEvent = StableAskUserEvent(
            askId = existing.askId,
            arguments = existing.questions,
            response = response,
        )
        when (existing.deliveryMode) {
            AskUserDeliveryMode.SteerTurn -> {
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

            AskUserDeliveryMode.SynchronousCli -> {
                // Persist AskUserSnapshot + StableAskUserEvent atomically without preempting the active turn.
                val timestamp = now()
                val answered = existing.copy(
                    answer = io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer(
                        response = response,
                        answeredAt = timestamp,
                    ),
                )
                val updatedEntries = existingList.toMutableList().apply { set(entryIndex, answered) }
                val index = storage.commit(
                    listOf(
                        io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot(updatedEntries),
                        askEvent,
                    ),
                    timestamp,
                )
                latestIndex.value = index
                answered
            }
        }
    }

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

    private suspend fun responsesContinuationAt(
        revertClock: Long,
        index: Int,
        settings: KodexAgentSettings,
    ): ContinuationCursor.Responses? =
        (storage.latestActiveContinuation(revertClock, index)?.cursor as? ContinuationCursor.Responses)
            ?.takeIf { it.matchesResponsesBinding(settings.runner.providerConfig, settings.cwd) }

    private suspend fun appendTurnState(
        turnId: String,
        cursor: ContinuationCursor.Responses,
        revertClock: Long,
    ): Boolean = writeResponseResult {
        val frontier = storage.currentFrontier()
        val latestSettings = storage.getSettingsAt(frontier.latestIndex)
        if (frontier.epoch != revertClock || latestSettings.turnId != turnId ||
            !cursor.matchesResponsesBinding(latestSettings.runner.providerConfig, latestSettings.cwd)
        ) {
            return@writeResponseResult false
        }
        latestIndex.value = storage.commit(listOf(StableContinuation(cursor, revertClock)), now())
        true
    }

    private suspend fun appendResponseMetadata(
        result: PendingResponseMetadata,
        responseHeaders: OpenAiResponseHeaders?,
        settings: KodexAgentSettings,
        responsesRunner: AgentRunnerSettings.Responses,
        requestWindowId: String,
        continuation: StableContinuation,
        turnStateSent: Boolean,
        turnStateReceived: Boolean,
        turnStateAdopted: Boolean,
    ) {
        val response = result.response
        val reportedTotalTokens = response.usage?.totalTokens ?: result.observation?.reportedTotalTokens
        val elapsedNanoseconds = result.observation?.elapsed?.inWholeNanoseconds?.takeIf { it in 1L until Long.MAX_VALUE }
        val outputTokens = result.outputTokens?.takeIf { it >= 0 }
        val metadata = if (elapsedNanoseconds != null && outputTokens != null) {
            val contextTokens = reportedTotalTokens ?: storage.getLlmRequestMetaAtOrNull(storage.latestIndex())?.totalTokens ?: 0L
            LlmRequestMeta.Response(
                totalTokens = contextTokens,
                elapsedNanoseconds = elapsedNanoseconds,
                outputTokens = outputTokens,
                usage = response.usage,
                diagnostics = TokenCountDiagnostics(
                    turnId = settings.turnId,
                    windowId = requestWindowId,
                    requestedModel = responsesRunner.providerConfig.model.value,
                    requestedReasoningEffort = responsesRunner.reasoning.effort.wireName,
                    requestedServiceTier = responsesRunner.providerConfig.serviceTier.requestValue,
                    responseId = response.id,
                    requestId = responseHeaders?.requestId,
                    model = response.model,
                    serviceTier = response.serviceTier,
                    turnStateSent = turnStateSent,
                    turnStateReceived = turnStateReceived,
                    turnStateAdopted = turnStateAdopted,
                ),
            )
        } else {
            reportedTotalTokens?.let { LlmRequestMeta.Usage(it) }
        }
        val commits = if (metadata == null) listOf(continuation) else listOf(metadata, continuation)
        latestIndex.value = storage.commit(commits, now())
    }

    private data class PendingResponseMetadata(
        val response: io.github.stream29.kodex.openai.Response,
        val observation: ObservedResponseCompletion?,
        val outputTokens: Long?,
    )

    private data class CompactionSnapshot(
        val index: Int,
        val settings: KodexAgentSettings,
    )

    private suspend fun startCompaction(): CompactionSnapshot =
        writeMutex.withLock {
            val currentState = state.value
            if (!currentState.isStableState) {
                throw KodexAgentStateInvalidTransitionException("start an atomic operation", currentState)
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

    private suspend fun finishCompaction() {
        withContext(NonCancellable) {
            writeMutex.withLock {
                val index = storage.latestIndex()
                latestIndex.value = index
                state.value = storage.stateAt(index)
            }
        }
    }

    private suspend fun startStreamingTurn(allowEmpty: Boolean): Pair<Int, KodexAgentSettings> =
        writeMutex.withLock {
            val currentState = state.value
            if (!currentState.isStableState) {
                throw KodexAgentStateInvalidTransitionException("start an atomic operation", currentState)
            }
            if (!allowEmpty || currentState != KodexAgentStateValue.Empty) {
                currentState.requireCanRequestResponseApi()
            }
            val snapshotIndex = storage.latestIndex()
            check(snapshotIndex >= 0) { "Cannot start a turn without initial state." }
            state.value = KodexAgentStateValue.RequestResponse.Started
            snapshotIndex to storage.getSettingsAt(snapshotIndex)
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
            if (!currentState.isStableState) {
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

private fun AgentStreamKind.toRequestResponseState(
    events: SharedFlow<AgentStreamEvent>,
): KodexAgentStateValue.RequestResponse = when (this) {
    AgentStreamKind.Message -> KodexAgentStateValue.RequestResponse.Message(events)
    AgentStreamKind.AgentMessage -> KodexAgentStateValue.RequestResponse.AgentMessage(events)
    AgentStreamKind.Reasoning -> KodexAgentStateValue.RequestResponse.Reasoning(events)
    AgentStreamKind.ToolCall -> KodexAgentStateValue.RequestResponse.ToolCall(events)
    AgentStreamKind.Unknown -> KodexAgentStateValue.RequestResponse.Unknown(events)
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

private fun StableCommitPhase.toAgentStateValue(): KodexAgentStateValue = when (this) {
    StableCommitPhase.UserMessage -> KodexAgentStateValue.UserMessage
    StableCommitPhase.AssistantMessage -> KodexAgentStateValue.AssistantMessage
    StableCommitPhase.ToolCompleted -> KodexAgentStateValue.ToolCompleted
}

/** Pending work takes precedence; otherwise recover the latest stable phase via canonical [AgentCommitType.toStableCommitPhase]. */
private suspend fun KodexAgentStorage.stateAt(index: Int): KodexAgentStateValue {
    if (index < 0) {
        return KodexAgentStateValue.Empty
    }

    val pending = pendingToolEventsAt(index)
    if (pending.isNotEmpty()) {
        return KodexAgentStateValue.ToolPending(pending)
    }

    val lastType = getLastCommitsIn(0..index, AgentCommitType.StatePhaseCommitTypes, limit = 1)
        .lastOrNull()
        ?.commit
        ?.commitType
    return lastType?.toStableCommitPhase()?.toAgentStateValue() ?: KodexAgentStateValue.Empty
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
        is PendingSetCwd -> completed is StableSetCwd
        is PendingInvalidToolCall -> completed is StableInvalidToolCall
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
    return last in AgentCommitType.TurnTerminalTypes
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
