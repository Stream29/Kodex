package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstate.tool.visibleToolSpecs
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.ext.latestActiveContinuation
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseObservationSource
import io.github.stream29.kodex.openai.client.test.MockOpenAiClientBuilder
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.readmedia.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.Instant

internal val EmptyTestPrefixSource: AgentContextPrefixSource = AgentContextPrefixSource { settings, _ ->
    AgentContextPrefix(
        cwd = settings.cwd.path,
        requestUserInputMode = settings.requestUserInputMode,
    )
}

internal fun <T : ResponseItem> List<T>.withoutRenderedPrefix(): List<T> {
    require(size >= 2) { "Expected rendered prefix messages ahead of history, got $size items" }
    val dev = this[0] as? ResponseItem.Message
    val env = this[1] as? ResponseItem.Message
    require(dev?.role == MessageRole.Developer && env?.role == MessageRole.User) {
        "Expected [Developer, User(<environment_context>)] prefix, got ${take(2)}"
    }
    return drop(2)
}

/** Offline provider factory forcing zero-delay [retryDelay] by default so Concurrent suites never sleep. */
internal fun testResponsesProvider(
    client: OpenAiClient,
    toolSpecs: List<ToolSpec> = emptyList(),
    providerResolver: (suspend (String) -> ProviderExecutionTarget?)? = null,
    contextBudgetTokens: (AgentProviderConfig.Responses, Long?) -> Long? = { _, sessionLimit -> sessionLimit },
    prefixSource: AgentContextPrefixSource? = null,
    clock: Clock = Clock.System,
    storeResponses: Boolean = false,
    retryDelay: suspend (Long) -> Unit = {},
): ResponsesLlmProvider = ResponsesLlmProvider(
    client = client,
    toolSpecs = toolSpecs,
    providerResolver = providerResolver ?: { id -> ProviderExecutionTarget(id, ProviderTarget("https://example.invalid", "test-token"), ResponsesCompactionMode.RemoteV2) },
    contextBudgetTokens = contextBudgetTokens,
    prefixSource = prefixSource,
    clock = clock,
    storeResponses = storeResponses,
    retryDelay = retryDelay,
)

internal suspend fun testResponsesExecution(
    client: OpenAiClient,
    storage: MutableKodexAgentStorage,
    clock: Clock = Clock.System,
    providerResolver: (suspend (String) -> ProviderExecutionTarget?)? = null,
    toolSpecs: List<ToolSpec> = visibleToolSpecs(),
    contextBudgetTokens: (AgentProviderConfig.Responses, Long?) -> Long? = { _, sessionLimit -> sessionLimit },
    prefixSource: AgentContextPrefixSource? = null,
    storeResponses: Boolean = false,
    retryDelay: suspend (Long) -> Unit = {},
): TestResponsesExecution {
    val effectivePrefix = prefixSource ?: EmptyTestPrefixSource
    val host = TestProviderHost(storage, clock).also { it.acquire() }
    val provider = testResponsesProvider(client, toolSpecs, providerResolver, contextBudgetTokens, prefixSource, clock, storeResponses, retryDelay)
    return TestResponsesExecution(provider, host, effectivePrefix)
}

internal suspend fun <T> withTestExecution(
    storage: MutableKodexAgentStorage = testStateStorage(),
    clock: Clock = Clock.System,
    providerResolver: (suspend (String) -> ProviderExecutionTarget?)? = null,
    toolSpecs: List<ToolSpec> = visibleToolSpecs(),
    contextBudgetTokens: (AgentProviderConfig.Responses, Long?) -> Long? = { _, sessionLimit -> sessionLimit },
    prefixSource: AgentContextPrefixSource? = null,
    storeResponses: Boolean = false,
    retryDelay: suspend (Long) -> Unit = {},
    mock: MockOpenAiClientBuilder.() -> Unit = {},
    block: suspend TestResponsesExecution.() -> T,
): T = mockOpenAiClient(mock).use { client ->
    testResponsesExecution(client, storage, clock, providerResolver, toolSpecs, contextBudgetTokens, prefixSource, storeResponses, retryDelay).block()
}

internal class TestResponsesExecution(
    val provider: ResponsesLlmProvider,
    val host: TestProviderHost,
    private val defaultPrefix: AgentContextPrefixSource = EmptyTestPrefixSource,
) {
    // Existing tests call state operations on their explicitly acquired host.
    val state: TestProviderHost get() = host

    suspend fun compact(trigger: CompactionTrigger, reason: CompactionReason, phase: CompactionPhase): Int =
        host.compactAtSafePoint(provider, defaultPrefix, trigger, reason, phase)

    suspend fun request(
        turn: ProviderTurn? = null,
        prefix: AgentContextPrefixSource = defaultPrefix,
    ): RequestFinish = provider.requestLlm(host, turn ?: ProviderTurn(), prefix)
}

