@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.HubAcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.HubAcpEnvironmentUsagePort
import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentsession.*
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.PreparedSessionTitleTarget
import io.github.stream29.kodex.agentsession.contract.SessionTitleGenerationResult
import io.github.stream29.kodex.agentsession.contract.SessionTitleGenerator
import io.github.stream29.kodex.agentsession.contract.sanitizeGeneratedSessionTitle
import io.github.stream29.kodex.agentsession.contract.truncateSessionTitleInput
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.AgentTurnSettlement
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.TurnWakeupSource
import io.github.stream29.kodex.agentturn.core.TurnWakeupWorker
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.app.backend.persistence.CloudAgentCliHostLiveness
import io.github.stream29.kodex.app.backend.persistence.CloudCommandAdmission
import io.github.stream29.kodex.app.backend.persistence.CloudEnvironmentAuth
import io.github.stream29.kodex.app.backend.persistence.CloudStorage
import io.github.stream29.kodex.app.backend.persistence.CloudTurnStreaming
import io.github.stream29.kodex.app.backend.persistence.PostgresAcpClientConfigStore
import io.github.stream29.kodex.app.backend.persistence.PostgresAdminUserStore
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.app.backend.persistence.PostgresDeviceAuthStore
import io.github.stream29.kodex.app.backend.persistence.PostgresEnvironmentShellStore
import io.github.stream29.kodex.app.backend.persistence.PostgresEnvironmentStore
import io.github.stream29.kodex.app.backend.persistence.PostgresMcpAuthorizingObserver
import io.github.stream29.kodex.app.backend.persistence.PostgresOAuthAttemptStore
import io.github.stream29.kodex.app.backend.persistence.PostgresPasskeyStore
import io.github.stream29.kodex.app.backend.persistence.PostgresProviderStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSettingsStore
import io.github.stream29.kodex.app.backend.persistence.RedisAgentCliCredentialStore
import io.github.stream29.kodex.app.backend.persistence.RedisEnvironmentTerminalStore
import io.github.stream29.kodex.app.backend.persistence.authRevocationPublisher
import io.github.stream29.kodex.app.backend.persistence.formatBoundBackendBaseUrl
import io.github.stream29.kodex.app.backend.persistence.handleCloudTurnWakeup
import io.github.stream29.kodex.app.backend.persistence.listenForAuthRevocations
import io.github.stream29.kodex.app.backend.persistence.openCloudStorage
import io.github.stream29.kodex.app.backend.persistence.resolveMcpOAuthRedirectUri
import io.github.stream29.kodex.app.backend.persistence.sealAndInspectPostgresAgentSnapshot
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliDrain
import io.github.stream29.kodex.app.cloudbackend.cli.core.installCloudCliRoute
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.auth.AgentPrincipal
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.auth.AuthenticatedAgentCaller
import io.github.stream29.kodex.auth.monitorAuthRevocations
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.cli.server.core.CliMediaGateway
import io.github.stream29.kodex.cli.server.core.DaemonCliMediaFiles
import io.github.stream29.kodex.cli.server.core.createCliCoreEngine
import io.github.stream29.kodex.app.backend.persistence.PostgresEventWaits
import io.github.stream29.kodex.app.backend.persistence.PostgresTerminalEvents
import io.github.stream29.kodex.app.backend.persistence.terminalAuthFloor
import io.github.stream29.kodex.cli.server.streaming.registerCliAgentSqlCommand
import io.github.stream29.kodex.cli.server.streaming.registerCliAskWaitCommands
import io.github.stream29.kodex.cli.server.streaming.registerCliEventAwaitCommand
import io.github.stream29.kodex.cli.server.streaming.registerCliImageCommand
import io.github.stream29.kodex.cli.server.streaming.registerCliOAuthCommands
import io.github.stream29.kodex.cli.server.streaming.registerCliTerminalFollowCommand
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentMaxFrameBytes
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.OnEnvironmentRevoked
import io.github.stream29.kodex.environment.host.runAgentWebSocketSession
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.mcp.cloud.RemoteMcpService
import io.github.stream29.kodex.mcp.cloud.remoteMcpService
import io.github.stream29.kodex.mcp.backend.McpLogin
import io.github.stream29.kodex.mcp.backend.McpBackendManager
import io.github.stream29.kodex.mcp.backend.createMcpManager
import io.github.stream29.kodex.mcp.backend.createMcpOAuthClient
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as ModelClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.provider.OpenAiSessionTitleGenerator
import io.github.stream29.kodex.provider.OpenAiTitleResult
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.ProviderOAuth
import io.github.stream29.kodex.openai.modelcatalog.OpenAiModelCatalogStore
import io.github.stream29.kodex.openai.modelcatalog.ProviderCatalogSnapshot
import io.github.stream29.kodex.provider.llm.createLlmProvider
import io.github.stream29.kodex.provider.llm.acp.probeAcpConfigOptions
import io.github.stream29.kodex.provider.llm.listModels
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.shell.ShellCatalogService
import io.github.stream29.kodex.terminal.TerminalService
import io.github.stream29.kodex.terminal.TerminalShellPort
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.app.backend.persistence.RedisIpAttemptLimiter
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin as cancelJobAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** One assembly per server lifetime. Retain acquired resources even if a later constructor fails. */
internal class CloudBackendAssembly(
    scope: CoroutineScope,
    private val protocolVersion: String,
    private val config: CloudBackendServerConfig,
    private val database: PostgresDatabase,
    private val createClient: () -> ModelClient,
    private val checkAdmission: () -> Unit,
    private val checkRedisReady: suspend () -> Boolean,
    private val environmentBridge: CloudEnvironmentRuntimeBridge,
    private val turnStore: TurnStore,
    private val turnWakeupSource: TurnWakeupSource,
    private val enableTurnWakeupWorker: Boolean,
    private val enableTurnWatchdog: Boolean,
    private val sharedRedis: SharedRedisClient,
    private val turnStreaming: CloudTurnStreaming,
    private val streamingReader: StreamingContentReader,
) {
    private val owner = scope.supervisorChildScope()
    private val catalogScope = owner.supervisorChildScope(database.ioDispatcher)
    private var loginClient: LoginClient? = null
    private var client: ModelClient? = null
    private var providerManager: ProviderManager? = null
    private var remoteService: RemoteMcpService? = null
    private var manager: McpBackendManager? = null
    private var storage: CloudStorage? = null
    private var cliAssetService: CloudCliAssetService? = null

    suspend fun close(failure: Throwable?) {
        closeBackendResources(failure, { cliAssetService?.close() }, { catalogScope.cancelAndJoin() }, { storage?.closeAndDrain() }, { manager?.close() }, { remoteService?.close() },
            { providerManager?.close() }, { owner.cancelAndJoin() }, { client?.close() }, { loginClient?.close() })
    }

    suspend fun <R> assemble(block: suspend CoroutineScope.(CloudBackendHandle) -> R): R {
        val onRevoked = authRevocationPublisher(sharedRedis, config.commandAdmissionNamespace)
        val tokenStore = PostgresAuthTokenStore(database, onRevoked = onRevoked)
        val environmentStore = PostgresEnvironmentStore(database, onRevoked = onRevoked)
        val mcpAuthorizing = PostgresMcpAuthorizingObserver.open(database, sharedRedis, config.commandAdmissionNamespace)
        val unified = PostgresUnifiedSettingsStore.open(
            database, sharedRedis, config.commandAdmissionNamespace, BackendSettings(
                toolRouting = ToolRoutingSettings(), contextSources = AgentContextSourceSettings(),
                newSession = KodexNewSessionSettings(), sessionTitle = SessionTitleSettings(autoBindFirstResponses = true), mcpServers = emptyMap(),
            ),
            onMcpLiveChanged = mcpAuthorizing::notifyChanged,
        )
        val login = OpenAiLoginClient().also { loginClient = it }
        val api = createClient().also { client = it }
        val providers = ProviderManager(
            owner, PostgresProviderStore(database, sharedRedis, config.commandAdmissionNamespace), unified, login, api,
            listModels = { id, protocol, extras, snapshot ->
                listModels(id, protocol, extras, snapshot, ::ProviderCatalogSnapshot)
            },
        ).also { providerManager = it; it.start() }
        owner.launch { unified.observeRevisions() }
        owner.launch { mcpAuthorizing.observe() }
        val oauth = ProviderOAuth(providers, login)
        val mcpOAuth = owner.createMcpOAuthClient()
        val configurations = BackendMcpConfigurationStore(unified)
        val remote = owner.remoteMcpService(unified.settings, configurations, mcpOAuth, environmentBridge.stdio, unified.mcpRefresh)
            .also { remoteService = it }
        val mcp = owner.createMcpManager(
            store = configurations,
            service = remote,
            loginPreparer = mcpOAuth,
            authorizingServers = mcpAuthorizing.activeServers,
        ).also { manager = it }
        val mcpLogin = McpLogin(mcp, mcpOAuth)
        val edits = CloudSettingsEdits(unified, mcp, environmentStore::isMcpStdioEnvironmentAvailable)
        val shellStore = PostgresEnvironmentShellStore(database, Clock.System)
        val acpConfigStore = PostgresAcpClientConfigStore(database)
        lateinit var sessionStore: PostgresKodexSessionRepository
        val persistenceScope = CoroutineScope(
            owner.coroutineContext.minusKey(Job) + SupervisorJob(),
        )
        val acpEnvironments = HubAcpEnvironmentBridgeProvider(
            environmentBridge::currentMount,
            environments = environmentBridge.getEnvironmentsFlow(),
        )
        val acpUsage = AcpAccountUsageStore(persistenceScope, acpConfigStore::getClientConfig, HubAcpEnvironmentUsagePort(
            environmentBridge.getEnvironmentsFlow(), environmentBridge::currentMount, { environmentBridge.currentHub()?.usageProbe },
        ))
        val acpClientConfigService = AcpClientConfigService(
            persistenceScope, acpConfigStore, acpEnvironments, acpUsage, probe = ::probeAcpConfigOptions,
        )
        val storageForAgent: suspend (AgentId) -> PostgresAgentStorage = { agentId ->
            sessionStore.openAgentStorage(agentId) {} ?: throw NoSuchElementException("Agent $agentId does not exist.")
        }
        val shellCatalog = ShellCatalogService(shellStore, shellProbe(environmentBridge::currentHub))
        val executionAdmission = cloudExecutionAdmission(environmentBridge, providers, acpClientConfigService::getClientConfig)
        val clock = Clock.System
        val (llm, acpBridges) = createLlmProvider(
            persistenceScope, acpClientConfigService, acpEnvironments, storageForAgent,
            injectKodexSystemPrompt = config.injectKodexSystemPrompt,
            client = api,
            providerResolver = providers.execution::resolveLlmExecutionTarget,
            geminiProviderResolver = providers.execution::resolveGeminiExecutionTarget,
            admission = executionAdmission,
            clock = clock,
        )
        val executionHooks = CloudExecutionReconfigureHooks(database::terminalAuthFloor, environmentBridge, acpBridges)
        val contextSettings = unified.settings.map { ContextSnapshot(it.contextSources) }
            .stateIn(owner, SharingStarted.Eagerly, ContextSnapshot(unified.settings.value.contextSources))
        val persistence = openCloudStorage(
            persistenceScope, database, turnStore, clock,
            runtimeFactory = { storage, isSubagent, loadAgentPath, readAgentState, readAcpHistoryBound ->
                buildMasterAgentRuntime(
                    storage = storage,
                    dependencies = KodexAgentDependencies(
                        llm = llm,
                        contextSettings = contextSettings,
                        clock = clock,
                        turnStore = turnStore,
                        loadAgentPath = loadAgentPath,
                        readAgentState = readAgentState,
                        readAcpHistoryBound = readAcpHistoryBound,
                        availableShellsProvider = { readAvailableShellNames(shellCatalog, it) },
                        toolSetFactory = { agentStorage, deps, invocation ->
                            environmentBridge.createRemoteToolSet(agentStorage, invocation, deps.clock)
                        },
                        cwdEnvironmentName = environmentBridge::cwdEnvironmentName,
                        workspaceMount = environmentBridge::currentMount,
                    ),
                    recoverInterruptedTurns = true,
                    turnStreamSink = turnStreaming,
                    turnNotificationCallbacks = turnStreaming,
                    executionReconfigureHooks = executionHooks,
                    isSubagent = isSubagent,
                )
            },
            checkAdmission = checkAdmission,
            redis = sharedRedis,
            environments = { environmentBridge.currentHub()?.channel?.inventory?.environmentsFlow?.value.orEmpty() },
            environmentChanges = environmentBridge.getEnvironmentsFlow(),
            acpClientConfigService = acpClientConfigService, acpUsage = acpUsage, acpBridges = acpBridges,
        ).also { storage = it }
        sessionStore = persistence.sessions
        val repository: KodexSessionRepository = sessionStore
        val invocations = InvocationVerifierPort { agentId, invocationId ->
            val hub = environmentBridge.currentHub() ?: return@InvocationVerifierPort false
            val liveness = CloudAgentCliHostLiveness(
                database, hub::activeGeneration, sessionStore.turnStore, acpBridges, environmentBridge.currentTerminalStore(),
            )
            hub.agentCliRegistry.hasLiveInvocation(agentId, invocationId, liveness)
        }
        val admission = CloudAdmission(owner, persistence::ensureAdmission)
        val catalogAdmission = CloudAdmission(catalogScope, persistence::ensureAdmission)
        // Session repository implements AgentControlTargetPort; PostgresDatabase supplies agentLocks.
        val controls = AgentControlSubmission(agents = repository, store = turnStore, checkAdmission = persistence::ensureAdmission)
        val caller = CallerContextPort {
            currentCoroutineContext()[AuthenticatedAgentCaller]?.let { AuthenticatedCaller(it.agentId, it.invocationId) }
        }
        val environments = suspend { admission.read { environmentBridge.getEnvironments() } }
        val titles = OpenAiSessionTitleGenerator(api, providers.execution::resolveSessionTitleTarget)
        val sessions = SessionOperations(
            repository, invocations,
            creation = AgentCreationResolver(
                defaults = { unified.settings.value.newSession },
                resolveCatalog = providers.execution::resolveCreationCatalog,
                resolveCatalogWithIdentity = { providerId, responsesOnly ->
                    providers.execution.resolveCreationCatalogWithStore(providerId, responsesOnly)?.let {
                        CreationCatalogHandle(it.entry, it.store)
                    }
                },
                revalidateCatalog = { providerId, identity ->
                    val store = identity as? OpenAiModelCatalogStore
                    if (store == null) null else providers.execution.revalidateCreationCatalog(providerId, store)
                },
                acpClientLookup = AcpClientConfigLookup(acpClientConfigService::getClientConfig),
                environments = environments,
                cwdValidator = CwdValidatorPort { id, query ->
                    admission.read { EnvironmentFileSystem.validateDirectory(environmentBridge.currentHub()?.channel, id, query) }
                },
            ),
            catalogChanges = persistence.unifiedSessionCatalogNonce,
            checkAdmission = persistence::ensureAdmission,
            titleGeneration = SessionTitleGenerationConfig(
                backgroundScope = owner,
                readControls = turnStore::listControlsWithVersion,
                settings = { unified.settings.value.sessionTitle },
                generator = SessionTitleGenerator { text, model, effort, expectedTarget ->
                    when (val result = titles.generateTitle(
                        userText = truncateSessionTitleInput(text),
                        model = model,
                        reasoningEffort = effort,
                        expectedProviderId = expectedTarget?.providerId,
                        expectedCatalogIdentity = expectedTarget?.catalogIdentity,
                        expectedRowSource = expectedTarget?.rowSource,
                    )) {
                        is OpenAiTitleResult.Rejected -> SessionTitleGenerationResult.Rejected(result.reason)
                        is OpenAiTitleResult.Generated -> sanitizeGeneratedSessionTitle(result.title)
                            ?.let { SessionTitleGenerationResult.Generated(it) }
                            ?: SessionTitleGenerationResult.Rejected("The generated title was invalid after normalization.")
                    }
                },
                resolveTarget = {
                    providers.execution.resolveSessionTitleTarget()?.let { resolved ->
                        val providerId = resolved.selection.providerId ?: return@let null
                        val identity = resolved.catalogIdentity ?: return@let null
                        val rowSource = resolved.rowSource ?: return@let null
                        PreparedSessionTitleTarget(
                            providerId = providerId,
                            model = resolved.selection.model,
                            reasoningEffort = resolved.selection.reasoningEffort,
                            catalogIdentity = identity,
                            rowSource = rowSource,
                        )
                    }
                },
                sanitizeFailure = Throwable::forDiagnosticLog,
            ),
        )
        val heads = turnStore.asTimelineHeadBus()
        val agent = AgentControlOperations(
            repository, turnStore, controls, streamingReader, invocations, caller, acpBridges, persistence::ensureAdmission,
            environments = environments, headBus = heads, sessionTitles = sessions,
        )
        val asks = AskOperations(repository, heads, invocations, caller, checkAdmission = persistence::ensureAdmission) { receipt ->
            turnStreaming.onAskUserCreated(receipt.agentId, receipt.revertClock, receipt.entry.askId)
        }
        persistence.startScheduleRunner()
        return coroutineScope {
            val monitor = launch(start = CoroutineStart.UNDISPATCHED) { throw persistence.runnerFailure.await() }
            try {
                require(protocolVersion.isNotBlank()) { "Business protocol version is required." }
                controls.observeEnqueue = CloudTelemetry.active()?.controlObserver
                val trustedProxies = validateTransportConfig(config)
                val commandAdmission = CloudCommandAdmission(sharedRedis, config.commandAdmissionNamespace)
                val cliAssetService = CloudCliAssetService(
                    parentScope = owner,
                    cliAssetsDir = config.cliAssetsDir?.let(::File),
                    releaseBaseUrl = config.cliReleaseBaseUrl,
                    version = CloudBackendBuildInfo.version,
                ).also { this@CloudBackendAssembly.cliAssetService = it }
                val webAssets = withContext(Dispatchers.IO) { CloudWebAssetIndex.load(config) }
                val configureConnector = cloudBackendConnector(config)
                val namespace = config.commandAdmissionNamespace
                val bus = sharedRedis.bus
                val adminStore = PostgresAdminUserStore(database, onRevoked = onRevoked)
                val bootstrapCode = withContext(database.ioDispatcher) {
                    if (adminStore.read() == null) randomUrlSafeToken(24) else null
                }

                val initialBackendUrl = config.publicBaseUrl?.trim()?.takeIf(String::isNotEmpty)
                    ?.let { parseNormalizedBackendEndpoint(it).httpBaseUrl }
                    .orEmpty()
                val resolvedBackendUrl = AtomicReference(initialBackendUrl)
                val effectiveRegistry = AgentCliCredentialRegistry(RedisAgentCliCredentialStore(sharedRedis, namespace), java.util.UUID.randomUUID().toString())
                val environmentAuth = CloudEnvironmentAuth(sharedRedis, tokenStore, namespace)
                val activeHub = EnvironmentConnectionHub(
                    auth = environmentAuth,
                    injector = CloudEnvironmentInjector(effectiveRegistry, config.environmentHub, resolvedBackendUrl::get, environmentAuth),
                    // Inventory disconnects live sockets after the atomic revoke commits.
                    onRevoked = OnEnvironmentRevoked { environmentStore.revokeEnvironmentAndTokens(it, tokenStore) },
                    environments = environmentStore,
                    shellCatalog = shellCatalog,
                    config = config.environmentHub,
                    backendUrlProvider = resolvedBackendUrl::get,
                    agentCliRegistry = effectiveRegistry,
                    redis = sharedRedis,
                    bus = bus,
                    namespace = namespace,
                    replicaId = effectiveRegistry.replicaId,
                )
                val environmentConnectStore = activeHub.channel.inventory
                val environmentTerminalStore = RedisEnvironmentTerminalStore(
                    redis = sharedRedis,
                    bus = bus,
                    namespace = "${config.turnKeyPrefix.trimEnd(':')}:env-terminal",
                    environments = activeHub.channel.inventory.environmentsFlow,
                )
                val auth = AuthService(
                    adminStore, tokenStore, PostgresPasskeyStore(database), PostgresDeviceAuthStore(database),
                    activeHub.channel.backendInstanceId.value, bootstrapCode, RedisIpAttemptLimiter(sharedRedis, namespace, "password", 10, 5.minutes),
                )
                val previousBridgeDatabase = environmentBridge.currentDatabase()
                environmentBridge.attachHub(activeHub, resolvedBackendUrl::get)
                environmentBridge.attachDatabase(database)
                activeHub.attachTerminalStore(environmentTerminalStore)

                val activeWakeupWorkerRef = AtomicReference<TurnWakeupWorker?>(null)
                val effectiveCheckTurnWakeupWorkerReady: suspend () -> Boolean = {
                    if (enableTurnWakeupWorker) {
                        val worker = checkNotNull(activeWakeupWorkerRef.get()) { "Turn wakeup worker has not started." }
                        check(worker.isReady) { "Turn wakeup source is not ready." }
                    }
                    true
                }

                val backgroundScope = supervisorChildScope()
                // Only a lost environment connection is generation-wide. One ACP process exit is handled by its transport.
                activeHub.channel.onAcpEnvironmentDisconnected = acpBridges::onEnvironmentDisconnected
                val sharedListenHub = persistence.listenHub
                val waits = PostgresEventWaits(database, sharedListenHub, environmentTerminalStore::pendingExits)
                val terminalEvents = PostgresTerminalEvents(database, waits)
                val terminalOperations = TerminalService(
                    HubTerminalEnvironment(activeHub), TerminalShellPort(shellCatalog.resolver::lowerLaunch),
                    environmentTerminalStore, terminalEvents,
                )
                val cliDrain = CliDrain()
                val isDraining = { cliDrain.draining.isCompleted || !activeHub.channel.isAcceptingConnections }
                val businessSubscriptions = CloudBusinessSubscriptions(backgroundScope, config)
                val businessAuthentication = CloudBusinessAuthentication(
                    protocolVersion, config, trustedProxies, database, tokenStore, effectiveRegistry,
                    CloudAgentCliHostLiveness(database, activeHub::activeGeneration, turnStore, acpBridges, environmentTerminalStore),
                )
                val oauthAttemptStore = PostgresOAuthAttemptStore(
                    database = database,
                    oauth = oauth,
                    mcpLogin = mcpLogin,
                    backendBaseUrl = resolvedBackendUrl::get,
                    redis = sharedRedis,
                    namespace = config.commandAdmissionNamespace,
                    checkAdmission = persistence::ensureAdmission,
                    onMcpLiveChanged = mcpAuthorizing::notifyChanged,
                )
                val cliBackend = CloudCliBackend(
                    admission, sessions, persistence.scheduleService, providers, unified, edits, acpClientConfigService,
                    acpUsage, shellCatalog, mcp, mcpLogin, agent, asks, sessionStore, remote, api,
                    turnStore, terminalOperations, environmentConnectStore, oauth,
                    resolvedBackendUrl::get, activeHub.clock,
                    environmentBridge, executionAdmission,
                    refreshMcpAuthorizing = { mcpAuthorizing.refresh() },
                )
                val cliMedia = CliMediaGateway(cliBackend, DaemonCliMediaFiles(activeHub.channel))
                val cliEngine = createCliCoreEngine(cliBackend, media = cliMedia, configureStreaming = {
                    registerCliEventAwaitCommand(
                        isAcpRunner = waits::isAcpRunner,
                        awaitExternal = waits::await,
                        awaitManaged = { agent, targets, timeout, message ->
                            waits.awaitManaged(agent, targets, timeout, message, turnStore)
                        },
                    )
                    registerCliTerminalFollowCommand(environmentTerminalStore)
                    registerCliAskWaitCommands(asks)
                    registerCliOAuthCommands(cliBackend)
                    registerCliImageCommand(cliMedia, cliBackend)
                    registerCliAgentSqlCommand({ sql -> admission.read { persistence.agentSql.query(sql) } }, { admission.read { persistence.agentSql.schema() } })
                })

                effectiveRegistry.setRevocationListener { revokedIds ->
                    if (revokedIds.isEmpty()) return@setRevocationListener
                    businessSubscriptions.revokeAgentCli(revokedIds)
                }
                val detachEnvTokenListener = activeHub.channel.inventory.addEnvironmentTokenRevocationListener { revokedIds ->
                    for (tokenId in revokedIds) {
                        businessSubscriptions.revokeDevice(tokenId)
                    }
                }

                val frontendErrorHookDispatcher = CloudFrontendErrorHookDispatcher(
                    parentScope = this,
                    hooksProvider = { unified.current.backend.frontendErrorHooks },
                    executeHook = activeHub::executeFrontendErrorHook,
                )

                val engine = embeddedServer(
                    factory = Jetty,
                    configure = configureConnector,
                ) {
                    installCloudHttpCompletionTracking()
                    installTrustedForwardedHeaders(trustedProxies)
                    installCloudJsonAndStatusPages()
                    installCloudCallObservabilityAndCompression()
                    installCloudSecurityAndAuthPlugins(config, trustedProxies, database, tokenStore, effectiveRegistry)
                    install(WebSockets) {
                        maxFrameSize = DefaultEnvironmentMaxFrameBytes.toLong()
                        timeout = 60.seconds
                        contentConverter = KotlinxWebsocketSerializationConverter(EnvironmentControlJson)
                    }

                    routing {
                        installCloudHttpRoutes(
                            protocolVersion = protocolVersion,
                            config = config,
                            sharedRedis = sharedRedis,
                            trustedProxies = trustedProxies,
                            database = database,
                            tokenStore = tokenStore,
                            agentCliRegistry = effectiveRegistry,
                            auth = auth,
                            activeHub = activeHub,
                            oauthAttempts = oauthAttemptStore,
                            onBrowserSessionRevoked = { businessSubscriptions.revokeBrowser(it) },
                            checkRedisReady = checkRedisReady,
                            checkTurnWakeupWorkerReady = effectiveCheckTurnWakeupWorkerReady,
                            webAssets = webAssets,
                            isDraining = isDraining,
                        )

                        installCloudEnvironmentConnectRoutes(
                            config = config,
                            trustedProxies = trustedProxies,
                            connectStore = environmentConnectStore,
                            cliAssets = cliAssetService,
                        )

                        route(BusinessHttpPrefix) {
                            val business = CloudBusinessRoutes(this, businessAuthentication, businessSubscriptions, commandAdmission)
                            business.registerAccountAccessDomains(auth, tokenStore, environmentConnectStore, config, trustedProxies) { id ->
                                businessSubscriptions.revokeDevice(id)
                                backgroundScope.launch(CoroutineName("device-token-revocation-close")) {
                                    activeHub.channel.disconnectRevokedToken(id)
                                }
                            }
                            business.registerGlobalDomains(
                                admission, catalogAdmission, sessions, persistence.scheduleService, providers, unified, edits,
                                acpClientConfigService, acpUsage, shellCatalog,
                                mcp, mcpLogin, oauth, environmentConnectStore, environmentBridge,
                                controls.observeTurnErrors(), { frontendErrorHookDispatcher.enqueue(it) },
                                persistence.unifiedSessionCatalogNonce, persistence.catalog,
                            )
                            business.registerEnvironmentFileContent { activeHub }
                            business.registerAgentDomains(agent, sessions, asks)
                            business.registerOAuthDomains(oauth) {
                                resolveMcpOAuthRedirectUri(resolvedBackendUrl.get())
                            }
                            business.registerEnvironmentTerminalDomains(terminalOperations)
                            installCloudCliRoute(businessAuthentication, cliEngine, protocolVersion, cliDrain)
                        }

                        route(AgentConnectWebSocketPath) {
                            install(NoStoreHeadersPlugin)
                            install(createRouteScopedPlugin("AgentWebSocketAdmissionDrain") {
                                onCall { call ->
                                    if (isDraining()) {
                                        call.respondNoStore(HttpStatusCode.ServiceUnavailable, CloudErrorResponse("Backend is draining."))
                                    }
                                }
                            })
                            authenticate(AgentBearerAuth) {
                                webSocket {
                                    call.completeHttpRequest()
                                    val agentPrincipal = call.principal<AgentPrincipal>()!!
                                    activeHub.channel.runAgentWebSocketSession(
                                        session = KtorEnvironmentFrameSession(this),
                                        tokenContext = agentPrincipal.tokenContext,
                                        expectedProtocolVersion = protocolVersion,
                                    )
                                }
                                get {
                                    call.respond(HttpStatusCode.BadRequest, CloudErrorResponse("WebSocket upgrade required."))
                                }
                            }
                        }

                        installCloudAgentTerminalReportRoutes(terminalOperations)
                        installCloudAgentFileTransferRoutes(activeHub.channel.fileTransfers)

                        installCloudStaticWebRoutes(config, webAssets = webAssets)
                    }
                }

                var turnWorkerScope: CoroutineScope? = null
                var turnExecutionScope: CoroutineScope? = null
                var outboxWorker: WakeupOutboxWorker? = null
                var terminalBridgeJob: Job? = null
                var unclosedTurnScannerJob: Job? = null
                val notificationHookDispatcher = CloudNotificationHookDispatcher(
                    parentScope = this,
                    hooksProvider = { unified.current.backend.hooks },
                    agents = repository,
                    executeHook = activeHub::executeBackendHook,
                )
                // SSE errors lack the revert clock. Dispatch only the originating turn event to avoid replica duplicates.
                turnStreaming.setHookSink { notificationHookDispatcher.submit(it) }
                serveCloudBackend(start = {
                    // Register in-process bounded notification hook dispatcher BEFORE readiness (§2.3.4).
                    notificationHookDispatcher.start()
                    frontendErrorHookDispatcher.start()
                    backgroundScope.launch(CoroutineName("cloud-auth-prune")) { tokenStore.runExpiryCleanup() }
                    val outboxAdmissionWindowMs = minOf(30_000L, (turnStore.deduplicationTtlMs / 2L).coerceAtLeast(1L))
                    // The worker delivers claimed rows directly to TurnStore.
                    outboxWorker = WakeupOutboxWorker(
                        database = database,
                        scope = backgroundScope,
                        turnStore = turnStore,
                        wakeups = sharedListenHub.outboxWakeups,
                        admissionWindowMs = outboxAdmissionWindowMs,
                        onDeadLetterAlert = { agentId, commandId, reason ->
                            serverLogger.error {
                                "Wakeup outbox dead-lettered for agent=${agentId.value} commandId=$commandId reason=$reason"
                            }
                        },
                    )
                    engine.startSuspend(wait = false)
                    val boundPort = engine.engine.resolvedConnectors().single().port
                    if (resolvedBackendUrl.get().isEmpty()) {
                        val scheme = if (config.tls != null) "https" else "http"
                        resolvedBackendUrl.set(formatBoundBackendBaseUrl(scheme, config.host, boundPort))
                    }
                    if (bootstrapCode != null) {
                        serverLogger.warn { "No administrator is configured. One-time browser setup code: $bootstrapCode" }
                    }
                    backgroundScope.launch(CoroutineName("cloud-environment-directory")) {
                        activeHub.channel.inventory.observeEnvironmentDirectory()
                    }
                    backgroundScope.launch(Dispatchers.IO + CoroutineName("cloud-auth-reverify")) {
                        monitorAuthRevocations(
                            { onRevocation -> listenForAuthRevocations(bus, namespace, onRevocation) },
                            config.authReverifyIntervalMs,
                            activeHub.channel::reverifyActiveConnections,
                        ) { scope ->
                            businessSubscriptions.reverifyActive(scope)
                            serverLogger.debug { "business SSE capacity ${businessSubscriptions.snapshot()}" }
                        }
                    }
                    terminalBridgeJob = environmentTerminalStore.startLeaseReaper(backgroundScope, terminalEvents) { env, ref ->
                        activeHub.dispatchTerminalKill(env, ref)
                    }
                    val onTurnSettled: suspend (AgentId, AgentTurnSettlement) -> Unit = { agentId, settlement ->
                        settlement.updatedHead?.let { head -> persistence.notifyTurnAskWithdrawn(agentId, head) }
                    }
                    unclosedTurnScannerJob = startUnclosedTurnFallbackScanner(
                        backgroundScope,
                        database,
                        turnStore,
                        onTurnSettled = onTurnSettled,
                    )
                    val activeTurnWatchdog = run {
                        val workerScope = supervisorChildScope().also { turnWorkerScope = it }
                        // Explicitly joined below: server cancellation must stop consumers before cancelling turns.
                        val turnScope = CoroutineScope(
                            coroutineContext + SupervisorJob() + CoroutineName("cloud-turn-execution") +
                                (CloudTelemetry.active()?.turnObserver ?: EmptyCoroutineContext),
                        )
                            .also { turnExecutionScope = it }
                        startCloudTurnWorkers(workerScope, turnScope, repository, activeWakeupWorkerRef, onTurnSettled)
                    }
                    CloudTelemetry.active()?.startActiveAgentsSampling(backgroundScope) {
                        turnStore.listActiveAgents(null).size
                    }
                    CloudBackendHandle(boundPort, config.tls != null, activeHub.channel.backendInstanceId,
                        activeHub, activeTurnWatchdog, effectiveRegistry)
                }, stop = {
                    activeHub.channel.closeAdmission()
                    cliDrain.drain()
                    businessSubscriptions.stop()
                    try {
                        try {
                            closeBackendResources(null,
                                { cliAssetService.close() },
                                { turnWorkerScope?.cancelAndJoin() }, { turnExecutionScope?.cancelAndJoin() },
                                { outboxWorker?.closeAndJoin() }, { terminalBridgeJob?.cancelJobAndJoin() },
                                { unclosedTurnScannerJob?.cancelJobAndJoin() }, { backgroundScope.cancelAndJoin() },
                                { persistence.shutdownSessions() },
                            )
                        } finally {
                            effectiveRegistry.setRevocationListener(null)
                            runCatching { effectiveRegistry.revokeOwnedEphemeral(effectiveRegistry.replicaId) }
                                .onFailure { serverLogger.warn(it) { "Failed to revoke this replica's ephemeral CLI credentials." } }
                            runCatching { turnStreaming.setHookSink(null) }
                            runCatching { notificationHookDispatcher.closeAndJoin() }
                            runCatching { frontendErrorHookDispatcher.closeAndJoin() }
                                .onFailure { serverLogger.warn(it) { "Failed to close frontend error hook dispatcher." } }
                            environmentBridge.attachDatabase(previousBridgeDatabase)
                            activeHub.attachTerminalStore(null)
                            try {
                                activeHub.closeAll()
                            } finally {
                                environmentBridge.detachHub(activeHub)
                            }
                        }
                    } finally {
                        try {
                            engine.stopSuspend(gracePeriodMillis = 200, timeoutMillis = 2_000)
                        } finally {
                            activeHub.channel.onAcpEnvironmentDisconnected = null
                            detachEnvTokenListener()
                            runCatching { oauthAttemptStore.close() }
                            runCatching { environmentTerminalStore.close() }
                        }
                    }
                }, block = block)
            } finally {
                monitor.cancel()
            }
        }
    }

    private fun startCloudTurnWorkers(
        workerScope: CoroutineScope,
        turnScope: CoroutineScope,
        repository: KodexSessionRepository,
        activeWorker: AtomicReference<TurnWakeupWorker?>,
        onTurnSettled: suspend (AgentId, AgentTurnSettlement) -> Unit,
    ): TurnWatchdog {
        fun launchWorker(name: String, component: String, work: suspend () -> Unit) {
            workerScope.launch(CoroutineName(name)) {
                try {
                    work()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    serverLogger.error(failure) { "$component stopped unexpectedly." }
                }
            }
        }
        val watchdog = TurnWatchdog(
            turnStore = turnStore,
            inspectEntry = { sealAndInspectPostgresAgentSnapshot(database, it, onTurnSettled = onTurnSettled) },
        )
        if (enableTurnWakeupWorker) {
            val worker = TurnWakeupWorker(source = turnWakeupSource, prefetch = config.turnWakeupPrefetch) { agentId ->
                handleCloudTurnWakeup(agentId = agentId, turnStore = turnStore, sessionRepository = repository, turnScope = turnScope)
            }
            activeWorker.set(worker)
            launchWorker("cloud-turn-wakeup-worker", "TurnWakeupWorker") { worker.run() }
        }
        if (enableTurnWatchdog) launchWorker("cloud-turn-watchdog", "TurnWatchdog") {
            watchdog.runLoop(config.turnWatchdogIntervalMs)
        }
        return watchdog
    }
}

private data class ContextSnapshot(override val sources: AgentContextSourceSettings) : AgentContextSettings
