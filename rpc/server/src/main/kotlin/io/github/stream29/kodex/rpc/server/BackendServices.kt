@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentruntime.contract.AgentStopEvent
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.agentsession.contract.IndexedAgentStopEvent
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.cli.auth.BackendOpenAiCredentialStore
import io.github.stream29.kodex.cli.auth.InMemoryOpenAiCredentialRepository
import io.github.stream29.kodex.cli.auth.OpenAiCredentialRepository
import io.github.stream29.kodex.cli.sessiontitle.OpenAiSessionTitleGenerator
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsPersistence
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.mcp.contract.McpConfigurationStore
import io.github.stream29.kodex.mcp.contract.McpOAuthTokenRefresher
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpService
import io.github.stream29.kodex.mcp.impl.DefaultMcpOAuthClient
import io.github.stream29.kodex.mcp.impl.McpOAuthLoginPreparer
import io.github.stream29.kodex.mcp.impl.PreparedMcpOAuthLogin
import io.github.stream29.kodex.openai.OpenAiAuthorizationCodeExchange
import io.github.stream29.kodex.openai.OpenAiLoginResult
import io.github.stream29.kodex.openai.OpenAiResult
import io.github.stream29.kodex.openai.OpenAiSubscriptionTokens
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as Client
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.NotificationHookType
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.rpcexception.BackendLocalCredentialRequired
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.default
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.io.files.Path
import kotlinx.rpc.RpcServer
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlin.time.Clock

/** Transport composition and durable environment admission supplied by the hosting backend. */
public class BackendMcpRuntime(
    public val createService: CoroutineScope.(
        StateFlow<BackendSettings>, McpConfigurationStore, McpOAuthTokenRefresher,
    ) -> McpService,
    public val isStdioEnvironmentAvailable: suspend (String) -> Boolean,
)

/**
 * Owns a complete backend graph backed by a caller-supplied [BackendPersistence] implementation
 * and optional OAuth callback seam.
 *
 * Works on both JVM and Native targets without coupling the backend graph to any specific database.
 * Callers must supply [openOAuthListener] to handle OAuth callbacks.
 * When [oauthCandidates] is null, default loopback / configured MCP redirect URIs are used.
 *
 * @throws CancellationException if the calling coroutine is cancelled; acquired resources are
 * cleaned before cancellation escapes.
 * @throws Throwable if resource creation, graph initialization or [block] fails, or cleanup fails
 * after normal return.
 */
public suspend fun <R> withBackendServicesWithPersistence(
    home: Path = Path("/.kodex"),
    codexHome: Path = Path("/.codex"),
    agentsHome: Path = Path("/.agents"),
    defaults: BackendSettings = defaultBackendSettings(),
    createLoginClient: () -> LoginClient = { OpenAiLoginClient() },
    createClient: (OpenAiAuthStore) -> Client = { OpenAiClient(it) },
    checkAdmission: () -> Unit = {},
    clock: Clock = Clock.System,
    turnStore: TurnStore? = null,
    openOAuthListener: suspend (CoroutineScope, OAuthTarget, List<String>) -> OAuthLoopbackListener,
    oauthCandidates: ((OAuthTarget) -> List<String>)? = null,
    mcpRuntime: BackendMcpRuntime? = null,
    oauthTiming: OAuthAttemptTiming = OAuthAttemptTiming(),
    credentialRepository: OpenAiCredentialRepository? = null,
    executeFrontendErrorHook: (suspend (NotificationHook, String) -> Unit)? = null,
    settingsPersistence: UnifiedSettingsPersistence? = null,
    createPersistence: suspend (
        owner: CoroutineScope,
        dependencies: KodexAgentDependencies,
        checkAdmission: () -> Unit,
    ) -> BackendPersistence,
    block: suspend CoroutineScope.(BackendServices) -> R,
): R = withBackendServicesCore(
    home = home,
    codexHome = codexHome,
    agentsHome = agentsHome,
    defaults = defaults,
    createLoginClient = createLoginClient,
    createClient = createClient,
    createTitleGenerator = { OpenAiSessionTitleGenerator(it) },
    checkAdmission = checkAdmission,
    clock = clock,
    turnStore = turnStore,
    openOAuthListener = openOAuthListener,
    oauthCandidates = oauthCandidates,
    mcpRuntime = mcpRuntime,
    oauthTiming = oauthTiming,
    credentialRepository = credentialRepository,
    executeFrontendErrorHook = executeFrontendErrorHook,
    settingsPersistence = settingsPersistence,
    createPersistence = createPersistence,
    block = block,
)

