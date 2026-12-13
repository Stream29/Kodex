package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstate.contract.KodexAgentState as KodexAgentStateContract
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.ProviderStreamSink
import io.github.stream29.kodex.agentstate.contract.ProviderTurn
import io.github.stream29.kodex.agentstate.contract.RequestFinish
import io.github.stream29.kodex.agentstate.contract.getStateAt
import io.github.stream29.kodex.agentstate.tool.visibleToolSpecs
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableReadMediaResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingReadMedia
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ext.activeAcpContinuationWithIndex
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.CompactionPhase
import io.github.stream29.kodex.openai.CompactionReason
import io.github.stream29.kodex.openai.CompactionTrigger
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.readmedia.MediaDetail
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolArguments
import io.github.stream29.kodex.tool.readmedia.ReadMediaToolOutput
import io.github.stream29.kodex.tool.readmedia.ReadMediaTools
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock
import kotlin.time.Instant

internal suspend fun testResponsesExecution(
    client: OpenAiClient,
    storage: MutableKodexAgentStorage,
    clock: Clock = Clock.System,
    providerResolver: (suspend (String) -> ProviderExecutionTarget?)? = null,
    toolSpecs: List<ToolSpec> = visibleToolSpecs(),
    contextBudgetTokens: (AgentProviderConfig.Responses, Long?) -> Long? = { _, sessionLimit -> sessionLimit },
    storeResponses: Boolean = false,
): TestResponsesExecution {
    val host = TestProviderHost(storage, clock).also { it.acquire() }
    val provider = ResponsesLlmProvider(
        client,
        toolSpecs,
        providerResolver,
        contextBudgetTokens = contextBudgetTokens,
        clock = clock,
        storeResponses = storeResponses,
    )
    val state = KodexAgentState(
        storage, { id, answer -> storage.answerAskUser(id, answer, clock.now()) }, AgentStateExecution(provider, host), clock,
    )
    return TestResponsesExecution(state, provider, host)
}

internal class TestResponsesExecution(
    val state: KodexAgentStateContract,
    val provider: ResponsesLlmProvider,
    val host: TestProviderHost,
) {
    suspend fun request(
        turn: ProviderTurn? = null,
        prefix: suspend (KodexAgentSettings) -> List<ResponseItem.HistoryItem> = { emptyList() },
    ): RequestFinish = provider.requestLlm(host, turn ?: ProviderTurn(), prefix)
}

internal class TestProviderHost(
    override val storage: MutableKodexAgentStorage,
    private val clock: Clock = Clock.System,
) : ProviderHost {
    private lateinit var owner: MainTrackFrontier
    val streams = mutableListOf<List<AgentStreamEvent>>()

    suspend fun acquire() {
        owner = storage.beginTurn().second
    }

    override suspend fun currentFrontier(): MainTrackFrontier = storage.currentMainTrackFrontier()

    override suspend fun requireActiveTurn() {
        currentCoroutineContext().ensureActive()
        val actual = currentFrontier()
        check(actual.revertClock == owner.revertClock && actual.turnClock == owner.turnClock) { "Turn ownership changed" }
    }

    override fun observePreemptingControl() = emptyFlow<Unit>()
    override suspend fun hasValidPreemptingControl() = false

    override suspend fun <T> withStreamingOutput(
        block: suspend ProviderStreamSink.() -> T,
    ): T {
        requireActiveTurn()
        val events = mutableListOf<AgentStreamEvent>()
        streams += events
        return ProviderStreamSink { events += it }.block()
    }

    override suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>): Int {
        requireActiveTurn()
        return storage.commitIfAt(expected.revertClock, expected.turnClock, expected.mainTrackIndex, commits, clock.now())
    }

    override suspend fun append(commits: List<AgentCommit>, patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?): Int {
        requireActiveTurn()
        return if (patchSettings == null) storage.commitIfAt(owner.revertClock, owner.turnClock, null, commits, clock.now())
        else storage.patchSettingsIfAt(owner.revertClock, owner.turnClock, commits, clock.now(), patchSettings)
            ?: currentFrontier().mainTrackIndex
    }

    override suspend fun addPending(pending: PendingRecord): Int {
        requireActiveTurn()
        return storage.addPendingIfAt(owner.revertClock, owner.turnClock, pending, clock.now())
    }

    override suspend fun settlePending(
        pending: PendingRecord, completed: AgentCommit.CompletedTool?, trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Int {
        requireActiveTurn()
        return storage.settlePendingIfAt(owner.revertClock, owner.turnClock, pending, completed, clock.now(), trailingCommits, patchSettings)
    }

    override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Int {
        requireActiveTurn()
        return storage.replacePendingIfAt(owner.revertClock, owner.turnClock, oldPending, newPending, clock.now())
    }

    override suspend fun createAskUser(questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode) =
        storage.createAskUser(questions, clock.now(), deliveryMode, owner.revertClock)

    override suspend fun rollbackAcpContinuationIfPresent(
        externalSessionId: String,
        created: Boolean,
        expectedNextWatermark: Int,
        previousWatermark: Int?,
    ): Boolean {
        requireActiveTurn()
        return storage.rollbackAcpContinuationAt(
            owner, externalSessionId, created, expectedNextWatermark, previousWatermark, clock.now(),
        )
    }

    override suspend fun invalidateAcpContinuationIfCurrent(
        externalSessionId: String,
        reason: String,
    ): Boolean {
        requireActiveTurn()
        return storage.invalidateAcpContinuationAt(owner, externalSessionId, reason, clock.now())
    }
}

