package io.github.stream29.kodex.app.test

import io.github.stream29.kodex.openai.client.contract.OpenAiModelCatalogFetchResult
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.cli.app.FrontendApplicationServices
import io.github.stream29.kodex.cli.app.httpFrontendServices
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.rpc.RpcSessionViews
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.ModelServiceTier
import io.github.stream29.kodex.openai.ServiceTier
import io.github.stream29.kodex.openai.ReasoningEffortPreset
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ModelsResponse
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiLoginAuthorization
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokenRefresh
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpAgentPreview
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.httpStatelessAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentBusiness
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

/** Typed HTTP business clients wired to the in-memory stateless backend. */
public class FixtureBusinessServices(
    override val global: GlobalBusiness,
    public val runtime: AgentBusiness,
    public val stateless: StatelessAgentBusiness,
    public val httpClient: BusinessHttpClient,
) : FrontendBusiness {
    override val agent: AgentBusiness get() = runtime
}

/** Complete real stateless backend, JSON/SSE in-memory HTTP transport and frontend views, with only external APIs mocked. */
public class RpcFrontendFixture internal constructor(
    override val coroutineContext: kotlin.coroutines.CoroutineContext,
    public val root: Path,
    public val services: FixtureBusinessServices,
    public val views: RpcSessionViews,
    public val global: RpcGlobalSettings,
    public val sessions: PersistedSessionViewModelRegistry,
    public val drafts: DefaultNewSessionViewModelFactory,
    public val models: StateFlow<List<ModelInfo>>,
    public val failures: StateFlow<List<Throwable>>,
    private val finish: CompletableDeferred<Unit>,
) : CoroutineScope {
    internal lateinit var completion: Deferred<Unit>

    public suspend fun create(name: String = "Test Session"): PersistedSessionViewModel {
        val spawned = services.global.spawnSession(
            SessionSpawnRequest(cwd = AgentCwd(TestDaemonId, root.toString())),
        ) as SessionSpawnResult.Created
        val session = sessions.open(spawned.rootAgentId)
        session.rename(name)
        session.name.first { it == name.trim() }
        return session
    }

    public fun draft(): NewSessionViewModel =
        drafts.create(NewSessionViewModelArguments(root.toString()))

    public suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        finish.complete(Unit)
        completion.await()
    }
}

public fun testSettings(name: String = "", cwd: Path = Path(".")): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd(TestDaemonId, cwd.toString()),
        name = name,
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))),
    )

/**
 * Runs the stateless backend on Default. A renderer test may supply its single interaction dispatcher
 * for frontend views, so Compose state/commands and drawing do not execute concurrently.
 * Null preserves the existing backend-context frontend used by non-renderer fixtures.
 * The fixture owns all frontend jobs until [RpcFrontendFixture.closeAndJoin].
 */