internal class TestProviderHost(
    override val storage: MutableKodexAgentStorage,
    val clock: Clock = Clock.System,
    private val onStreamEvent: (AgentStreamEvent) -> Unit = {},
) : ProviderHost {
    private var owner: MainTrackFrontier? = null
    val streams = mutableListOf<List<AgentStreamEvent>>()
    val leadingControl = MutableStateFlow<TurnControl?>(null)

    fun bind(frontier: MainTrackFrontier) { owner = frontier }
    suspend fun acquire(): MainTrackFrontier = storage.beginTurn().second.also { owner = it }
    fun rebindRevertClock(newClock: RevertClock) { owner = owner?.copy(revertClock = newClock) }

    override suspend fun currentFrontier(): MainTrackFrontier = storage.currentMainTrackFrontier()
    override suspend fun requireActiveTurn() {
        currentCoroutineContext().ensureActive()
        val bound = checkNotNull(owner) { "No active turn bound" }
        val actual = currentFrontier()
        check(actual.revertClock == bound.revertClock && actual.turnClock == bound.turnClock) {
            "Turn ownership changed: expected=$bound, actual=$actual"
        }
    }

    override fun observePreemptingControl(): Flow<Unit> = leadingControl.filter { it.canPreempt() }.map {}
    override suspend fun hasValidPreemptingControl(): Boolean = leadingControl.value.canPreempt()

    private fun TurnControl?.canPreempt(): Boolean {
        val bound = owner ?: return false
        if (this?.targetEpoch?.let { it != bound.revertClock } == true) return false
        return when (this) {
            is TurnControl.Steer -> events.isNotEmpty()
            is TurnControl.ReconfigureExecution, is TurnControl.Revert -> true
            else -> false
        }
    }

    override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T {
        requireActiveTurn()
        val events = mutableListOf<AgentStreamEvent>().also { streams += it }
        return ProviderStreamSink { event -> events += event; onStreamEvent(event) }.block()
    }

    override suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>, replayThrough: Int?): Int {
        requireActiveTurn()
        return storage.commitIfAt(expected.revertClock, expected.turnClock, expected.mainTrackIndex, commits, clock.now(), replayThrough)
    }

    override suspend fun append(
        commits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        pendingDrafts: List<PendingToolDraft>?,
    ): Int {
        requireActiveTurn()
        val bound = checkNotNull(owner)
        return if (patchSettings == null) storage.commitIfAt(
            bound.revertClock, bound.turnClock, null, commits, clock.now(), pendingDrafts = pendingDrafts,
        )
        else {
            require(pendingDrafts == null) { "pendingDrafts cannot be combined with patchSettings." }
            storage.patchSettingsIfAt(bound.revertClock, bound.turnClock, commits, clock.now(), transform = patchSettings)
                ?: currentFrontier().mainTrackIndex
        }
    }

    override suspend fun addPending(pending: PendingRecord): Int {
        requireActiveTurn()
        return storage.addPendingIfAt(checkNotNull(owner).revertClock, checkNotNull(owner).turnClock, pending, clock.now())
    }

    override suspend fun settlePending(
        pending: PendingRecord, completed: AgentCommit.CompletedTool?, trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Int {
        requireActiveTurn()
        val bound = checkNotNull(owner)
        return storage.settlePendingIfAt(bound.revertClock, bound.turnClock, pending, completed, clock.now(), trailingCommits, patchSettings = patchSettings)
    }

    override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Int {
        requireActiveTurn()
        val bound = checkNotNull(owner)
        return storage.replacePendingIfAt(bound.revertClock, bound.turnClock, oldPending, newPending, clock.now())
    }

    override suspend fun createAskUser(
        questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode, source: AskUserSource?,
    ): AskUserEntry = storage.createAskUser(questions, clock.now(), deliveryMode, owner?.revertClock, source).entry

    suspend fun createAskUser(questions: RequestUserInputArgs): AskUserEntry =
        createAskUser(questions, AskUserDeliveryMode.SteerTurn)

    override suspend fun rollbackAcpContinuationIfPresent(
        externalSessionId: String, created: Boolean, expectedNextWatermark: Int, previousWatermark: Int?,
    ): Boolean {
        requireActiveTurn()
        return storage.rollbackAcpContinuationAt(checkNotNull(owner), externalSessionId, created, expectedNextWatermark, previousWatermark, clock.now())
    }

    override suspend fun invalidateAcpContinuationIfCurrent(externalSessionId: String, reason: String): Boolean {
        requireActiveTurn()
        return storage.invalidateAcpContinuationAt(checkNotNull(owner), externalSessionId, reason, clock.now())
    }

    suspend fun appendCommits(vararg commits: AgentCommit): Int = commit(currentFrontier(), commits.toList())
    suspend fun activeContinuation(): StableContinuation? =
        storage.latestActiveContinuation(checkNotNull(owner).revertClock.value, currentFrontier().mainTrackIndex)
    suspend fun records(vararg types: AgentCommitType): List<AgentCommit> =
        storage.getCommitsIn(0..currentFrontier().mainTrackIndex, types.toSet(), checkNotNull(owner).revertClock).map { it.commit }
}

