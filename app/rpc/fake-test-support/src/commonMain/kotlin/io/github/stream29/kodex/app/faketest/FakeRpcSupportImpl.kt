@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.app.faketest

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentturn.contract.TurnError
import io.github.stream29.kodex.app.session.contract.NewSessionViewModel
import io.github.stream29.kodex.app.session.contract.NewSessionViewModelArguments
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModelRegistry
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.cli.app.FrontendApplicationBinding
import io.github.stream29.kodex.cli.app.FrontendApplicationServices
import io.github.stream29.kodex.cli.app.KodexApplication
import io.github.stream29.kodex.cli.app.httpFrontendServices
import io.github.stream29.kodex.cli.app.withFrontendApplication
import io.github.stream29.kodex.cli.newsession.DefaultNewSessionViewModelFactory
import io.github.stream29.kodex.cli.rpc.RpcGlobalSettings
import io.github.stream29.kodex.cli.rpc.RpcSessionViews
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.ModelInfo
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.rpc.client.http.BusinessHttpClient
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.client.http.httpStatelessAgentBusiness
import io.github.stream29.kodex.rpc.client.http.httpStatelessSessionBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessSessionBusiness
import io.github.stream29.kodex.rpc.inmemory.InMemoryBusinessHttpTransport
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.WorkspaceEntriesResult
import io.github.stream29.kodex.rpc.models.WorkspaceFileReadResult
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random

public actual fun fakeDefaultBackendSettings(model: OpenAiModelId): BackendSettings = BackendSettings(
    contextSources = AgentContextSourceSettings(),
    newSession = KodexNewSessionSettings(providerConfig = AgentProviderSelection.Responses(model = model)),
    sessionTitle = SessionTitleSettings(),
    mcpServers = emptyMap(),
)

public actual fun fakeTestSettings(name: String, cwd: String): KodexAgentSettings =
    KodexAgentSettings(
        cwd = AgentCwd(FakeDaemonId, cwd),
        name = name,
        runner = AgentRunnerSettings.Responses(
            AgentProviderConfig.Responses(providerId = "fixture-provider", model = OpenAiModelId("test-model")),
        ),
    )

