@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.auth.AgentInvocationVerifier
import io.github.stream29.kodex.cli.sessiontitle.BackendSessionTitleService
import io.github.stream29.kodex.cli.sessiontitle.OpenAiSessionTitleGenerator
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsPersistence
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.eventbus.contract.AgentControlSubmission
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpOAuthTokenRefresher
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpSettings
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.impl.DefaultMcpOAuthClient
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as Client
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.provider.DefaultChatGptAccountBaseUrl
import io.github.stream29.kodex.provider.DefaultChatGptBaseUrl
import io.github.stream29.kodex.provider.GlobalProviderTools
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.ProviderOAuth
import io.github.stream29.kodex.provider.ProviderStore
import io.github.stream29.kodex.provider.ToolRoutingConfigPort
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import kotlin.time.Clock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** Transport composition and durable environment admission supplied by the hosting backend. */
public class BackendMcpRuntime(
    public val createService: CoroutineScope.(
        StateFlow<McpSettings>, McpConfigurationStore, McpOAuthTokenRefresher,
    ) -> McpService,
    public val isStdioEnvironmentAvailable: suspend (String) -> Boolean,
)

/**
 * Owns a complete stateless backend service graph backed by a caller-supplied
 * [BackendPersistence] implementation.
 */
public suspend fun <R> withBackendServicesWithPersistence(
    settingsPersistence: UnifiedSettingsPersistence,
    defaults: BackendSettings = defaultBackendSettings(),
    createLoginClient: () -> LoginClient = { OpenAiLoginClient() },
    createClient: () -> Client = { OpenAiClient() },
    checkAdmission: () -> Unit = {},
    clock: Clock = Clock.System,
    turnStore: TurnStore? = null,
    mcpRuntime: BackendMcpRuntime? = null,
    providerRepository: ProviderStore,
    executeFrontendErrorHook: (suspend (NotificationHook, String) -> Unit)? = null,
    streamingContentReader: StreamingContentReader? = null,
    invocationVerifier: AgentInvocationVerifier? = null,
    acpBridgeRegistry: AcpBridgeRegistry? = null,
    defaultChatGptBaseUrl: String = DefaultChatGptBaseUrl,
    defaultChatGptAccountBaseUrl: String = DefaultChatGptAccountBaseUrl,
    createPersistence: suspend (
        owner: CoroutineScope,
        dependencies: KodexAgentDependencies,
        checkAdmission: () -> Unit,
    ) -> BackendPersistence,
    block: suspend CoroutineScope.(BackendServices) -> R,
): R = withBackendServicesCore(
    defaults = defaults,
    createLoginClient = createLoginClient,
    createClient = createClient,
    createTitleGenerator = null,
    checkAdmission = checkAdmission,
    clock = clock,
    turnStore = turnStore,
    mcpRuntime = mcpRuntime,
    providerRepository = providerRepository,
    executeFrontendErrorHook = executeFrontendErrorHook,
    settingsPersistence = settingsPersistence,
    streamingContentReader = streamingContentReader,
    invocationVerifier = invocationVerifier,
    acpBridgeRegistry = acpBridgeRegistry,
    defaultChatGptBaseUrl = defaultChatGptBaseUrl,
    defaultChatGptAccountBaseUrl = defaultChatGptAccountBaseUrl,
    createPersistence = createPersistence,
    block = block,
)

