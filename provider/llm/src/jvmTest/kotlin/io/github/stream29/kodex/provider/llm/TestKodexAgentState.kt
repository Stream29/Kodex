package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentcontext.prefix.contract.AgentContextPrefix
import io.github.stream29.kodex.agentcontext.prefix.contract.AgentSessionMeta
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.env.protocol.QualifiedCwd
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.ObservedResponseEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseObservationSource
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesTurnSession
import io.github.stream29.kodex.openai.client.contract.RemoteCompactionPurpose
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import io.github.stream29.kodex.provider.llm.gemini.GeminiLlmProvider
import io.github.stream29.kodex.tool.readmedia.*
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

internal fun testGeminiSettings(): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd("test-env", "."),
        runner = AgentRunnerSettings.fresh(LlmConfig.Gemini("gemini", testGeminiModel.slug)),
    )

internal fun testProviderAuthority(
    onRequireSend: suspend (ModelInput) -> Unit = {},
    onRequireAcpMutation: suspend (ModelInput, String, String?) -> Unit = { _, _, _ -> },
): ProviderAuthority = object : ProviderAuthority {
    override suspend fun requireSend(input: ModelInput) = onRequireSend(input)
    override suspend fun requireAcpMutation(input: ModelInput, externalSessionId: String, commandId: String?) =
        onRequireAcpMutation(input, externalSessionId, commandId)
}

internal fun testGeminiProvider(
    store: Boolean = false,
    agentId: AgentId = AgentId(1),
    authority: ProviderAuthority = testProviderAuthority(),
): GeminiLlmProvider {
    // A catalog generation is stable across resolution, dispatch and recovery revalidation.
    val target = GeminiExecutionTarget(
        "gemini", "test-key", store,
        baseModels = listOf(testGeminiModel),
        catalogIdentity = Any(),
    )
    return GeminiLlmProvider(
        agentId = agentId,
        toolSpecs = emptyList(),
        authority = authority,
        resolveTarget = { id -> target.takeIf { it.providerId == id } },
    )
}

internal fun testCompactionPoint(
    artifact: CompactionPoint.Artifact? = null,
    retainedItems: List<CompactionRetainedItem> = emptyList(),
    active: List<AgentCommit> = emptyList(),
    windowState: CompactionWindowState = CompactionWindowState(v = 1),
): CompactionPoint = CompactionPoint(
    retainedItems = retainedItems,
    artifact = artifact,
    active = active,
    windowState = windowState,
)

internal fun testOpenAiClient(
    onCreateResponse: suspend (
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit,
        beforeSend: (suspend () -> Unit)?,
    ) -> Flow<ResponsesStreamEvent> = { _, _ -> error("Unexpected createResponse") },
    onRemoteCompaction: suspend (
        request: ResponsesApiRequest,
        target: ProviderTarget,
        purpose: RemoteCompactionPurpose,
        beforeSend: (suspend () -> Unit)?,
    ) -> RemoteCompactionV2Response = { _, _, _, _ -> error("Unexpected createRemoteCompactionV2Response") },
    onOpenTurnSession: () -> OpenAiResponsesTurnSession? = { null },
): OpenAiClient = object : OpenAiClient {
    override suspend fun fetchModelCatalog(target: ProviderTarget): OpenAiModelCatalogFetchResult = error("Unused")
    override suspend fun getCodexAccountUsage(target: ProviderTarget): OpenAiResponseResult<CodexAccountUsageResponse> = error("Unused")
    override suspend fun listCodexRateLimitResetCredits(target: ProviderTarget): OpenAiResponseResult<CodexRateLimitResetCreditsResponse> = error("Unused")
    override suspend fun consumeCodexRateLimitResetCredit(
        request: CodexRateLimitResetConsumeRequest,
        target: ProviderTarget,
    ): OpenAiResponseResult<CodexRateLimitResetConsumeResponse> = error("Unused")
    override suspend fun getCodexTokenUsageProfile(target: ProviderTarget): OpenAiResponseResult<CodexTokenUsageProfile> = error("Unused")
    override suspend fun createResponse(
        model: OpenAiModelId,
        input: List<ResponseItem>,
        instructions: String,
        store: Boolean,
        previousResponseId: String?,
        tools: List<ToolSpec>,
        toolChoice: ToolChoice,
        parallelToolCalls: Boolean,
        reasoning: Reasoning,
        include: Set<ResponseInclude>,
        serviceTier: ServiceTier?,
        promptCacheKey: String?,
        text: TextControls,
        installationId: String?,
        sessionId: String?,
        threadId: String?,
        turnId: String?,
        windowId: String?,
        threadSource: String?,
        turnTrigger: String?,
        turnState: String?,
        onResponseHeaders: suspend (OpenAiResponseHeaders) -> Unit,
        target: ProviderTarget,
        beforeSend: (suspend () -> Unit)?,
    ): Flow<ResponsesStreamEvent> = onCreateResponse(onResponseHeaders, beforeSend)
    override suspend fun createRemoteCompactionV2Response(
        request: ResponsesApiRequest,
        target: ProviderTarget,
        purpose: RemoteCompactionPurpose,
        beforeSend: (suspend () -> Unit)?,
    ): RemoteCompactionV2Response = onRemoteCompaction(request, target, purpose, beforeSend)
    override suspend fun generateImage(request: ImageGenerationRequest, target: ProviderTarget): OpenAiResponseResult<ImageResponse> = error("Unused")
    override suspend fun editImage(request: ImageEditRequest, target: ProviderTarget): OpenAiResponseResult<ImageResponse> = error("Unused")
    override suspend fun search(request: SearchRequest, target: ProviderTarget): OpenAiResponseResult<SearchResponse> = error("Unused")
    override fun openResponsesTurnSession(): OpenAiResponsesTurnSession? = onOpenTurnSession()
}