public actual suspend fun FlowCollector<ResponsesStreamEvent>.fakeTestAnswer() {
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

public actual suspend fun fakeDeleteTestDirectory(path: Path) {
    val metadata = SystemFileSystem.metadataOrNull(path) ?: return
    if (metadata.isDirectory) SystemFileSystem.list(path).forEach { fakeDeleteTestDirectory(it) }
    SystemFileSystem.delete(path, mustExist = false)
}

public actual class FakeBackendServices internal constructor(
    scope: CoroutineScope,
    defaults: BackendSettings,
    models: List<ModelInfo>,
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit,
    search: suspend (SearchCommands) -> SearchResponse,
    home: Path,
) {
    internal val globals = FakeGlobalBackend(defaults, models, home)
    internal val kernel = FakeAgentBackend(
        scope, response, search, globals.backendSettings, globals.acpClientsFlow, globals.environmentsFlow,
        globals::validateDirectory,
    )
    private val protocolVersion = "9.8.7"
    private val routes = FakeBusinessRoutes(protocolVersion).also {
        globals.registerGlobalRoutes(it, kernel)
        kernel.registerAgentRoutes(it)
        it.unary(GlobalBusinessRoutes.startOAuthAttempt) { _, _ -> rejectFakeRoute(BusinessErrorCode.UNAVAILABLE) }
        it.unary(GlobalBusinessRoutes.getOAuthAttempt) { _, _ -> rejectFakeRoute(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE) }
        it.stream(GlobalBusinessRoutes.observeOAuthAttempt) { _, _ -> rejectFakeRoute(BusinessErrorCode.OAUTH_RESULT_UNAVAILABLE) }
        it.unary(GlobalBusinessRoutes.releasePendingOAuthAttempt) { _, _ -> }
        it.unary(GlobalBusinessRoutes.cancelOAuthAttempt) { _, _ -> }
    }

    public actual val client: BusinessHttpClient =
        businessHttpClient(protocolVersion, InMemoryBusinessHttpTransport(routes::respond))
    public actual val global: GlobalBusiness = httpGlobalBusiness(client, httpOAuthAttemptBusiness(client))
    public actual val agent: StatelessAgentBusiness = httpStatelessAgentBusiness(client)
    public actual val session: StatelessSessionBusiness = httpStatelessSessionBusiness(client)

    public actual fun upsertEnvironment(descriptor: EnvironmentDescriptor): Unit = globals.upsertEnvironment(descriptor)
    public actual fun seedWorkspaceEntries(environmentId: String, result: WorkspaceEntriesResult): Unit =
        globals.seedWorkspaceEntries(environmentId, result)
    public actual fun seedWorkspaceFile(environmentId: String, result: WorkspaceFileReadResult): Unit =
        globals.seedWorkspaceFile(environmentId, result)
    public actual suspend fun seedHistory(cwd: Path, name: String, events: Map<Int, IndexCommit>, environmentId: String): AgentId =
        kernel.seedHistory(cwd, name, events, environmentId)

    public actual suspend fun emitTurnError(agentId: AgentId, error: TurnError): Unit = kernel.emitTurnError(agentId, error)
    public actual suspend fun setAcpConfigOptions(agentId: AgentId, options: List<AcpConfigOption>): Unit =
        kernel.setAcpConfigOptions(agentId, options)

    internal suspend fun shutdown(): Unit = kernel.shutdown()
}

public actual suspend fun <R> withFakeBackendServices(
    home: Path,
    defaults: BackendSettings,
    models: List<ModelInfo>,
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit,
    search: suspend (SearchCommands) -> SearchResponse,
    seed: suspend CoroutineScope.(FakeBackendServices) -> Unit,
    block: suspend CoroutineScope.(FakeBackendServices) -> R,
): R = coroutineScope {
    val backendJob = SupervisorJob(coroutineContext[Job])
    val backend = FakeBackendServices(CoroutineScope(coroutineContext + backendJob), defaults, models, response, search, home)
    try {
        seed(backend)
        block(backend)
    } finally {
        withContext(NonCancellable) {
            try {
                backend.shutdown()
            } finally {
                backendJob.cancelAndJoin()
            }
        }
    }
}

public actual class FakeRpcFrontendFixture internal constructor(
    actual override val coroutineContext: CoroutineContext,
    public actual val root: Path,
    public actual val backend: FakeBackendServices,
    public actual val client: BusinessHttpClient,
    public actual val globalBusiness: GlobalBusiness,
    public actual val views: RpcSessionViews,
    public actual val global: RpcGlobalSettings,
    public actual val drafts: DefaultNewSessionViewModelFactory,
    public actual val failures: StateFlow<List<Throwable>>,
    private val finish: CompletableDeferred<Unit>,
) : CoroutineScope {
    public actual val agentBusiness: StatelessAgentBusiness = httpStatelessAgentBusiness(client)
    public actual val sessionBusiness: StatelessSessionBusiness = httpStatelessSessionBusiness(client)
    public actual val sessions: PersistedSessionViewModelRegistry get() = views
    public actual val models: StateFlow<List<ModelInfo>> get() = global.models

    internal lateinit var completion: Deferred<Unit>

    public actual suspend fun create(name: String): PersistedSessionViewModel {
        val request = SessionSpawnRequest(cwd = AgentCwd(FakeDaemonId, root.toString()))
        val id = when (val result = sessionBusiness.spawnSession(request)) {
            is SessionSpawnResult.Created -> result.rootAgentId
            is SessionSpawnResult.Rejected -> error("Could not create fixture session: ${result.reason}")
        }
        return sessions.open(id).also { session ->
            session.rename(name)
            session.name.first { it == name.trim() }
        }
    }

    public actual fun draft(): NewSessionViewModel = drafts.create(NewSessionViewModelArguments(root.toString()))

    public actual suspend fun closeAndJoin(): Unit = withContext(NonCancellable) {
        finish.complete(Unit)
        completion.await()
    }
}

public actual suspend fun startFakeRpcFrontendFixture(
    scope: CoroutineScope,
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit,
    seed: suspend CoroutineScope.(FakeBackendServices, Path) -> Unit,
    frontendDispatcher: CoroutineDispatcher?,
    decorate: (BusinessHttpClient) -> BusinessHttpClient,
): FakeRpcFrontendFixture {
    val ready = CompletableDeferred<FakeRpcFrontendFixture>()
    val finish = CompletableDeferred<Unit>()
    val job = scope.async(Dispatchers.Default) {
        val root = Path(SystemTemporaryDirectory, "kodex-fake-rpc-ui-test-${Random.nextLong()}")
        try {
            SystemFileSystem.createDirectories(root)
            val resolvedRoot = SystemFileSystem.resolve(root)
            withFakeBackendServices(
                home = resolvedRoot,
                response = response,
                seed = { backend -> seed(backend, resolvedRoot) },
            ) { backend ->
                val client = decorate(backend.client)
                val globalBusiness = httpGlobalBusiness(client, httpOAuthAttemptBusiness(client))
                val host = httpFrontendServices(client)
                val failures = MutableStateFlow<List<Throwable>>(emptyList())
                lateinit var fixture: FakeRpcFrontendFixture
                val services = FrontendApplicationServices { context ->
                    val binding = host.open(context)
                    // Expose the original fixture's settings probe without replacing the host's domain owner.
                    val global = RpcGlobalSettings.open(globalBusiness, context.scope, 80)
                    context.onClose { global.close() }
                    fixture = FakeRpcFrontendFixture(
                        context.scope.coroutineContext, resolvedRoot, backend, client, globalBusiness,
                        binding.sessions as RpcSessionViews, global, binding.newSession as DefaultNewSessionViewModelFactory,
                        failures, finish,
                    )
                    binding.recordFrontendReports(failures)
                }
                withContext(frontendDispatcher ?: Dispatchers.Default) {
                    withFrontendApplication(services, resolvedRoot.toString(), 80) {
                        ready.complete(fixture)
                        finish.await()
                    }
                }
            }
        } catch (error: Throwable) {
            ready.completeExceptionally(error)
            throw error
        } finally {
            withContext(NonCancellable) { fakeDeleteTestDirectory(root) }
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

private fun FrontendApplicationBinding.recordFrontendReports(
    failures: MutableStateFlow<List<Throwable>>,
): FrontendApplicationBinding = FrontendApplicationBinding(
    sessions, sessionGroups, newSession, settings, login, directoryPicker, newLineKey, sidebarSettings, recentEnvironment,
    reportFrontendError = { message ->
        failures.update { it + IllegalStateException(message ?: "Frontend operation failed") }
        reportFrontendError(message)
    },
    schedules = schedules,
    subagents = subagents,
    turnErrors = turnErrors,
)

public actual suspend fun <R> withFakeKodexApplication(
    home: Path,
    workingDirectory: String,
    applicationWidth: Int?,
    defaults: BackendSettings,
    response: suspend FlowCollector<ResponsesStreamEvent>.() -> Unit,
    decorate: (BusinessHttpClient) -> BusinessHttpClient,
    render: suspend CoroutineScope.(KodexApplication) -> R,
): R {
    SystemFileSystem.createDirectories(home)
    val resolvedHome = SystemFileSystem.resolve(home)
    val cwd = SystemFileSystem.resolve(Path(workingDirectory)).toString()
    return withFakeBackendServices(home = resolvedHome, defaults = defaults, response = response) { backend ->
        withFrontendApplication(httpFrontendServices(decorate(backend.client)), cwd, applicationWidth, render = render)
    }
}
