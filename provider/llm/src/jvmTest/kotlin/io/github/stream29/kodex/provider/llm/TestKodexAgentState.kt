package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.provider.llm.acp.activeAcpContinuationWithIndex
import io.github.stream29.kodex.provider.llm.gemini.GeminiLlmProvider
import io.github.stream29.kodex.provider.llm.responses.ResponsesLlmProvider

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.env.protocol.QualifiedCwd
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Continuation

import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.agentstate.contract.ResponsesCompactionMode
import io.github.stream29.kodex.agentstate.contract.ProviderExecutionTarget
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseObservationSource
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.tool.readmedia.*
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Clock

private val testGeminiModel = ModelInfo(
    slug = OpenAiModelId("gemini-4-hydrogen"),
    displayName = "Gemini 4 Hydrogen",
    contextWindow = 1_048_576L,
)

internal fun testGeminiSettings(autoCompactionTokenLimit: Long? = null): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd("test-env", "."),
        runner = AgentRunnerSettings.fresh(AgentProviderConfig.Gemini("gemini", testGeminiModel.slug)),
        autoCompactionTokenLimit = autoCompactionTokenLimit,
    )

internal fun testGeminiProvider(store: Boolean = false): GeminiLlmProvider {
    // A catalog generation is stable across resolution, dispatch and recovery revalidation.
    val target = GeminiExecutionTarget(
        "gemini", "test-key", store,
        baseModels = listOf(testGeminiModel),
        catalogIdentity = Any(),
    )
    return GeminiLlmProvider(resolveTarget = { id -> target.takeIf { it.providerId == id } }, toolSpecs = emptyList())
}

/** Offline provider factory forcing zero-delay [retryDelay] by default so Concurrent suites never sleep. */
internal fun testResponsesProvider(
    client: OpenAiClient,
    toolSpecs: List<ToolSpec> = emptyList(),
    providerResolver: (suspend (String) -> ProviderExecutionTarget?)? = null,
    contextBudgetTokens: (AgentProviderConfig.Responses, Long?) -> Long? = { _, sessionLimit -> sessionLimit },
    clock: Clock = Clock.System,
    retryDelay: suspend (Long) -> Unit = {},
): ResponsesLlmProvider = ResponsesLlmProvider(
    client = client,
    toolSpecs = toolSpecs,
    providerResolver = providerResolver ?: { id -> ProviderExecutionTarget(id, ProviderTarget("https://example.invalid", "test-token"), ResponsesCompactionMode.RemoteV2) },
    contextBudgetTokens = contextBudgetTokens,
    clock = clock,
    retryDelay = retryDelay,
)