internal suspend fun <R> withBackendServicesCore(
    settingsPersistence: UnifiedSettingsPersistence,
    defaults: BackendSettings = defaultBackendSettings(),
    createLoginClient: () -> LoginClient = { OpenAiLoginClient() },
    createClient: () -> Client = { OpenAiClient() },
    createTitleGenerator: ((Client, ProviderManager) -> SessionTitleGenerator)? = null,
    checkAdmission: () -> Unit = {},
    clock: Clock = Clock.System,
    turnStore: TurnStore? = null,
    mcpRuntime: BackendMcpRuntime? = null,
    providerRepository: ProviderStore,
    executeFrontendErrorHook: (suspend (NotificationHook, String) -> Unit)? = null,
    streamingContentReader: StreamingContentReader? = null,
    invocationVerifier: AgentInvocationVerifier? = null,
    acpBridgeRegistry: AcpBridgeRegistry? = null,
    defaultChatGptBaseUrl: String = DefaultChatGptBaseUrl,
    defaultChatGptAccountBaseUrl: String = DefaultChatGptAccountBaseUrl,
    createPersistence: suspend (
        owner: CoroutineScope,
        dependencies: KodexAgentDependencies,
        checkAdmission: () -> Unit,
    ) -> BackendPersistence,
    block: suspend CoroutineScope.(BackendServices) -> R,
): R = coroutineScope {
    val owner = supervisorChildScope()
    var login: LoginClient? = null
    var providers: ProviderManager? = null
    var client: Client? = null
    var failure: Throwable? = null
    try {
        val unified = UnifiedSettingsStore.open(settingsPersistence, defaults)
        val store = unified.backendStore
        val loginClient = createLoginClient().also { login = it }
        val api = createClient().also { client = it }
        val providerStore = ProviderManager(
            owner = owner,
            repository = providerRepository,
            settingsStore = object : ToolRoutingConfigPort {
                override val settings = store.settings
                override suspend fun update(transform: (BackendSettings) -> BackendSettings): BackendSettings =
                    store.update(transform)
            },
            loginClient = loginClient,
            openAiClient = api,
            defaultChatGptBaseUrl = defaultChatGptBaseUrl,
            defaultChatGptAccountBaseUrl = defaultChatGptAccountBaseUrl,
            clock = clock,
        ).also {
            providers = it
            it.start()
        }
        val mcpOAuth = owner.DefaultMcpOAuthClient()
        withBackendGlobalState(
            unified = unified,
            modelCatalog = providerStore.catalog.asDefaultModelCatalogStore(),
            tokenRefresher = mcpOAuth,
            loginPreparer = mcpOAuth,
            mcpRuntime = mcpRuntime,
        ) { global ->
            val oauth = ProviderOAuth(providerStore, loginClient)
            val mcpLogin = McpLogin(global.mcpManager, mcpOAuth)
            owner.launch(start = CoroutineStart.UNDISPATCHED) {
                var previousMcp = store.settings.value.mcpServers
                store.settings.collect { next ->
                    val currentMcp = next.mcpServers
                    for ((name, oldConfig) in previousMcp) {
                        val oldHttp = oldConfig as? McpServerConfiguration.StreamableHttp ?: continue
                        if (oldHttp.oauth == null) continue
                        val newHttp = currentMcp[name] as? McpServerConfiguration.StreamableHttp
                        if (newHttp == null || newHttp.oauth == null || newHttp.url != oldHttp.url) {
                            oauth.attempts?.cancelTarget(OAuthTarget.Mcp(name))
                        }
                    }
                    previousMcp = currentMcp
                }
            }
            val effects = BackendFrontendEffectsImpl(oauth, mcpLogin) { message ->
                val executor = executeFrontendErrorHook ?: return@BackendFrontendEffectsImpl
                val selected = unified.current.frontend.hooks.filter { NotificationHookType.StopUnhandledError in it.types }
                if (selected.isEmpty()) return@BackendFrontendEffectsImpl
                val payloadJson = buildJsonObject {
                    put("type", JsonPrimitive("unhandled_error"))
                    put("message", message?.let(::JsonPrimitive) ?: JsonNull)
                }.toString()
                for (hook in selected) {
                    try {
                        executor(hook, payloadJson)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Throwable) {
                        BackendLogger.warn(failure) {
                            "Frontend error hook '${hook.name}' failed for env='${hook.environmentId}'."
                        }
                    }
                }
            }
            val dependencies = KodexAgentDependencies(
                client = api,
                modelCatalog = global.modelCatalog,
                contextSettings = global.contextSettings,
                clock = clock,
                turnStore = turnStore,
                providerResolver = { providerId -> providerStore.execution.resolveLlmExecutionTarget(providerId) },
                geminiProviderResolver = providerStore.execution::resolveGeminiExecutionTarget,
                resolveResponses = providerStore.execution::resolveResponses,
                modelResolver = { providerId, model -> providerStore.execution.resolveModel(providerId, model) },
            )
            var persistence: BackendPersistence? = null
            var operationFailure: Throwable? = null
            try {
                val activePersistence = createPersistence(owner, dependencies, checkAdmission)
                    .also { persistence = it }
                val resolvedTurnStore = turnStore ?: activePersistence.sessionRepository.turnStore
                val resolvedStreaming = streamingContentReader ?: activePersistence.streamingContentReader
                val resolvedInvocations = invocationVerifier ?: activePersistence.invocationVerifier
                val resolvedAcp = acpBridgeRegistry ?: activePersistence.acpBridgeRegistry
                val notificationBus = MutableSharedFlow<Notification>(
                    replay = 0,
                    extraBufferCapacity = 64,
                    onBufferOverflow = BufferOverflow.DROP_OLDEST,
                )
                val controls = AgentControlSubmission(
                    agents = activePersistence.sessionRepository,
                    store = resolvedTurnStore,
                    checkAdmission = activePersistence::ensureAdmission,
                )
                val titleGenerator = createTitleGenerator?.invoke(api, providerStore)
                    ?: OpenAiSessionTitleGenerator(api, targetResolver = providerStore.execution::resolveSessionTitleTarget)
                val creation = AgentCreationResolver(
                    defaults = { store.settings.value.newSession },
                    resolveCatalog = providerStore.execution::resolveCreationCatalog,
                    acpService = activePersistence.acpClientConfigService,
                    environments = activePersistence::getEnvironments,
                    validateDirectory = { id, query ->
                        activePersistence.ensureAdmission()
                        EnvironmentFileSystem.validateDirectory(activePersistence.environmentChannel, id, query)
                    },
                )
                val management = BackendSessionManagement(
                    repository = activePersistence.sessionRepository,
                    invocations = resolvedInvocations,
                    creation = creation,
                    modelsForProvider = providerStore.execution::modelsForProvider,
                    catalogChanges = activePersistence.unifiedSessionCatalogNonce,
                    checkAdmission = activePersistence::ensureAdmission,
                )
                val subagents = BackendSubagentSpawner(
                    repository = activePersistence.sessionRepository,
                    invocations = resolvedInvocations,
                    creation = creation,
                    models = providerStore.execution::modelsForProvider,
                    checkAdmission = activePersistence::ensureAdmission,
                )
                val sessionTitles = BackendSessionTitleService(
                    backgroundScope = owner,
                    readStorage = activePersistence.sessionRepository::getAgentStorage,
                    isRootAgent = management::isRootAgent,
                    getSessionName = activePersistence.sessionRepository::getSessionName,
                    readControls = resolvedTurnStore::listControlsWithVersion,
                    compareAndSetDefaultSessionName = activePersistence.sessionRepository::compareAndSetDefaultSessionName,
                    settings = { store.settings.value.sessionTitle },
                    generator = titleGenerator,
                )
                val agentService = BackendAgentService(
                    sessions = activePersistence.sessionRepository,
                    environments = activePersistence::getEnvironments,
                    turnStore = resolvedTurnStore,
                    controls = controls,
                    streaming = resolvedStreaming,
                    invocations = resolvedInvocations,
                    acp = resolvedAcp,
                    subagents = subagents,
                    checkAdmission = activePersistence::ensureAdmission,
                    onNotification = { notificationBus.tryEmit(it) },
                    sessionTitles = sessionTitles,
                    clock = clock,
                    client = api,
                    providerStore = providerStore,
                )
                activePersistence.startScheduleRunner(controls)
                val globalService = BackendGlobalService(
                    scope = owner,
                    settings = global,
                    account = providerStore,
                    effects = effects,
                    sessions = management,
                    turnErrors = controls.observeTurnErrors(),
                    persistence = activePersistence,
                    client = api,
                )
                val services = BackendServices(
                    global = globalService,
                    sessions = management,
                    agent = agentService,
                    sessionTitles = sessionTitles,
                    providerTools = globalService,
                    providerStore = providerStore,
                    controlSubmission = controls,
                    schedules = activePersistence.scheduleRepository,
                    settings = global,
                    notificationBus = notificationBus,
                    persistence = activePersistence,
                    oauth = oauth,
                    mcpLogin = mcpLogin,
                )
                coroutineScope {
                    val runnerMonitor = launch(start = CoroutineStart.UNDISPATCHED) {
                        throw activePersistence.runnerFailure.await()
                    }
                    try {
                        block(services)
                    } finally {
                        runnerMonitor.cancel()
                    }
                }
            } catch (error: Throwable) {
                operationFailure = error
                throw error
            } finally {
                closeBackendResources(
                    operationFailure,
                    { persistence?.closeAndDrain() },
                )
            }
        }
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        closeBackendResources(
            failure,
            { providers?.close() },
            { owner.cancelAndJoin() },
            { client?.close() },
            { login?.close() },
        )
    }
}