internal class TestTurnOwner(
    val storage: MutableKodexAgentStorage,
    val clock: Clock = Clock.System,
) {
    @Volatile
    private var owner: MainTrackFrontier? = null

    suspend fun acquire(): MainTrackFrontier = storage.beginTurn().second.also { owner = it }

    suspend fun currentFrontier(): MainTrackFrontier = storage.currentMainTrackFrontier()

    suspend fun requireActiveTurn() {
        currentCoroutineContext().ensureActive()
        val bound = checkNotNull(owner) { "No active turn bound" }
        val actual = currentFrontier()
        check(actual.revertClock == bound.revertClock && actual.turnClock == bound.turnClock) {
            "Turn ownership changed: expected=$bound, actual=$actual"
        }
    }

    suspend fun commit(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        replayThrough: Long? = null,
        expectedPending: List<PendingRecord>? = null,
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

    suspend fun commitModelResponse(
        expected: MainTrackFrontier,
        commits: List<AgentCommit>,
        pendingDrafts: List<PendingToolDraft>? = null,
        replayThrough: Long? = null,
    ): Long {
        requireActiveTurn()
        return storage.commitIfAt(
            expected.revertClock, expected.turnClock, expected.mainTrackIndex, commits, clock.now(), replayThrough,
            pendingDrafts = pendingDrafts,
        )
    }

    suspend fun append(
        commits: List<AgentCommit>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)? = null,
        pendingDrafts: List<PendingToolDraft>? = null,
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

    suspend fun modelInput(
        settings: KodexAgentSettings? = null,
        windowTypes: Set<CommitType> = CommitType.entries.toSet() - CommitType.CompactionPoint,
        prefix: AgentContextPrefixSource = testPrefix(),
        workspacePrefix: AgentContextPrefixSource = prefix,
        acpCursor: AcpSessionCursor? = null,
    ): ModelInput = testModelInput(storage, settings, windowTypes, prefix, workspacePrefix, acpCursor)
}

internal suspend fun testModelInput(
    storage: MutableKodexAgentStorage,
    settings: KodexAgentSettings? = null,
    windowTypes: Set<CommitType> = CommitType.entries.toSet() - CommitType.CompactionPoint,
    prefix: AgentContextPrefixSource = testPrefix(),
    workspacePrefix: AgentContextPrefixSource = prefix,
    acpCursor: AcpSessionCursor? = null,
): ModelInput {
    val boundary = storage.executionBoundary()
    val head = boundary.head
    val effectiveSettings = settings ?: storage.getSettingsAt(boundary.through.headIndex)
    val window = storage.modelWindowAt(boundary.through, windowTypes, throughPartIndex = head?.partIndex ?: Int.MAX_VALUE)
    val cursor = acpCursor ?: if (effectiveSettings.runner is AgentRunnerSettings.Acp) {
        storage.readAcpCursor(boundary)
    } else null
    return ModelInput(
        boundary = boundary,
        settings = effectiveSettings,
        window = window,
        prefix = prefix,
        workspacePrefix = workspacePrefix,
        acpCursor = cursor,
    )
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
    runner: AgentRunnerSettings.Responses = AgentRunnerSettings.Responses(
        Recorded.Current(LlmConfig.Codex("test-provider", model, ReasoningEffort.Medium)),
    ),
): KodexAgentSettings = KodexAgentSettings(cwd = cwd, name = name, runner = runner)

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