internal fun closeResources(vararg closers: () -> Unit) {
    var failure: Throwable? = null
    for (closer in closers) {
        try { closer() } catch (error: Throwable) {
            if (failure != null) failure.addSuppressed(error) else failure = error
        }
    }
    if (failure != null) throw failure
}

internal fun acpSwitchCodec(allowReuse: Boolean = true): SwitchCodec = object : SwitchCodec {
    override suspend fun canReuseContinuation(source: KodexAgentSettings, continuation: ContinuationCursor, target: SwitchLlmRequest): Boolean =
        allowReuse && continuation is ContinuationCursor.Acp &&
            continuation.clientConfigId == (target.providerConfig as? AgentProviderConfig.Acp)?.clientConfigId &&
            continuation.cwd == target.cwd

    override suspend fun validateReplay(
        replay: SwitchReplayInput, target: SwitchLlmRequest, targetSettings: KodexAgentSettings, nativeCheckpointProviderId: String?,
    ): SwitchReplayDecision = if (target.providerConfig is AgentProviderConfig.Acp) {
        SwitchReplaySelection(replay.incremental != null)
    } else {
        SwitchReplayRejection(SwitchReplayFailure.IncompatibleHistory, "An ACP target binding is required.")
    }
}

internal suspend fun MutableKodexAgentStorage.invalidateAcpContinuationAt(
    owner: MainTrackFrontier, externalSessionId: String, reason: String, timestamp: Instant,
): Boolean {
    require(reason == "cancel_unfenced") { "Unexpected ACP invalidation reason: $reason" }
    val frontier = currentMainTrackFrontier()
    if (frontier.revertClock != owner.revertClock || frontier.turnClock != owner.turnClock) error("Turn ownership changed")
    if (frontier.mainTrackIndex < 0) return false
    val settings = getSettingsAtOrNull(frontier.mainTrackIndex) ?: return false
    val active = activeAcpContinuationWithIndex(settings, frontier) ?: return false
    if (active.cursor.externalSessionId != externalSessionId) return false
    commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(StableContinuationInvalid(reason)), timestamp)
    return true
}

internal suspend fun MutableKodexAgentStorage.rollbackAcpContinuationAt(
    owner: MainTrackFrontier, externalSessionId: String, created: Boolean,
    expectedNextWatermark: Int, previousWatermark: Int?, timestamp: Instant,
): Boolean {
    val frontier = currentMainTrackFrontier()
    if (frontier.revertClock != owner.revertClock || frontier.turnClock != owner.turnClock) error("Turn ownership changed")
    if (frontier.mainTrackIndex < 0) return false
    val settings = getSettingsAtOrNull(frontier.mainTrackIndex) ?: return false
    val active = activeAcpContinuationWithIndex(settings, frontier) ?: return false
    if (active.cursor.externalSessionId != externalSessionId) return false
    val rollbackCommit: AgentCommit = if (created) {
        StableContinuationInvalid("prompt_not_attempted")
    } else {
        if (active.cursor.lastDispatchedCommitIndex != expectedNextWatermark) return false
        StableContinuation(active.cursor.copy(lastDispatchedCommitIndex = previousWatermark), frontier.revertClock.value)
    }
    commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(rollbackCommit), timestamp)
    return true
}

internal fun Flow<ObservedResponseEvent>.asObservedWireFlow(): Flow<ResponsesStreamEvent> =
    object : Flow<ResponsesStreamEvent> by map({ it.event }), OpenAiResponseObservationSource {
        override val eventsWithObservations: Flow<ObservedResponseEvent> = this@asObservedWireFlow
    }