/**
 * Single composition entry point for stateless `:rpc-server` application services.
 * The graph remains owned by [withBackendServicesWithPersistence].
 */
public class BackendServices internal constructor(
    public val global: BackendGlobalService,
    public val sessions: BackendSessionManagement,
    public val agent: BackendAgentService,
    public val sessionTitles: BackendSessionTitleService,
    public val providerTools: GlobalProviderTools,
    public val providerStore: ProviderManager,
    public val controlSubmission: AgentControlSubmission,
    internal val schedules: ScheduleRepository,
    public val settings: BackendGlobalState,
    private val notificationBus: MutableSharedFlow<Notification>,
    private val persistence: BackendPersistence,
    public val oauth: ProviderOAuth,
    public val mcpLogin: McpLogin,
) {
    public fun ensureAdmission(): Unit = persistence.ensureAdmission()

    public suspend fun getSchedule(scheduleId: Long): ScheduleRecord? = schedules.get(scheduleId)

    private val subscriptions = MutableStateFlow(0)
    internal val notificationSubscriptionCount: StateFlow<Int> = subscriptions.asStateFlow()

    public val notifications: Flow<Notification> = flow {
        subscriptions.update { it + 1 }
        try {
            notificationBus.collect { emit(it) }
        } finally {
            subscriptions.update { it - 1 }
        }
    }

    /** Publishes an out-of-band notification (e.g., Turn completion) onto [notifications]. */
    public fun publishNotification(notification: Notification): Boolean = notificationBus.tryEmit(notification)

    public val sessionRepository: KodexSessionRepository
        get() = persistence.sessionRepository

    /** Drains background runners and closes any persistence resources before network teardown. */
    public suspend fun shutdownSessions(): Unit = persistence.shutdownSessions()
}

/** Same baseline values as the original settings, without its frontend or control-Hook fields. */
public fun defaultBackendSettings(): BackendSettings = BackendSettings(
    toolRouting = ToolRoutingSettings(),
    contextSources = AgentContextSourceSettings(),
    newSession = KodexNewSessionSettings(),
    sessionTitle = SessionTitleSettings(),
    mcpServers = emptyMap(),
)

internal val BackendLogger = KotlinLogging.logger {}
