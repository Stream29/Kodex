package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationViewModel
import io.github.stream29.kodex.app.application.contract.ApplicationTab
import io.github.stream29.kodex.app.application.contract.SubagentTabAncestry
import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupFocus
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupsViewModel
import io.github.stream29.kodex.app.test.InMemorySettingsPersistence
import io.github.stream29.kodex.app.test.deleteTestDirectory
import io.github.stream29.kodex.app.test.testAnswer
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.models.AgentStateSnapshot
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

internal suspend fun applicationFixture(
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit = { testAnswer() },
    onNotificationHook: suspend (NotificationHook, String) -> Unit = { _, _ -> },
    settingsPersistence: InMemorySettingsPersistence = InMemorySettingsPersistence(),
    block: suspend CoroutineScope.(KodexApplication, Path) -> Unit,
) = withContext(Dispatchers.Default) { withTimeout(45.seconds) {
    val home = Path(SystemTemporaryDirectory, "kodex-application-rpc-${Random.nextLong()}")
    try {
        SystemCoroutineFileSystem.createDirectories(home)
        UnifiedSettingsStore.open(settingsPersistence, defaultBackendSettings()).backendStore.update {
            it.copy(
                sessionTitle = it.sessionTitle.copy(providerId = null),
                newSession = it.newSession.copy(providerConfig = (it.newSession.providerConfig as AgentProviderSelection.Responses).copy(model = OpenAiModelId("test-model"))),
            )
        }
        withKodexApplication(
            home, home, applicationWidth = 120,
            createClient = { applicationClient(response) }, createLoginClient = { ApplicationLoginClient },
            onNotificationHook = onNotificationHook,
            settingsPersistence = settingsPersistence,
        ) { app -> block(app, home) }
    } finally { withContext(NonCancellable) { deleteTestDirectory(home) } }
} }

internal suspend fun <T> ApplicationViewModel.withMountedCatalog(
    block: suspend (SessionGroupsViewModel) -> T,
): T = coroutineScope {
    val catalog = checkNotNull(sessionCatalog)
    val observe = launch { catalog.observeGroups(flowOf<SessionGroupFocus?>(null)) { throw it } }
    try {
        catalog.state.first { it.groups != null }
        block(catalog)
    } finally {
        observe.cancelAndJoin()
    }
}

/** Real singleton submission; ordinary ownership tests start from an idle persisted Session. */
internal suspend fun ApplicationViewModel.submitTestSession(text: String = "fixture first message"): PersistedSessionViewModel {
    newSession.composer.update(text, text.length)
    val session = (submitNewSession(newSession.composer.state.value.revision) as ApplicationTab.BuiltInAgent)
        .tab as PersistedSessionViewModel
    val agent = checkNotNull(session.rootAgent.value)
    // The turn is initially inactive before asynchronous resume admission arrives.
    // Observe this fixture's answer first instead of racing that initial value.
    agent.state.first { it == AgentStateSnapshot.AssistantFinal }
    agent.turnState.first { it == TurnState.NotActive }
    return session
}

internal fun ApplicationTab.builtInSession(): PersistedSessionViewModel =
    (this as ApplicationTab.BuiltInAgent).tab as PersistedSessionViewModel

/** A child whose runtime Turn is controlled independently of its real root binding. */
internal class ApplicationFixtureChild(
    root: PersistedSessionViewModel,
    override val agentId: AgentId,
    override val parentAgentId: AgentId = root.rootAgentId,
) : AgentTabViewModel by root, SubagentTabAncestry {
    override val rootAgentId = root.rootAgentId
    override val parentName get() = parentNameFlow.value
    override val parentNameFlow = MutableStateFlow(root.name.value)
    override val name = MutableStateFlow("Fixture child")
    val turn = MutableStateFlow<TurnState>(TurnState.NotActive)
    override val agent = MutableStateFlow<AgentViewModel?>(object : AgentViewModel by checkNotNull(root.agent.value) {
        override val turnState = turn
    })
    fun startTurn() { turn.value = TurnState.Active(TurnLeaseId("fixture-child-turn")) }
}

internal fun applicationClient(
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit = { testAnswer() },
): OpenAiClient = mockOpenAiClient {
    fetchModelCatalog { OpenAiModelCatalogFetchResult.Success(ModelsResponse(listOf("test-model", "from-settings", "from-singleton").map { id ->
        ModelInfo(
            OpenAiModelId(id), id, contextWindow = 100_000, maxContextWindow = 100_000,
            defaultReasoningLevel = ReasoningEffort.Medium,
            supportedReasoningLevels = listOf(ReasoningEffort.Medium, ReasoningEffort.High, ReasoningEffort.Max)
                .map { ReasoningEffortPreset(it, it.wireName) },
            serviceTiers = listOf(ServiceTier.Fast, ServiceTier.Ultrafast).map { ModelServiceTier(it.requestValue, it.name, "") },
        )
    })) }
    createResponse { flow { response() } }
}

internal object ApplicationLoginClient : OpenAiLoginClient {
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = "https://login.example.invalid"
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> =
        error("No credentials are exchanged by these tests.")
    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> =
        error("No credentials are present in these isolated Homes.")
}