internal suspend fun MutableKodexAgentStorage.invalidateAcpContinuationAt(
    owner: MainTrackFrontier,
    externalSessionId: String,
    reason: String,
    timestamp: Instant,
): Boolean {
    require(reason == "cancel_unfenced") { "Unexpected ACP invalidation reason: $reason" }
    val frontier = currentMainTrackFrontier()
    if (frontier.revertClock != owner.revertClock || frontier.turnClock != owner.turnClock) {
        error("Turn ownership changed")
    }
    if (frontier.mainTrackIndex < 0) return false
    val settings = getSettingsAtOrNull(frontier.mainTrackIndex) ?: return false
    val active = activeAcpContinuationWithIndex(settings, frontier) ?: return false
    if (active.cursor.externalSessionId != externalSessionId) return false
    commitIfAt(
        frontier.revertClock,
        frontier.turnClock,
        frontier.mainTrackIndex,
        listOf(StableContinuationInvalid(reason)),
        timestamp,
    )
    return true
}

internal suspend fun MutableKodexAgentStorage.rollbackAcpContinuationAt(
    owner: MainTrackFrontier,
    externalSessionId: String,
    created: Boolean,
    expectedNextWatermark: Int,
    previousWatermark: Int?,
    timestamp: Instant,
): Boolean {
    val frontier = currentMainTrackFrontier()
    if (frontier.revertClock != owner.revertClock || frontier.turnClock != owner.turnClock) {
        error("Turn ownership changed")
    }
    if (frontier.mainTrackIndex < 0) return false
    val settings = getSettingsAtOrNull(frontier.mainTrackIndex) ?: return false
    val active = activeAcpContinuationWithIndex(settings, frontier) ?: return false
    if (active.cursor.externalSessionId != externalSessionId) return false
    val rollbackCommit: AgentCommit = if (created) {
        StableContinuationInvalid("prompt_not_attempted")
    } else {
        if (active.cursor.lastDispatchedCommitIndex != expectedNextWatermark) return false
        StableContinuation(
            active.cursor.copy(lastDispatchedCommitIndex = previousWatermark),
            frontier.revertClock.value,
        )
    }
    commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(rollbackCommit), timestamp)
    return true
}

internal fun testResponsesSettings(
    model: OpenAiModelId = OpenAiModelId("test-model"),
    cwd: AgentCwd = AgentCwd("test-env", "."),
    name: String = "",
    autoCompactionTokenLimit: Long? = null,
    runner: AgentRunnerSettings.Responses = AgentRunnerSettings.Responses(AgentProviderConfig.Responses(providerId = "test-provider", model = model)),
): KodexAgentSettings = KodexAgentSettings(
    cwd = cwd,
    name = name,
    runner = runner,
    autoCompactionTokenLimit = autoCompactionTokenLimit,
)

internal fun KodexAgentSettings.withResponses(
    transform: AgentRunnerSettings.Responses.() -> AgentRunnerSettings.Responses,
): KodexAgentSettings {
    val current = runner as AgentRunnerSettings.Responses
    return copy(runner = current.transform())
}

internal val KodexAgentSettings.responsesRunner: AgentRunnerSettings.Responses
    get() = runner as AgentRunnerSettings.Responses

internal suspend fun MutableKodexAgentStorage.appendTestCommits(vararg commits: AgentCommit): Int {
    val frontier = currentMainTrackFrontier()
    return commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, commits.toList())
}

internal suspend fun KodexAgentStorage.testState(): AgentState =
    currentMainTrackFrontier().let { getStateAt(it.revertClock, it.mainTrackIndex) }

internal suspend fun KodexAgentStateContract.appendUserMessage(content: List<ContentItem>): Int =
    consumeSteer(listOf(StableUserMessage(content)))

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

internal fun testCompletedTool(call: ResponseItem.FunctionCall, result: String): StableReadMedia = testToolResult(
    call,
    StableReadMediaResult.Success(ReadMediaToolOutput(imageUrl = "data:image/png;base64,$result", detail = MediaDetail.High)),
)

internal fun testToolResult(call: ResponseItem.FunctionCall, result: StableReadMediaResult): StableReadMedia = StableReadMedia(
    callId = call.callId,
    itemId = call.id,
    arguments = OpenAiJsonCodec.decodeFromString(ReadMediaToolArguments.serializer(), call.arguments),
    result = result,
)

internal fun testPendingTool(call: ResponseItem.FunctionCall): PendingReadMedia = PendingReadMedia(
    callId = call.callId,
    itemId = call.id,
    arguments = OpenAiJsonCodec.decodeFromString(ReadMediaToolArguments.serializer(), call.arguments),
)

internal fun testSearchCall() = ResponseItem.ServerToolSearchCall(arguments = buildJsonObject { put("query", "tools") })

internal fun testSearchOutput() =
    ResponseItem.ServerToolSearchOutput(id = ResponseItemId("search_output"), status = "completed", tools = emptyList())

internal suspend fun TestResponsesExecution.manualCompact(): Int =
    state.compact(CompactionTrigger.Manual, CompactionReason.UserRequested, CompactionPhase.StandaloneTurn)

internal suspend fun KodexAgentStorage.groupAt(index: Int): List<AgentCommit> =
    getCommitExact(index).map { it.commit }

internal suspend fun KodexAgentStorage.recordsOf(vararg types: AgentCommitType): List<AgentCommit> =
    getCommitsIn(0..currentHead().headIndex, types.toSet()).map { it.commit }

internal suspend fun InMemoryKodexAgentStorage.reopen(): InMemoryKodexAgentStorage =
    InMemoryKodexAgentStorage.importCommits(agentId, getCommitsIn(0..currentHead().headIndex))
