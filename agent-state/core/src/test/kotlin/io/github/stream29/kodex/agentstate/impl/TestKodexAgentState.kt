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
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlin.time.Clock

internal suspend fun testResponsesExecution(
    client: OpenAiClient,
    storage: MutableKodexAgentStorage,
    clock: Clock = Clock.System,
    providerResolver: (suspend (String) -> ProviderExecutionTarget?)? = null,
    toolSpecs: List<ToolSpec> = visibleToolSpecs(),
    contextBudgetTokens: (AgentProviderConfig.Responses) -> Long? = { null },
): TestResponsesExecution {
    val host = TestProviderHost(storage, clock).also { it.acquire() }
    val provider = ResponsesLlmProvider(client, toolSpecs, providerResolver, contextBudgetTokens = contextBudgetTokens, clock = clock)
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
    ): RequestFinish = provider.requestLlm(host, turn ?: ProviderTurn(emptyList(), host.currentFrontier().mainTrackIndex), prefix)
}

internal class TestProviderHost(
    override val storage: MutableKodexAgentStorage,
    private val clock: Clock = Clock.System,
) : ProviderHost {
    private lateinit var owner: MainTrackFrontier
    val leadingSteer = MutableStateFlow(false)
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

    override fun observeLeadingSteer() = leadingSteer.filter { it }.map { Unit }
    override suspend fun hasValidLeadingSteer() = leadingSteer.value

    override suspend fun <T> withStreamingOutput(
        expected: MainTrackFrontier, block: suspend ProviderStreamSink.() -> T,
    ): T {
        requireActiveTurn()
        check(currentFrontier() == expected)
        val events = mutableListOf<AgentStreamEvent>()
        streams += events
        return ProviderStreamSink { events += it }.block()
    }

    override suspend fun commit(expected: MainTrackFrontier, commits: List<AgentCommit>): Int {
        requireActiveTurn()
        return storage.commitIfAt(expected.revertClock, expected.turnClock, expected.mainTrackIndex, commits, clock.now())
    }

    override suspend fun settlePending(pending: PendingRecord, completed: AgentCommit.CompletedTool?): Int {
        requireActiveTurn()
        return storage.settlePendingIfAt(owner.revertClock, owner.turnClock, pending, completed, clock.now())
    }

    override suspend fun createAskUser(questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode) =
        storage.createAskUser(questions, clock.now(), deliveryMode, owner.revertClock)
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
