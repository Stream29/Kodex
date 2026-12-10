package io.github.stream29.kodex.app.test

import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.app.session.contract.*
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.rpc.*
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.test.mockOpenAiClient
import io.github.stream29.kodex.rpc.client.RestoringRpcClient
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.server.*
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.io.files.Path
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

/** Complete real backend, JSON transport and frontend views, with only external APIs mocked. */
public class RpcFrontendFixture internal constructor(
    override val coroutineContext: kotlin.coroutines.CoroutineContext,
    public val root: Path,
    public val services: RpcServices,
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
        val session = sessions.open(services.global.spawnSession(SessionSpawnRequest(cwd = AgentCwd(io.github.stream29.kodex.agentsession.test.TestDaemonId, root.toString()))).let { (it as SessionSpawnResult.Created).rootAgentId })
        session.rename(name)
        session.settings.first { it.name == name }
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
        cwd = AgentCwd(io.github.stream29.kodex.agentsession.test.TestDaemonId, cwd.toString()),
        name = name,
        runner = AgentRunnerSettings.Responses(AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))),
    )

/**
 * Runs the backend on Default. A renderer test may supply its single interaction dispatcher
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
            listModels { OpenAiResult.Success(ModelsResponse(listOf(ModelInfo(
                OpenAiModelId("test-model"), "Test Model", contextWindow = 100_000, maxContextWindow = 100_000,
            )))) }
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
                        sessionTitle = SessionTitleSettings(false),
                        newSession = it.newSession.copy(providerConfig = (it.newSession.providerConfig as AgentProviderSelection.Responses).copy(model = OpenAiModelId("test-model"))),
                    )
                },
                createClient = { client },
                createLoginClient = { TestLoginClient },
                additionalDaemons = additionalDaemons,
                seed = { repository -> seed(repository, resolvedRoot) },
            ) { backend ->
                withInMemoryRpc(backend::register) { raw ->
                    val services = RpcServices(RestoringRpcClient(raw))
                    // Normal completion of the connection block waits for its children.
                    // Retained drafts must be cancelled before that wait, just as the
                    // actual Application closes its frontend owner before RPC teardown.
                    val frontendJob = SupervisorJob(coroutineContext[Job])
                    val frontendScope = CoroutineScope(
                        coroutineContext + frontendJob +
                            (frontendDispatcher ?: Dispatchers.Default),
                    )
                    try {
                        val global = RpcGlobalSettings.open(services.global, frontendScope, 80)
                        try {
                            val models = global.models
                            val failures = MutableStateFlow<List<Throwable>>(emptyList())
                            val views = RpcSessionViews(
                                frontendScope,
                                services,
                                models,
                                reportUnhandledError = { error -> failures.update { it + error } },
                                environments = global.environments,
                                providerCatalogs = global.providerCatalogs,
                            )
                            val drafts = DefaultNewSessionViewModelFactory(views, views, global, frontendScope)
                            try {
                                ready.complete(RpcFrontendFixture(
                                    frontendScope.coroutineContext, resolvedRoot, services, views, global,
                                    views, drafts, models, failures, finish,
                                ))
                                finish.await()
                            } finally { withContext(NonCancellable) { views.shutdown() } }
                        } finally { withContext(NonCancellable) {
                            global.close()
                        } }
                    } finally { withContext(NonCancellable) {
                        frontendJob.cancelAndJoin()
                    } }
                }
            }
        } catch (error: Throwable) {
            ready.completeExceptionally(error)
            throw error
        } finally { withContext(NonCancellable) { deleteTestDirectory(root) } }
    }
    return try { ready.await().also { it.completion = job } }
    catch (error: Throwable) { job.cancel(); withContext(NonCancellable) { job.join() }; throw error }
}

public suspend fun withRpcFrontend(
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit = { testAnswer() },
    additionalDaemons: List<String> = emptyList(),
    block: suspend RpcFrontendFixture.() -> Unit,
): Unit = withContext(Dispatchers.Default) { withTimeout(45.seconds) {
    val fixture = startRpcFrontendFixture(this, response, additionalDaemons = additionalDaemons)
    try { fixture.block() } finally { fixture.closeAndJoin() }
} }

public suspend fun FlowCollector<ResponsesStreamEvent>.testAnswer() {
    emit(ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Message(
        id = ResponseItemId("answer"), role = MessageRole.Assistant,
        content = listOf(ContentItem.OutputText("test answer")),
    )))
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
    val settings = testSettings(name, cwd)
    val index = repository.create(settings.cwd, settings.runner.providerConfig)
    try {
        repository.open(index).runtime.modify { storage ->
            storage.initialize(settings)
            events.entries.sortedBy { it.key }.forEach { (at, event) ->
                while (storage.latestIndex() + 1 < at) {
                    storage.commit(UnstableSnapshot(emptyList()))
                }
                val committed = storage.commit(event)
                check(committed == at) { "Expected event to commit at $at, but committed at $committed." }
            }
        }
    } finally {
        repository.closeSession(index)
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