internal class TestTurnOwner(
    override val storage: MutableKodexAgentStorage,
    val clock: Clock = Clock.System,
) : RequestWrites, RequestControl, RemoteToolWrites {
    private var owner: MainTrackFrontier? = null

    fun modelRequest(writes: RequestWrites = this, control: RequestControl = this) =
        ModelRequest(writes, control, this)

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

    override fun observePreemptingControl(): Flow<Unit> = emptyFlow()
    override suspend fun hasValidPreemptingControl(): Boolean = false
    override suspend fun currentControlsVersion(): Long = 0L
    override fun observeControlsVersion(): Flow<Long> = emptyFlow()
    override suspend fun drainDeferredProgressNotes() {}

    override suspend fun recordResponsesObservation(observation: StableResponsesObservation) {
        append(listOf(observation))
    }

    override suspend fun <T> withStreamingOutput(block: suspend ProviderStreamSink.() -> T): T =
        error("Unexpected provider stream in a storage transition")

    override suspend fun commit(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        replayThrough: Long?,
        expectedPending: List<PendingRecord>?,
    ): Long {
        requireActiveTurn()
        return storage.commitIfAt(
            expected.revertClock,
            expected.turnClock,
            expected.mainTrackIndex,
            commits,
            clock.now(),
            replayThrough,
            expectedPending = expectedPending,
        )
    }

    override suspend fun commitModelResponse(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        pendingDrafts: List<PendingToolDraft>?,
        replayThrough: Long?,
    ): Long {
        requireActiveTurn()
        return storage.commitIfAt(
            expected.revertClock, expected.turnClock, expected.mainTrackIndex, commits, clock.now(), replayThrough,
            pendingDrafts = pendingDrafts,
        )
    }

    override suspend fun append(
        commits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        pendingDrafts: List<PendingToolDraft>?,
    ): Long {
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

    override suspend fun addPending(pending: PendingRecord): Long {
        requireActiveTurn()
        return storage.addPendingIfAt(checkNotNull(owner).revertClock, checkNotNull(owner).turnClock, pending, clock.now())
    }

    override suspend fun settlePending(
        pending: PendingRecord, completed: AgentCommit.CompletedTool?, trailingCommits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Long {
        requireActiveTurn()
        val bound = checkNotNull(owner)
        return storage.settlePendingIfAt(bound.revertClock, bound.turnClock, pending, completed, clock.now(), trailingCommits, patchSettings = patchSettings)
    }

    override suspend fun replacePending(oldPending: PendingRecord, newPending: PendingRecord): Long {
        requireActiveTurn()
        val bound = checkNotNull(owner)
        return storage.replacePendingIfAt(bound.revertClock, bound.turnClock, oldPending, newPending, clock.now())
    }

    override suspend fun createAskUser(
        questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode,
        source: AskUserSource.AcpNative, expectedAcpCursor: HistoryPosition,
    ): AskUserEntry = error("Unexpected ACP native ask")

    override suspend fun withdrawPendingAcpNativeAsksSinceCursor(
        cursorPosition: HistoryPosition, externalSessionId: String,
    ): AcpNativeAskCleanupOutcome = error("Unexpected ACP native ask withdrawal")

    override suspend fun invalidateAcpContinuationIfCurrent(externalSessionId: String, reason: String, historyUpperBound: Long?): Boolean {
        val frontier = currentFrontier()
        val active = storage.activeAcpContinuationWithIndex(storage.getSettingsAt(frontier.mainTrackIndex), frontier)
        if (active?.cursor?.externalSessionId != externalSessionId) return false
        commit(frontier, listOf(Continuation.Invalid(reason, historyUpperBound)))
        return true
    }
}

internal fun acpSwitchCodec(allowReuse: Boolean = true): SwitchCodec = object : SwitchCodec {
    override fun canReuseContinuation(source: KodexAgentSettings, continuation: Continuation, target: KodexAgentSettings): Boolean =
        allowReuse && continuation is Continuation.Acp && continuation.cwd == target.cwd &&
            continuation.clientConfigId == (target.runner.providerConfig as? AgentProviderConfig.Acp)?.clientConfigId
    override fun canReplay(window: List<AgentCommit>, target: KodexAgentSettings): Boolean = false
}

internal fun Flow<ObservedResponseEvent>.asObservedWireFlow(): Flow<ResponsesStreamEvent> =
    object : Flow<ResponsesStreamEvent> by map({ it.event }), OpenAiResponseObservationSource {
        override val eventsWithObservations: Flow<ObservedResponseEvent> = this@asObservedWireFlow
    }

internal val testRootPrefix = AgentContextPrefix(
    qualifiedCwd = QualifiedCwd("test", "."),
    sessionMeta = AgentSessionMeta(agentId = AgentId(1), name = "", agentPath = emptyList()),
)

internal fun testPrefix(): AgentContextPrefixSource = AgentContextPrefixSource { _, _ -> testRootPrefix }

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

internal suspend fun MutableKodexAgentStorage.appendTestCommits(vararg commits: AgentCommit): Long =
    currentMainTrackFrontier().let { commitIfAt(it.revertClock, it.turnClock, it.mainTrackIndex, commits.toList()) }

internal suspend fun KodexAgentStorage.testState(): AgentState =
    currentMainTrackFrontier().let { getStateAt(it.revertClock, it.mainTrackIndex) }

internal fun testStateStorage(): InMemoryKodexAgentStorage = InMemoryKodexAgentStorage(testResponsesSettings())
internal fun testUserMessage(text: String): StableUserMessage = StableUserMessage(listOf(ContentItem.InputText(text)))
internal fun testAssistantMessage(text: String): AssistantMessage =
    AssistantMessage.Final(listOf(ContentItem.OutputText(text)), phase = MessagePhase.FinalAnswer)

internal fun testFunctionCall(name: String, callId: String, arguments: String = """{"path":"$name.png"}""") =
    ResponseItem.FunctionCall(id = ResponseItemId("item_$callId"), name = ReadMediaTools.Name, arguments = arguments, callId = callId)

internal fun testCompletedTool(call: ResponseItem.FunctionCall, result: String): StableReadMedia =
    testToolResult(call, StableReadMediaResult.Success(ReadMediaToolOutput("data:image/png;base64,$result", MediaDetail.High)))

internal fun testToolResult(call: ResponseItem.FunctionCall, result: StableReadMediaResult): StableReadMedia = StableReadMedia(
    call.callId, call.id, OpenAiJsonCodec.decodeFromString(ReadMediaToolArguments.serializer(), call.arguments), result,
)

internal fun testSearchCall() = ResponseItem.ServerToolSearchCall(arguments = buildJsonObject { put("query", "tools") })
internal fun testSearchOutput() = ResponseItem.ServerToolSearchOutput(id = ResponseItemId("search_output"), status = "completed", tools = emptyList())
internal suspend fun KodexAgentStorage.groupAt(index: Long): List<AgentCommit> = getCommitExact(index).map { it.commit }
internal suspend fun InMemoryKodexAgentStorage.reopen(): InMemoryKodexAgentStorage =
    InMemoryKodexAgentStorage.importCommits(agentId, getCommitsIn(1L..currentHead().headIndex))