internal suspend fun <R> withBackendServicesCore(
    home: Path = Path("/.kodex"),
    codexHome: Path = Path("/.codex"),
    agentsHome: Path = Path("/.agents"),
    defaults: BackendSettings = defaultBackendSettings(),
    createLoginClient: () -> LoginClient = { OpenAiLoginClient() },
    createClient: (OpenAiAuthStore) -> Client = { OpenAiClient(it) },
    createTitleGenerator: (Client) -> SessionTitleGenerator = { OpenAiSessionTitleGenerator(it) },
    checkAdmission: () -> Unit = {},
    clock: Clock = Clock.System,
    turnStore: TurnStore? = null,
    openOAuthListener: suspend (CoroutineScope, OAuthTarget, List<String>) -> OAuthLoopbackListener,
    oauthCandidates: ((OAuthTarget) -> List<String>)? = null,
    mcpRuntime: BackendMcpRuntime? = null,
    oauthTiming: OAuthAttemptTiming = OAuthAttemptTiming(),
    credentialRepository: OpenAiCredentialRepository? = null,
    executeFrontendErrorHook: (suspend (NotificationHook, String) -> Unit)? = null,
    settingsPersistence: UnifiedSettingsPersistence? = null,
    createPersistence: suspend (
        owner: CoroutineScope,
        dependencies: KodexAgentDependencies,
        checkAdmission: () -> Unit,
    ) -> BackendPersistence,
    block: suspend CoroutineScope.(BackendServices) -> R,
): R = coroutineScope {
    val owner = supervisorChildScope()
    var login: LoginClient? = null
    var credentials: BackendOpenAiCredentialStore? = null
    var client: Client? = null
    var failure: Throwable? = null
    try {
        val unified = if (settingsPersistence != null) {
            UnifiedSettingsStore.open(settingsPersistence, defaults)
        } else {
            UnifiedSettingsStore.open(home, defaults)
        }
        val store = unified.backendStore
        val selectedCredentialId = store.settings
            .map { it.activeCredentialId }
            .stateIn(owner, SharingStarted.Eagerly, store.settings.value.activeCredentialId)
        val persistenceTracker = OAuthPersistenceTracker()
        val rawLoginClient = createLoginClient().also { login = it }
        val loginClient = object : LoginClient by rawLoginClient {
            override suspend fun exchangeAuthorizationCode(
                request: OpenAiAuthorizationCodeExchange,
            ): OpenAiLoginResult<OpenAiSubscriptionTokens> {
                val result = rawLoginClient.exchangeAuthorizationCode(request)
                if (result is OpenAiResult.Success) {
                    persistenceTracker.markPersistenceStarted(request.authorizationCode)
                }
                return result
            }
        }
        val activeRepository = credentialRepository ?: InMemoryOpenAiCredentialRepository()
        val auth = BackendOpenAiCredentialStore(
            owner = owner,
            repository = activeRepository,
            selectedCredentialId = selectedCredentialId,
            loginClient = loginClient,
            clock = clock,
        ).also {
            credentials = it
            it.start()
        }
        val api = createClient(auth).also { client = it }
        val mcpOAuth = owner.DefaultMcpOAuthClient()
        val trackingMcpPreparer = McpOAuthLoginPreparer { config ->
            val prepared = mcpOAuth.prepare(config)
            PreparedMcpOAuthLogin(
                preparedConfiguration = prepared.preparedConfiguration,
                state = prepared.state,
                authorizationUrl = prepared.authorizationUrl,
            ) { code ->
                val initialized = prepared.exchangeCode(code)
                persistenceTracker.markPersistenceStarted(code)
                initialized
            }
        }
        withBackendGlobalState(
            unified,
            agentsHome,
            home,
            codexHome,
            api,
            auth,
            mcpOAuth,
            trackingMcpPreparer,
            mcpRuntime,
        ) { global ->
            val account = BackendAccountState(owner, auth, api)
            val oauth = BackendOAuth(
                owner,
                auth,
                loginClient,
                global.mcpManager,
                allowCustomRedirect = true,
            )
            val defaultCandidates: (OAuthTarget) -> List<String> = { target ->
                when (target) {
                    is OAuthTarget.OpenAi -> emptyList()

                    is OAuthTarget.Mcp -> {
                        val server = store.settings.value.mcpServers[target.serverName]
                            as? McpServerConfiguration.StreamableHttp
                        listOf(requireNotNull(server?.oauth?.client?.redirectUri) { "MCP OAuth is not configured." })
                    }
                }
            }
            val owned = BackendOwnedOAuth(
                scope = owner,
                candidates = oauthCandidates ?: defaultCandidates,
                begin = oauth::begin,
                waitingState = oauth::waitingState,
                holdPendingDeadline = oauth::holdPendingDeadline,
                complete = oauth::complete,
                cancelInner = oauth::cancel,
                releaseInner = oauth::abandonPending,
                openTargetListener = openOAuthListener,
                prepareOpenAiDeviceCode = oauth::prepareOpenAiDeviceCode,
                pollOpenAiDeviceCode = oauth::pollOpenAiDeviceCode,
                completeOpenAiDeviceCode = oauth::completeOpenAiDeviceCode,
                callbackDeadline = oauthTiming.prepareAndWait,
                reportCleanupFailure = { BackendLogger.warn { "OAuth resource cleanup failed." } },
                clock = clock,
                timing = oauthTiming,
                persistenceTracker = persistenceTracker,
            )
            owner.launch(start = CoroutineStart.UNDISPATCHED) {
                var previousMcp = store.settings.value.mcpServers
                store.settings.collect { next ->
                    val currentMcp = next.mcpServers
                    for ((name, oldConfig) in previousMcp) {
                        val oldHttp = oldConfig as? McpServerConfiguration.StreamableHttp ?: continue
                        if (oldHttp.oauth == null) continue
                        val newHttp = currentMcp[name] as? McpServerConfiguration.StreamableHttp
                        if (newHttp == null || newHttp.oauth == null || newHttp.url != oldHttp.url) {
                            owned.cancelTarget(OAuthTarget.Mcp(name))
                        }
                    }
                    previousMcp = currentMcp
                }
            }
            val errors = FrontendErrorQueue(owner, { unified.current.frontend.hooks }) { hooks, message ->
                val executor = executeFrontendErrorHook ?: return@FrontendErrorQueue
                val selected = hooks.filter { NotificationHookType.StopUnhandledError in it.types }
                if (selected.isEmpty()) return@FrontendErrorQueue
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
            val effects = BackendFrontendEffectsImpl(owned, oauth, errors)
            val dependencies = KodexAgentDependencies(
                api,
                global.modelCatalog,
                global.contextSettings,
                global.contextSettings,
                clock,
                turnStore = turnStore,
            )
            var persistence: BackendPersistence? = null
            var operationFailure: Throwable? = null
            try {
                val activePersistence = createPersistence(owner, dependencies, checkAdmission)
                    .also { persistence = it }
                val notificationBus = MutableSharedFlow<Notification>(
                    replay = 0,
                    extraBufferCapacity = 64,
                    onBufferOverflow = BufferOverflow.DROP_OLDEST,
                )
                owner.launch(start = CoroutineStart.UNDISPATCHED) {
                    activePersistence.sessionRepository.stopEvents.toNotifications().collect { notification ->
                        notificationBus.tryEmit(notification)
                    }
                }
                val eventBus = AgentEventBus(
                    repository = activePersistence.sessionRepository,
                    turnStore = turnStore,
                    readTargetEpoch = { agentId -> activePersistence.readAgentFrontier(agentId)?.epoch },
                )
                activePersistence.startScheduleRunner(eventBus)
                activePersistence.startAwaitDeadlineRunner(eventBus)
                val management = BackendSessionManagement(
                    repository = activePersistence.sessionRepository,
                    newSessionDefaults = { store.settings.value.newSession },
                    titleSettings = { store.settings.value.sessionTitle },
                    titleGenerator = createTitleGenerator(api),
                    checkAdmission = activePersistence::ensureAdmission,
                    validateEnvironmentDirectory = activePersistence::validateEnvironmentDirectory,
                )
                val runtime = BackendAgentRuntimeRpc(
                    repository = activePersistence.sessionRepository,
                    eventBus = eventBus,
                    client = api,
                    home = home,
                    checkAdmission = activePersistence::ensureAdmission,
                    subagentSpawner = BackendSubagentSpawner(
                        repository = activePersistence.sessionRepository,
                        models = { global.models.value },
                        allocate = activePersistence::createChild,
                        discardUninitialized = activePersistence::discardUninitializedChild,
                        record = eventBus::recordSubagentCreation,
                        submit = eventBus::submitUserMessage,
                        validateEnvironmentDirectory = activePersistence::validateEnvironmentDirectory,
                        getEnvironmentDescriptor = { envId ->
                            activePersistence.getEnvironments().firstOrNull { it.environmentId.value == envId }
                        },
                    ),
                    archiveSession = management::archiveSession,
                    markChildCompleted = activePersistence::markChildCompleted,
                    turnStore = turnStore,
                    persistence = activePersistence,
                    onNotification = { notificationBus.tryEmit(it) },
                )
                val service = BackendGlobalRpc(
                    scope = owner,
                    settings = global,
                    account = account,
                    effects = effects,
                    sessions = management,
                    persistence = activePersistence,
                    home = home,
                    clock = clock,
                    client = api,
                )
                val services = BackendServices(
                    backendGlobal = service,
                    providerTools = service,
                    runtime = runtime,
                    eventBus = eventBus,
                    schedules = activePersistence.scheduleRepository,
                    settings = global,
                    notificationBus = notificationBus,
                    persistence = activePersistence,
                    oauthAttempts = owned,
                )
                coroutineScope {
                    // Throw in the graph's scope rather than the independent persistence scope.
                    // The host closes admission before waiting for persistence cleanup.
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
                    { effects.closeAndJoin() },
                    { oauth.closeAndJoin() },
                    { account.closeAndJoin() },
                )
            }
        }
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        closeBackendResources(
            failure,
            { credentials?.close() },
            { owner.cancelAndJoin() },
            { client?.close() },
            { login?.close() },
        )
    }
}

/**
 * Registered exactly once per shared connection; the graph remains owned by
 * [withBackendServicesWithPersistence].
 *
 * This non-owning view of the complete backend service graph must not outlive its
 * [withBackendServicesWithPersistence] callback. [register] installs the Global and AgentRuntime
 * RPC services; call it once per shared RPC connection.
 */
public class BackendServices internal constructor(
    private val backendGlobal: BackendGlobalRpc,
    public val providerTools: GlobalProviderTools,
    public val runtime: AgentRuntimeRpc,
    internal val eventBus: AgentEventBus,
    internal val schedules: ScheduleRepository,
    public val settings: BackendGlobalState,
    private val notificationBus: MutableSharedFlow<Notification>,
    private val persistence: BackendPersistence,
    public val oauthAttempts: OAuthAttemptOwner,
) {
    public val global: GlobalRpc get() = backendGlobal

    /** The host supplies the ACP session guard, which must preserve existence through creation. */
    public suspend fun createAcpSessionSchedule(
        target: ScheduleTarget.AcpSession,
        trigger: ScheduleTriggerSpec,
        description: String,
        withExistingSession: suspend (suspend () -> ScheduleRecord) -> ScheduleRecord?,
    ): ScheduleRecord = backendGlobal.createAcpSessionSchedule(target, trigger, description, withExistingSession)

    public suspend fun listAcpSessionSchedules(target: ScheduleTarget.AcpSession): List<ScheduleRecord> =
        schedules.list(target)

    public suspend fun deleteAcpSessionSchedules(target: ScheduleTarget.AcpSession) {
        schedules.deleteForAcpSession(target.acpSessionId)
    }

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

    public val sessionRepository: KodexSessionRepository
        get() = persistence.sessionRepository

    /** Closes all open Sessions (draining accepted operations) before network teardown. */
    public suspend fun shutdownSessions(): Unit = persistence.shutdownSessions()

    public fun register(server: RpcServer): Unit =
        register(server, RpcCallerIdentity.Operator(allowAgentSql = false))

    /** [allowAgentSql] must reflect server-side connection admission, not a client claim. */
    public fun register(server: RpcServer, allowAgentSql: Boolean): Unit =
        register(server, RpcCallerIdentity.Operator(allowAgentSql = allowAgentSql))

    /**
     * Registers authorization-wrapped [GlobalRpc] and [AgentRuntimeRpc] enforcing the explicit
     * default-deny policy for [caller].
     */
    public fun register(server: RpcServer, caller: RpcCallerIdentity, cloudAccess: CloudAccessOperations? = null) {
        val authorizedGlobal = authorizedGlobal(caller, cloudAccess)
        val authorizedRuntime = authorizedRuntime(caller)
        server.registerService(GlobalRpc::class) { authorizedGlobal }
        server.registerService(AgentRuntimeRpc::class) { authorizedRuntime }
    }

    /** Non-owning authorization adapter, shared by explicit HTTP handlers and the old RPC registration. */
    public fun authorizedGlobal(caller: RpcCallerIdentity, cloudAccess: CloudAccessOperations? = null): GlobalRpc =
        AuthorizedGlobalRpc(global, caller, schedules, cloudAccess)

    /** Non-owning authorization adapter; callers must already authenticate the supplied identity. */
    public fun authorizedRuntime(caller: RpcCallerIdentity): AgentRuntimeRpc =
        AuthorizedAgentRuntimeRpc(runtime, caller)
}

/** Projects [IndexedAgentStopEvent]s emitted by a Session repository into RPC [Notification]s. */
internal fun Flow<IndexedAgentStopEvent>.toNotifications(): Flow<Notification> =
    map { (entryIndex, stopEvent, agentId) ->
        when (stopEvent) {
            is AgentStopEvent.AssistantMessage -> Notification.Stop.AssistantMessage(entryIndex, stopEvent.message, agentId)
            is AgentStopEvent.UnhandledError -> Notification.Stop.UnhandledError(entryIndex, stopEvent.message, agentId)
        }
    }

/** Same baseline values as the original settings, without its frontend or control-Hook fields. */
public fun defaultBackendSettings(): BackendSettings = BackendSettings(
    activeCredentialId = null,
    shell = Shell.default,
    contextSources = AgentContextSourceSettings(),
    newSession = KodexNewSessionSettings(),
    sessionTitle = SessionTitleSettings(),
    mcpServers = emptyMap(),
)

internal val BackendLogger = KotlinLogging.logger {}