internal fun testResponsesSettings(
    model: OpenAiModelId = OpenAiModelId("test-model"),
    cwd: AgentCwd = AgentCwd("test-env", "."),
    name: String = "",
    autoCompactionTokenLimit: Long? = null,
    runner: AgentRunnerSettings.Responses = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test-provider", model)),
): KodexAgentSettings = KodexAgentSettings(cwd = cwd, name = name, runner = runner, autoCompactionTokenLimit = autoCompactionTokenLimit)

internal fun KodexAgentSettings.withResponses(transform: AgentRunnerSettings.Responses.() -> AgentRunnerSettings.Responses): KodexAgentSettings =
    copy(runner = (runner as AgentRunnerSettings.Responses).transform())

internal val KodexAgentSettings.responsesRunner: AgentRunnerSettings.Responses get() = runner as AgentRunnerSettings.Responses

internal suspend fun MutableKodexAgentStorage.appendTestCommits(vararg commits: AgentCommit): Int =
    currentMainTrackFrontier().let { commitIfAt(it.revertClock, it.turnClock, it.mainTrackIndex, commits.toList()) }

internal suspend fun MutableKodexAgentStorage.appendTestSubagentEvent(
    event: StableSubagentCreatedEvent,
    clock: Clock = Clock.System,
) {
    patchSettingsIfAt(currentHead().revertClock, trailingCommits = listOf(event), timestamp = clock.now()) { null }
}

internal suspend fun KodexAgentStorage.testState(): AgentState =
    currentMainTrackFrontier().let { getStateAt(it.revertClock, it.mainTrackIndex) }

internal suspend fun TestProviderHost.appendUserMessage(content: List<ContentItem>): Int =
    consumeSteer(listOf(StableUserMessage(content)))

internal suspend fun TestProviderHost.compareAndSetSettings(expect: KodexAgentSettings, update: KodexAgentSettings): Boolean =
    storage.compareAndSetSettings(expect, update, clock)

internal fun testStateStorage(): InMemoryKodexAgentStorage = InMemoryKodexAgentStorage(testResponsesSettings())
internal fun testUserMessage(text: String): StableUserMessage = StableUserMessage(listOf(ContentItem.InputText(text)))
internal fun testAssistantMessage(text: String): StableAssistantMessage =
    StableAssistantMessage(listOf(ContentItem.OutputText(text)), phase = MessagePhase.FinalAnswer)

internal fun testFunctionCall(name: String, callId: String, arguments: String = """{"path":"$name.png"}""") =
    ResponseItem.FunctionCall(id = ResponseItemId("item_$callId"), name = ReadMediaTools.Name, arguments = arguments, callId = callId)

internal fun testToolResponse(vararg calls: ResponseItem.FunctionCall) = flow {
    calls.forEachIndexed { index, call -> emit(ResponsesStreamEvent.OutputItemDone(index.toLong(), call)) }
    emit(ResponsesStreamEvent.Completed(Response(id = "tool-response", endTurn = false)))
}

internal fun testCompletedTool(call: ResponseItem.FunctionCall, result: String): StableReadMedia =
    testToolResult(call, StableReadMediaResult.Success(ReadMediaToolOutput("data:image/png;base64,$result", MediaDetail.High)))

internal fun testToolResult(call: ResponseItem.FunctionCall, result: StableReadMediaResult): StableReadMedia = StableReadMedia(
    call.callId, call.id, OpenAiJsonCodec.decodeFromString(ReadMediaToolArguments.serializer(), call.arguments), result,
)

internal fun testPendingTool(call: ResponseItem.FunctionCall): PendingReadMedia =
    PendingReadMedia(call.callId, call.id, OpenAiJsonCodec.decodeFromString(ReadMediaToolArguments.serializer(), call.arguments))

internal fun testSearchCall() = ResponseItem.ServerToolSearchCall(arguments = buildJsonObject { put("query", "tools") })
internal fun testSearchOutput() = ResponseItem.ServerToolSearchOutput(id = ResponseItemId("search_output"), status = "completed", tools = emptyList())
internal suspend fun TestResponsesExecution.manualCompact(): Int =
    compact(CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)
internal suspend fun KodexAgentStorage.groupAt(index: Int): List<AgentCommit> = getCommitExact(index).map { it.commit }
internal suspend fun KodexAgentStorage.recordsOf(vararg types: AgentCommitType): List<AgentCommit> =
    getCommitsIn(0..currentHead().headIndex, types.toSet()).map { it.commit }
internal suspend fun InMemoryKodexAgentStorage.reopen(): InMemoryKodexAgentStorage =
    InMemoryKodexAgentStorage.importCommits(agentId, getCommitsIn(0..currentHead().headIndex))