public suspend fun startRpcFrontendFixture(
    scope: CoroutineScope,
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit = { testAnswer() },
    seed: suspend CoroutineScope.(KodexSessionRepository, Path) -> Unit = { _, _ -> },
    frontendDispatcher: CoroutineDispatcher? = null,
    additionalDaemons: List<String> = emptyList(),
): RpcFrontendFixture {
    val ready = CompletableDeferred<RpcFrontendFixture>()
    val finish = CompletableDeferred<Unit>()
    val job = scope.async(Dispatchers.Default) {
        val root = Path(SystemTemporaryDirectory, "kodex-rpc-ui-test-${Random.nextLong()}")
        val client = mockOpenAiClient {
            fetchModelCatalog {
                OpenAiModelCatalogFetchResult.Success(
                    ModelsResponse(
                        listOf("test-model", "from-settings", "selected", "shared-model").map { id ->
                            ModelInfo(
                                OpenAiModelId(id), if (id == "test-model") "Test Model" else id,
                                contextWindow = 100_000, maxContextWindow = 100_000,
                                defaultReasoningLevel = ReasoningEffort.Medium,
                                supportedReasoningLevels = listOf(ReasoningEffort.Medium, ReasoningEffort.High, ReasoningEffort.Max)
                                    .map { ReasoningEffortPreset(it, it.wireName) },
                                serviceTiers = listOf(ServiceTier.Fast, ServiceTier.Ultrafast).map { ModelServiceTier(it.requestValue, it.name, "") },
                            )
                        },
                    ),
                )
            }
            createResponse { flow { response() } }
        }
        try {
            SystemCoroutineFileSystem.createDirectories(root)
            val resolvedRoot = SystemCoroutineFileSystem.resolve(root)
            withInMemoryBackendServices(
                home = resolvedRoot,
                codexHome = Path(resolvedRoot, "codex"),
                agentsHome = Path(resolvedRoot, "agents"),
                defaults = defaultBackendSettings().let {
                    it.copy(
                        sessionTitle = SessionTitleSettings(),
                        newSession = it.newSession.copy(
                            providerConfig = (it.newSession.providerConfig as AgentProviderSelection.Responses)
                                .copy(model = OpenAiModelId("test-model")),
                        ),
                    )
                },
                createClient = { client },
                createLoginClient = { TestLoginClient },
                additionalDaemons = additionalDaemons,
                seed = { repository -> seed(repository, resolvedRoot) },
            ) { backend ->
                val httpClient = businessHttpClient("9.8.7", inMemoryBackendBusinessTransport(backend))
                val oauth = httpOAuthAttemptBusiness(httpClient)
                val globalBusiness = httpGlobalBusiness(httpClient, oauth)
                val agentBusiness = httpAgentBusiness(httpClient, httpAgentPreview(httpClient))
                val statelessBusiness = httpStatelessAgentBusiness(httpClient)
                val services = FixtureBusinessServices(globalBusiness, agentBusiness, statelessBusiness, httpClient)
                val failures = MutableStateFlow<List<Throwable>>(emptyList())
                val dispatcher = frontendDispatcher ?: Dispatchers.Default
                var capturedViews: RpcSessionViews? = null
                val baseServices = httpFrontendServices(httpClient)
                val capturingServices = FrontendApplicationServices { context ->
                    baseServices.open(context).also { binding ->
                        capturedViews = binding.sessions as RpcSessionViews
                    }
                }
                withContext(dispatcher) {
                    withFrontendApplication(
                        services = capturingServices,
                        workingDirectory = resolvedRoot.toString(),
                        applicationWidth = 80,
                    ) { _ ->
                        val views = checkNotNull(capturedViews)
                        val frontendJob = SupervisorJob(coroutineContext[Job])
                        val frontendScope = CoroutineScope(coroutineContext + frontendJob + dispatcher)
                        try {
                            val global = RpcGlobalSettings.open(services.global, frontendScope, 80)
                            try {
                                val models = global.models
                                val drafts = DefaultNewSessionViewModelFactory(views, views, global, frontendScope)
                                try {
                                    ready.complete(
                                        RpcFrontendFixture(
                                            frontendScope.coroutineContext,
                                            resolvedRoot,
                                            services,
                                            views,
                                            global,
                                            views,
                                            drafts,
                                            models,
                                            failures,
                                            finish,
                                        ),
                                    )
                                    finish.await()
                                } finally {
                                    withContext(NonCancellable) { views.shutdown() }
                                }
                            } finally {
                                withContext(NonCancellable) { global.close() }
                            }
                        } finally {
                            withContext(NonCancellable) { frontendJob.cancelAndJoin() }
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            ready.completeExceptionally(error)
            throw error
        } finally {
            withContext(NonCancellable) { deleteTestDirectory(root) }
        }
    }
    return try {
        ready.await().also { it.completion = job }
    } catch (error: Throwable) {
        job.cancel()
        withContext(NonCancellable) { job.join() }
        throw error
    }
}

public suspend fun withRpcFrontend(
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit = { testAnswer() },
    additionalDaemons: List<String> = emptyList(),
    block: suspend RpcFrontendFixture.() -> Unit,
): Unit = withContext(Dispatchers.Default) {
    withTimeout(45.seconds) {
        val fixture = startRpcFrontendFixture(this, response, additionalDaemons = additionalDaemons)
        try {
            fixture.block()
        } finally {
            fixture.closeAndJoin()
        }
    }
}

public suspend fun FlowCollector<ResponsesStreamEvent>.testAnswer() {
    emit(
        ResponsesStreamEvent.OutputItemDone(
            0,
            ResponseItem.Message(
                id = ResponseItemId("answer"),
                role = MessageRole.Assistant,
                content = listOf(ContentItem.OutputText("test answer")),
            ),
        ),
    )
    emit(ResponsesStreamEvent.Completed(Response(id = "response", endTurn = true)))
}

public suspend fun deleteTestDirectory(path: Path) {
    val metadata = SystemCoroutineFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) SystemCoroutineFileSystem.list(path).forEach { deleteTestDirectory(it) }
    SystemCoroutineFileSystem.delete(path)
}

/** Seeds a session directly into [repository] before the frontend opens it. */
public suspend fun seedTestHistory(
    repository: KodexSessionRepository,
    cwd: Path,
    name: String,
    events: Map<Int, IndexCommit>,
): AgentId {
    val settings = testSettings("", cwd)
    val index = repository.create(settings.cwd, settings.runner.providerConfig)
    val storage = checkNotNull(repository.getAgentStorage(index) as? MutableKodexAgentStorage) {
        "Seeded agent $index storage is not mutable."
    }
    storage.initialize(settings)
    if (name.isNotBlank()) repository.renameSession(index, name)
    events.entries.sortedBy { it.key }.forEach { (at, event) ->
        while (storage.latestIndex() + 1 < at) {
            val frontier = storage.currentMainTrackFrontier()
            storage.commitIfAt(
                frontier.revertClock,
                frontier.turnClock,
                frontier.mainTrackIndex,
                listOf(UnstableSnapshot(emptyList())),
            )
        }
        val frontier = storage.currentMainTrackFrontier()
        val committed = storage.commitIfAt(
            frontier.revertClock,
            frontier.turnClock,
            frontier.mainTrackIndex,
            listOf(event),
        )
        check(committed == at) { "Expected event to commit at $at, but committed at $committed." }
    }
    return index
}

private object TestLoginClient : OpenAiLoginClient {
    override fun authorizationUrl(request: OpenAiLoginAuthorization): String = "https://login.example.invalid"
    override suspend fun exchangeAuthorizationCode(
        request: OpenAiAuthorizationCodeExchange,
    ): OpenAiLoginResult<OpenAiSubscriptionTokens> =
        error("This fixture does not exchange credentials.")

    override suspend fun refreshSubscriptionTokens(
        refreshToken: String,
    ): OpenAiLoginResult<OpenAiSubscriptionTokenRefresh> =
        error("This fixture has no credentials.")
}
