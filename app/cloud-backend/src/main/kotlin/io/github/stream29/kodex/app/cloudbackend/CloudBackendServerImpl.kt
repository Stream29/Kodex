@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.DefaultAcpBridgeRegistry
import io.github.stream29.kodex.acp.backend.HubAcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.HubAcpEnvironmentUsagePort
import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.*
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.getAgentAncestry
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.scanUnclosedTurnAgents
import io.github.stream29.kodex.agentstorage.postgres.settleAgentStop
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.QueuedControlEntry
import io.github.stream29.kodex.agentturn.contract.RawControlsSnapshot
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.TurnWakeupSource
import io.github.stream29.kodex.agentturn.core.TurnWakeupWorker
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.app.backend.persistence.CloudAgentCliHostLiveness
import io.github.stream29.kodex.app.backend.persistence.CloudCommandAdmission
import io.github.stream29.kodex.app.backend.persistence.CloudStorage
import io.github.stream29.kodex.app.backend.persistence.CloudTurnStreaming
import io.github.stream29.kodex.app.backend.persistence.PostgresAcpClientConfigStore
import io.github.stream29.kodex.app.backend.persistence.PostgresAdminUserStore
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.app.backend.persistence.PostgresDeviceAuthStore
import io.github.stream29.kodex.app.backend.persistence.PostgresEnvironmentShellStore
import io.github.stream29.kodex.app.backend.persistence.PostgresEnvironmentStore
import io.github.stream29.kodex.app.backend.persistence.PostgresOAuthAttemptStore
import io.github.stream29.kodex.app.backend.persistence.PostgresPasskeyStore
import io.github.stream29.kodex.app.backend.persistence.PostgresProviderStore
import io.github.stream29.kodex.app.backend.persistence.PostgresUnifiedSettingsStore
import io.github.stream29.kodex.app.backend.persistence.RedisAgentCliCredentialStore
import io.github.stream29.kodex.app.backend.persistence.RedisEnvironmentTerminalStore
import io.github.stream29.kodex.app.backend.persistence.authRevocationPublisher
import io.github.stream29.kodex.app.backend.persistence.handleCloudTurnWakeup
import io.github.stream29.kodex.app.backend.persistence.listenForAuthRevocations
import io.github.stream29.kodex.app.backend.persistence.openCloudStorage
import io.github.stream29.kodex.app.backend.persistence.sealAndInspectPostgresAgentSnapshot
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliDrain
import io.github.stream29.kodex.cli.server.core.CliMediaGateway
import io.github.stream29.kodex.cli.server.core.DaemonCliMediaFiles
import io.github.stream29.kodex.cli.server.core.createCliCoreEngine
import io.github.stream29.kodex.app.cloudbackend.cli.core.installCloudCliRoute
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.cli.server.streaming.CliEventWaits
import io.github.stream29.kodex.cli.server.streaming.registerCliAgentSqlCommand
import io.github.stream29.kodex.cli.server.streaming.registerCliAskWaitCommands
import io.github.stream29.kodex.cli.server.streaming.registerCliEventAwaitCommand
import io.github.stream29.kodex.cli.server.streaming.registerCliImageCommand
import io.github.stream29.kodex.cli.server.streaming.registerCliOAuthCommands
import io.github.stream29.kodex.cli.server.streaming.registerCliTerminalFollowCommand
import io.github.stream29.kodex.eventbus.postgres.AskAttachmentWriter
import io.github.stream29.kodex.tool.requestuserinput.AskWaits
import io.github.stream29.kodex.auth.AgentPrincipal
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.auth.AuthenticatedAgentCaller
import io.github.stream29.kodex.auth.monitorAuthRevocations
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.globalRejection
import io.github.stream29.kodex.cli.settings.KodexNewSessionSettings
import io.github.stream29.kodex.cli.settings.SessionTitleSettings
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentMaxFrameBytes
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.runAgentWebSocketSession
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.impl.DefaultMcpOAuthClient
import io.github.stream29.kodex.mcp.impl.McpLogin
import io.github.stream29.kodex.mcp.impl.McpManagerImpl
import io.github.stream29.kodex.mcp.impl.RemoteMcpService
import io.github.stream29.kodex.mcp.impl.remoteMcpService
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as ModelClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.provider.OpenAiSessionTitleGenerator
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.ProviderOAuth
import io.github.stream29.kodex.provider.generateImageForCli
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.shell.ShellCatalogService
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.redis.RedisIpAttemptLimiter
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.server.application.ApplicationCall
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
import java.sql.Connection
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin as cancelJobAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

private val serverLogger = KotlinLogging.logger {}
private val UnclosedTurnScanInterval: Duration = 5.seconds
private const val UnclosedTurnScanBatchLimit: Int = 100

internal suspend fun <R> withCloudBackendServer(
    protocolVersion: String,
    config: CloudBackendServerConfig,
    database: PostgresDatabase,
    createClient: () -> ModelClient,
    checkAdmission: () -> Unit,
    checkRedisReady: suspend () -> Boolean,
    environmentBridge: CloudEnvironmentRuntimeBridge,
    turnStore: TurnStore,
    turnWakeupSource: TurnWakeupSource,
    enableTurnWakeupWorker: Boolean,
    enableTurnWatchdog: Boolean,
    sharedRedis: SharedRedisClient,
    turnStreaming: CloudTurnStreaming,
    streamingReader: StreamingContentReader,
    block: suspend CoroutineScope.(CloudBackendHandle) -> R,
): R = coroutineScope {
    val owner = supervisorChildScope()
    var loginClient: LoginClient? = null
    var client: ModelClient? = null
    var providerManager: ProviderManager? = null
    var remoteService: RemoteMcpService? = null
    var manager: McpManagerImpl? = null
    var storage: CloudStorage? = null
    var failure: Throwable? = null
    try {
        val onRevoked = authRevocationPublisher(sharedRedis, config.commandAdmissionNamespace)
        val tokenStore = PostgresAuthTokenStore(database, onRevoked = onRevoked)
        val environmentStore = PostgresEnvironmentStore(database, onRevoked = onRevoked)
        val unified = PostgresUnifiedSettingsStore.open(database, sharedRedis, config.commandAdmissionNamespace, BackendSettings(
            toolRouting = ToolRoutingSettings(), contextSources = AgentContextSourceSettings(),
            newSession = KodexNewSessionSettings(), sessionTitle = SessionTitleSettings(), mcpServers = emptyMap(),
        ))
        val login = OpenAiLoginClient().also { loginClient = it }
        val api = createClient().also { client = it }
        val providers = ProviderManager(
            owner, PostgresProviderStore(database), unified, login, api,
        ).also { providerManager = it; it.start() }
        owner.launch { unified.observeRevisions() }
        val oauth = ProviderOAuth(providers, login)
        val mcpOAuth = owner.DefaultMcpOAuthClient()
        val configurations = BackendMcpConfigurationStore(unified)
        val remote = owner.remoteMcpService(unified.settings, configurations, mcpOAuth, environmentBridge.stdio, unified.mcpRefresh)
            .also { remoteService = it }
        val mcp = owner.McpManagerImpl(store = configurations, service = remote, loginPreparer = mcpOAuth).also { manager = it }
        val mcpLogin = McpLogin(mcp, mcpOAuth)
        val edits = CloudSettingsEdits(unified, mcp, remote, environmentStore::isMcpStdioEnvironmentAvailable)
        owner.launch(start = CoroutineStart.UNDISPATCHED) {
            var previous = unified.settings.value.mcpServers
            unified.settings.collect { next ->
                for ((name, configBefore) in previous) {
                    val old = configBefore as? McpServerConfiguration.StreamableHttp ?: continue
                    if (old.oauth == null) continue
                    val current = next.mcpServers[name] as? McpServerConfiguration.StreamableHttp
                    if (current?.oauth == null || current.url != old.url) oauth.attempts?.cancelTarget(OAuthTarget.Mcp(name))
                }
                previous = next.mcpServers
            }
        }
        val dependencies = KodexAgentDependencies(
            client = api,
            modelCatalog = providers.catalog.asDefaultModelCatalogStore(),
            contextSettings = unified.settings.map { ContextSnapshot(it.contextSources) }
                .stateIn(owner, SharingStarted.Eagerly, ContextSnapshot(unified.settings.value.contextSources)),
            clock = Clock.System,
            turnStore = turnStore,
            providerResolver = { providers.execution.resolveLlmExecutionTarget(it) },
            geminiProviderResolver = providers.execution::resolveGeminiExecutionTarget,
            resolveResponses = providers.execution::resolveResponses,
            modelResolver = { id, model -> providers.execution.resolveModel(id, model) },
        )
        val shellStore = PostgresEnvironmentShellStore(database, dependencies.clock)
        val dispatcher = database.ioDispatcher
        val acpConfigStore = PostgresAcpClientConfigStore(database.jdbcDataSource)
        lateinit var sessionStore: PostgresKodexSessionRepository
        val persistenceScope = CoroutineScope(
            owner.coroutineContext.minusKey(Job) + SupervisorJob() +
                (CloudTelemetry.active()?.turnObserver ?: kotlin.coroutines.EmptyCoroutineContext),
        )
        val acpEnvironments = HubAcpEnvironmentBridgeProvider(environmentBridge::currentMount)
        val acpUsage = AcpAccountUsageStore(persistenceScope, acpConfigStore::getClientConfig, HubAcpEnvironmentUsagePort(
            environmentBridge.getEnvironmentsFlow(), environmentBridge::currentMount, { environmentBridge.currentHub()?.usageProbe },
        ))
        val acpClientConfigService = AcpClientConfigService(persistenceScope, acpConfigStore, acpEnvironments, acpUsage)
        val storageForAgent: suspend (AgentId) -> PostgresAgentStorage = { agentId ->
            sessionStore.openAgentStorage(agentId) {} ?: throw NoSuchElementException("Agent $agentId does not exist.")
        }
        val loadAgentPath: suspend (AgentId) -> List<Int> = { agentId ->
            val agent = checkNotNull(sessionStore.getAgentRecord(agentId)) { "Missing agent $agentId." }
            sessionStore.getAgentAncestry(agent).map { it.value }
        }
        val shellCatalog = ShellCatalogService(shellStore, shellProbe(environmentBridge::currentHub))
        val acpBridges = DefaultAcpBridgeRegistry(
            persistenceScope, acpClientConfigService, acpEnvironments, storageForAgent,
            injectKodexSystemPrompt = config.injectKodexSystemPrompt,
            loadAgentPath = loadAgentPath,
        )
        val effectiveDependencies = environmentBridge.wrapDependencies(
            dependencies, acpBridges, loadAgentPath = loadAgentPath,
            readAgentState = { sessionStore.readAgentState(it) },
            shellCatalog = shellCatalog,
        )
        val persistence = openCloudStorage(
            persistenceScope, database, effectiveDependencies, checkAdmission, dispatcher, sharedRedis,
            environments = { environmentBridge.currentHub()?.channel?.inventory?.environmentsFlow?.value.orEmpty() },
            environmentChanges = environmentBridge.getEnvironmentsFlow(),
            acpClientConfigService = acpClientConfigService, acpUsage = acpUsage, acpBridges = acpBridges,
            executionReconfigureHooks = CloudExecutionReconfigureHooks(
                CloudExecutionTargetValidator(
                    environmentBridge, acpClientConfigService::getClientConfig,
                    resolveResponses = { previous, patch -> effectiveDependencies.resolveResponses?.invoke(previous, patch) },
                    resolveGemini = { config ->
                        config.takeIf {
                            effectiveDependencies.geminiProviderResolver?.invoke(it.providerId)
                                ?.baseModels?.any { model -> model.slug == it.model } == true
                        }
                    },
                ),
                environmentBridge,
                acpBridges,
            ),
            streamPublisher = turnStreaming,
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
        val controls = AgentControlSubmission(agents = repository, store = turnStore, checkAdmission = persistence::ensureAdmission)
        val caller = CallerContextPort {
            currentCoroutineContext()[AuthenticatedAgentCaller]?.let { AuthenticatedCaller(it.agentId, it.invocationId) }
        }
        val notifications = MutableSharedFlow<Notification>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val environments = suspend { admission.read { environmentBridge.getEnvironments() } }
        val sessions = SessionOperations(
            repository, invocations,
            creation = AgentCreationResolver(
                defaults = { unified.settings.value.newSession },
                resolveCatalog = providers.execution::resolveCreationCatalog,
                acpClientLookup = AcpClientConfigLookup(acpClientConfigService::getClientConfig),
                environments = environments,
                cwdValidator = CwdValidatorPort { id, query ->
                    admission.read { EnvironmentFileSystem.validateDirectory(environmentBridge.currentHub()?.channel, id, query) }
                },
            ),
            modelsForProvider = providers.execution::modelsForProvider,
            catalogChanges = persistence.unifiedSessionCatalogNonce,
            checkAdmission = persistence::ensureAdmission,
            titleGeneration = SessionTitleGenerationConfig(
                owner, turnStore::listControlsWithVersion, { unified.settings.value.sessionTitle },
                OpenAiSessionTitleGenerator(api, targetResolver = providers.execution::resolveSessionTitleTarget),
            ),
        )
        val heads = turnStore.asTimelineHeadBus()
        val agent = AgentControlOperations(
            repository, turnStore, controls, streamingReader, invocations, caller, acpBridges, persistence::ensureAdmission,
            environments = environments, headBus = heads, sessionTitles = sessions,
        )
        val asks = AskOperations(repository, heads, invocations, caller, checkAdmission = persistence::ensureAdmission) {
            notifications.tryEmit(it)
        }
        persistence.startScheduleRunner()
        coroutineScope {
            val monitor = launch(start = CoroutineStart.UNDISPATCHED) { throw persistence.runnerFailure.await() }
            try {
                require(protocolVersion.isNotBlank()) { "Business protocol version is required." }
                controls.observeEnqueue = CloudTelemetry.active()?.controlObserver
                val trustedProxies = validateTransportConfig(config)
                val commandAdmission = CloudCommandAdmission(sharedRedis, config.commandAdmissionNamespace)
                val cliAssetService = CloudCliAssetService(
                    cliAssetsDir = config.cliAssetsDir?.let(::File),
                    releaseBaseUrl = config.cliReleaseBaseUrl,
                    version = CloudBackendBuildInfo.version,
                )
                val webAssets = withContext(Dispatchers.IO) { CloudWebAssetIndex.load(config) }
                val configureConnector = cloudBackendConnector(config)
                val namespace = config.commandAdmissionNamespace
                val bus = sharedRedis.bus
                val adminStore = PostgresAdminUserStore(database, onRevoked = onRevoked)
                val bootstrapCode = withContext(database.ioDispatcher) {
                    if (adminStore.read() == null) randomUrlSafeToken(24) else null
                }

                val resolvedBackendUrl = AtomicReference(config.publicBaseUrl?.trimEnd('/').orEmpty())
                val effectiveRegistry = AgentCliCredentialRegistry(RedisAgentCliCredentialStore(sharedRedis, namespace), java.util.UUID.randomUUID().toString())
                val activeHub = EnvironmentConnectionHub(
                    tokenStore = tokenStore,
                    environments = environmentStore,
                    shells = shellStore,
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
                    clock = activeHub.clock,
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
                        true
                    } else {
                        true
                    }
                }

                val backgroundScope = supervisorChildScope()
                // Only a lost environment connection is generation-wide. One ACP process exit is handled by its transport.
                activeHub.channel.onAcpEnvironmentDisconnected = acpBridges::onEnvironmentDisconnected
                val attachmentPolicy = WaitAttachmentPolicy()
                val attachmentStore = EventAwaitAttachmentStore(database, attachmentPolicy)
                val sharedListenHub = persistence.listenHub
                val terminalEvents = PostgresTerminalEvents(database, sharedListenHub.dynamicEventWakeups)
                val terminalOperations = activeHub.terminalService(environmentTerminalStore, terminalEvents)
                val cliDrain = CliDrain()
                val businessSubscriptions = CloudBusinessSubscriptions(backgroundScope, config)
                val businessAuthentication = CloudBusinessAuthentication(
                    protocolVersion, config, trustedProxies, database, tokenStore, effectiveRegistry, activeHub, turnStore,
                    acpBridges, environmentTerminalStore,
                )
                val oauthAttemptStore = PostgresOAuthAttemptStore(
                    database, oauth, mcpLogin, config.publicBaseUrl ?: "http://localhost:${config.port}",
                    sharedRedis, config.commandAdmissionNamespace, persistence::ensureAdmission,
                )
                val cliBackend = CloudCliBackend(
                    admission, sessions, persistence.scheduleService, providers, unified, edits, acpClientConfigService,
                    acpUsage, shellCatalog, mcp, mcpLogin, agent, asks, repository, remote, api,
                    turnStore, terminalOperations, environmentConnectStore, oauth,
                    resolvedBackendUrl::get, activeHub.clock,
                    environmentBridge,
                )
                val cliMedia = CliMediaGateway(cliBackend, DaemonCliMediaFiles(activeHub.channel))
                val cliEngine = createCliCoreEngine(cliBackend, media = cliMedia, configureStreaming = {
                    val waits = CliEventWaits(
                        attachmentStore, turnStore, cliDrain.draining, sharedListenHub.dynamicEventWakeups,
                        attachmentPolicy.heartbeatLease, acpBridges = acpBridges,
                        isAcpRunner = { cliBackend.readAgentSnapshot(it).settings.runner is AgentRunnerSettings.Acp },
                    )
                    registerCliEventAwaitCommand(waits)
                    registerCliTerminalFollowCommand(environmentTerminalStore)
                    val askWaits = AskWaits(asks, attachmentStore) { storage, questions, principal, invocation, handle, epoch ->
                        attachmentStore.createAskUserWithCreatorWait(
                            storage as? AskAttachmentWriter ?: io.github.stream29.kodex.backend.http.rejectBusiness(BusinessErrorCode.UNAVAILABLE),
                            questions, principal, invocation, handle, epoch,
                        )
                    }
                    registerCliAskWaitCommands(askWaits, waits) { globalOutcome { it() } }
                    registerCliOAuthCommands(cliBackend)
                    registerCliImageCommand(cliMedia) { agentId, arguments ->
                        if (agentId == null) admission.run {
                            val (target, model) = providers.execution.resolveImageClient() ?: throw globalRejection(
                                BusinessErrorCode.UNAVAILABLE, "No Image Generation provider is configured in Settings > Providers > Tool routing.",
                            )
                            api.generateImageForCli(arguments, imageModel = model, target = target)
                        } else sessions.withPersistedAgent(agentId) {
                            val (target, model) = providers.execution.resolveImageClient()
                                ?: throw AgentProviderUnavailable("No Image Generation provider is configured.")
                            api.generateImageForCli(arguments, imageModel = model, target = target)
                        }
                    }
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

                fun cloudAccess(call: ApplicationCall): CloudAccessOperations =
                    CloudAccessOperations(
                        tokenStore, auth,
                        connectStore = environmentConnectStore,
                        backendBaseUrl = resolveEffectiveOrigin(call, config, trustedProxies).effectivePublicBaseUrl,
                        rateLimitIp = clientIpRateLimitKey(call, trustedProxies),
                        onTokenRevoked = { tokenId ->
                            businessSubscriptions.revokeDevice(tokenId)
                            backgroundScope.launch(CoroutineName("device-token-revocation-close")) {
                                activeHub.channel.disconnectRevokedToken(tokenId)
                            }
                        },
                    )

                val engine = embeddedServer(
                    factory = Jetty,
                    configure = configureConnector,
                ) {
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
                            onBrowserSessionRevoked = { revokedSessionId ->
                                businessSubscriptions.revokeBrowser(revokedSessionId)
                            },
                            checkRedisReady = checkRedisReady,
                            checkTurnWakeupWorkerReady = effectiveCheckTurnWakeupWorkerReady,
                            webAssets = webAssets,
                            isDraining = { cliDrain.draining.isCompleted },
                        )

                        installCloudEnvironmentConnectRoutes(
                            config = config,
                            trustedProxies = trustedProxies,
                            connectStore = environmentConnectStore,
                            cliAssets = cliAssetService,
                        )

                        installCloudBusinessRoutes(businessAuthentication, businessSubscriptions, commandAdmission, access = ::cloudAccess) {
                            registerGlobalDomains(
                                admission, sessions, persistence.scheduleService, providers, unified, edits,
                                acpClientConfigService, acpUsage, shellCatalog,
                                mcp, mcpLogin, oauth, environmentConnectStore, environmentBridge, controls,
                                persistence.unifiedSessionCatalogNonce, persistence.catalog,
                            )
                            registerEnvironmentFileContent { activeHub }
                            registerAgentDomains(agent, sessions, asks)
                            registerOAuthDomains(oauth)
                            registerEnvironmentTerminalDomains(terminalOperations)
                        }
                        route(BusinessHttpPrefix) { installCloudCliRoute(businessAuthentication, cliEngine, protocolVersion, cliDrain) }

                        route(AgentConnectWebSocketPath) {
                            install(NoStoreHeadersPlugin)
                            authenticate(AgentBearerAuth) {
                                webSocket {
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

                var primaryError: Throwable? = null
                var turnWorkerScope: CoroutineScope? = null
                var turnExecutionScope: CoroutineScope? = null
                var attachmentSweepJob: Job? = null
                var waitConsumer: DynamicEventWaitConsumer? = null
                var outboxWorker: WakeupOutboxWorker? = null
                var terminalBridgeJob: Job? = null
                var unclosedTurnScannerJob: Job? = null
                val notificationHookDispatcher = CloudNotificationHookDispatcher(
                    parentScope = this,
                    hooksProvider = { unified.current.backend.hooks },
                    agents = repository,
                    hub = activeHub,
                    notifications = notifications,
                )
                turnStreaming.setHookSink { notificationHookDispatcher.submit(it) }
                try {
                    // Register in-process bounded notification hook dispatcher BEFORE readiness (§2.3.4).
                    notificationHookDispatcher.start()
                    backgroundScope.launch(CoroutineName("cloud-auth-prune")) { tokenStore.runExpiryCleanup() }
                    attachmentSweepJob = backgroundScope.launch {
                        val wakeups = sharedListenHub.dynamicEventWakeups
                        while (isActive) {
                            try {
                                attachmentStore.sweepAttachmentsAndRetention(turnStore, onAskCancelled = { agentId, head ->
                                    turnStore.publishHead(agentId, head)
                                })
                            } catch (failure: Exception) {
                                currentCoroutineContext().ensureActive()
                                serverLogger.warn(failure) { "Wait attachment sweep failed; retrying." }
                            }
                            withTimeoutOrNull(1.seconds) { wakeups.first() }
                        }
                    }
                    waitConsumer = DynamicEventWaitConsumer(
                        acpControlEncoder = ::defaultAcpControlEncoder,
                        database = database,
                        scope = backgroundScope,
                        wakeups = sharedListenHub.dynamicEventWakeups,
                        schedulerDeadLetters = persistence.schedulerDeadLetters,
                        inspectOrphanWait = { inspectOrphanWait(database, turnStore, it) },
                        onUnconsumedResolvedWait = { unconsumed ->
                            formatUnconsumedWaitAlert(unconsumed)?.let { message -> serverLogger.error { message } }
                        },
                    )
                    val outboxAdmissionWindowMs = minOf(30_000L, (turnStore.deduplicationTtlMs / 2L).coerceAtLeast(1L))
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
                    if (bootstrapCode != null) {
                        serverLogger.warn { "No administrator is configured. One-time browser setup code: $bootstrapCode" }
                    }
                    val boundPort = engine.engine.resolvedConnectors().single().port
                    if (resolvedBackendUrl.get().isEmpty()) {
                        val scheme = if (config.tls != null) "https" else "http"
                        resolvedBackendUrl.set("$scheme://${config.host}:$boundPort")
                    }
                    backgroundScope.launch(CoroutineName("cloud-environment-directory")) {
                        activeHub.channel.inventory.observeEnvironmentDirectory()
                    }
                    backgroundScope.launch(CoroutineName("cloud-auth-reverify")) {
                        monitorAuthRevocations(
                            { recheck -> listenForAuthRevocations(bus, namespace, recheck) },
                            config.authReverifyIntervalMs, activeHub.channel::reverifyActiveConnections,
                        ) {
                            businessSubscriptions.reverifyActive()
                            serverLogger.debug { "business SSE capacity ${businessSubscriptions.snapshot()}" }
                        }
                    }
                    terminalBridgeJob = environmentTerminalStore.startLeaseReaper(backgroundScope, terminalEvents, database) { env, ref ->
                        activeHub.dispatchTerminalKill(env, ref)
                    }
                    unclosedTurnScannerJob = startUnclosedTurnFallbackScanner(backgroundScope, database, turnStore)
                    val activeTurnWatchdog = run {
                        val workerScope = supervisorChildScope().also { turnWorkerScope = it }
                        // Explicitly joined below: server cancellation must stop consumers before cancelling turns.
                        val turnScope = CoroutineScope(
                            coroutineContext + SupervisorJob() + CoroutineName("cloud-turn-execution") +
                                (CloudTelemetry.active()?.turnObserver ?: EmptyCoroutineContext),
                        )
                            .also { turnExecutionScope = it }
                        startCloudTurnWorkers(
                            workerScope = workerScope,
                            turnScope = turnScope,
                            config = config,
                            database = database,
                            repository = repository,
                            turnStore = turnStore,
                            turnWakeupSource = turnWakeupSource,
                            activeWakeupWorkerRef = activeWakeupWorkerRef,
                            enableTurnWakeupWorker = enableTurnWakeupWorker,
                            enableTurnWatchdog = enableTurnWatchdog,
                        )
                    }
                    block(
                        CloudBackendHandle(
                            boundPort = boundPort,
                            isTls = config.tls != null,
                            backendInstanceId = activeHub.channel.backendInstanceId,
                            environmentHub = activeHub,
                            turnWatchdog = activeTurnWatchdog,
                            agentCliRegistry = effectiveRegistry,
                        ),
                    )
                } catch (failure: Throwable) {
                    primaryError = failure
                    throw failure
                } finally {
                    try {
                        withContext(NonCancellable) {
                            cliDrain.drain()
                            businessSubscriptions.stop()
                            try {
                                try {
                                    var stopError: Throwable? = null
                                    suspend fun stopStep(step: suspend () -> Unit) {
                                        try {
                                            step()
                                        } catch (error: Throwable) {
                                            if (stopError == null) stopError = error else stopError.addSuppressed(error)
                                        }
                                    }
                                    stopStep { turnWorkerScope?.cancelAndJoin() }
                                    stopStep { turnExecutionScope?.cancelAndJoin() }
                                    stopStep { attachmentSweepJob?.cancelJobAndJoin() }
                                    stopStep { waitConsumer?.closeAndJoin() }
                                    stopStep { outboxWorker?.closeAndJoin() }
                                    stopStep { terminalBridgeJob?.cancelJobAndJoin() }
                                    stopStep { unclosedTurnScannerJob?.cancelJobAndJoin() }
                                    stopStep { backgroundScope.cancelAndJoin() }
                                    stopStep { persistence.shutdownSessions() }
                                    stopError?.let { throw it }
                                } finally {
                                    effectiveRegistry.setRevocationListener(null)
                                    runCatching { effectiveRegistry.revokeOwnedEphemeral(effectiveRegistry.replicaId) }
                                        .onFailure { serverLogger.warn(it) { "Failed to revoke this replica's ephemeral CLI credentials." } }
                                    runCatching { turnStreaming.setHookSink(null) }
                                    runCatching { notificationHookDispatcher.closeAndJoin() }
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
                        }
                    } catch (cleanup: Throwable) {
                        if (primaryError == null) throw cleanup else primaryError.addSuppressed(cleanup)
                    }
                }
            } finally {
                monitor.cancel()
            }
        }
    } catch (error: Throwable) {
        failure = error
        throw error
    } finally {
        closeBackendResources(failure, { storage?.closeAndDrain() }, { manager?.close() }, { remoteService?.close() },
            { providerManager?.close() }, { owner.cancelAndJoin() }, { client?.close() }, { loginClient?.close() })
    }
}

private data class ContextSnapshot(override val sources: AgentContextSourceSettings) : AgentContextSettings


internal fun formatUnconsumedWaitAlert(wait: UnconsumedResolvedWait): String? {
    if (wait.hasLiveOutboxRow) return null
    val issue = if (wait.deadLetterError != null) "dead-lettered outbox" else "orphaned or uncertain delivery"
    return "Unconsumed resolved managed wait ($issue) awaitId=${wait.awaitId.value} " +
        "agentId=${wait.agentId.value} mode=${wait.mode.wireName} hasRetryIssued=${wait.hasRetryIssued} " +
        "deadLetterError=${wait.deadLetterError} diagnosticReason=${wait.diagnosticReason}"
}

internal suspend fun inspectUnconsumedWaitEvidence(
    wait: UnconsumedResolvedWait,
    readQueue: suspend () -> RawControlsSnapshot,
    hasAdmissionRecord: suspend (String) -> Boolean,
    originalRowId: suspend () -> Long?,
): OrphanWaitEvidence {
    val initial = waitDeliveryCommandId(wait.awaitId)
    val snapshot = readQueue()
    var queued = false
    for (entry in snapshot.entries) {
        if (entry !is QueuedControlEntry.Valid) return OrphanWaitEvidence.Uncertain
        // The queue codec unwraps sealed winners; a matching command string alone is not evidence.
        val control = entry.control
        val id = control.commandId
        if (id != initial) {
            val retry = parseWaitRetryCommandIdOrNull(id) ?: continue
            if (retry.first != wait.awaitId) continue
            val original = originalRowId()
            if (original != null && retry.second != original || original == null && wait.hasRetryIssued) {
                return OrphanWaitEvidence.Uncertain
            }
        }
        val matches = when (control) {
            is TurnControl.BuiltinAwaitEvent -> wait.mode == EventWaitMode.Builtin && control.awaitId == wait.awaitId
            is TurnControl.AcpAwaitEvent -> wait.mode == EventWaitMode.Acp && control.awaitId == wait.awaitId
            else -> false
        }
        if (!matches) return OrphanWaitEvidence.Uncertain
        queued = true
    }
    if (!queued) {
        // Admission proves past enqueueing only. A missing key may simply have expired.
        val admitted = hasAdmissionRecord(initial) ||
            originalRowId()?.let { hasAdmissionRecord(waitRetryCommandId(wait.awaitId, it)) } == true
        serverLogger.debug { "Wait absent from queue awaitId=${wait.awaitId.value} hasAdmissionRecord=$admitted" }
    }
    if (readQueue().version != snapshot.version) return OrphanWaitEvidence.Uncertain
    return if (queued) OrphanWaitEvidence.StillInQueueOrAdmitted else OrphanWaitEvidence.Uncertain
}

internal suspend fun inspectOrphanWait(
    database: PostgresDatabase,
    store: TurnStore,
    wait: UnconsumedResolvedWait,
): OrphanWaitEvidence {
    val initial = waitDeliveryCommandId(wait.awaitId)
    try {
        return inspectUnconsumedWaitEvidence(
            wait = wait,
            readQueue = { store.listRawControlsWithVersion(wait.agentId) },
            hasAdmissionRecord = { store.hasAdmissionRecord(wait.agentId, ControlDeduplicationScope.System, it) },
        ) {
        // A derived retry retains the original row until W is consumed, even after the retry is ACKed.
        database.suspendTransaction {
            (connection.connection as Connection).prepareStatement(
                "SELECT id FROM pg_wakeup_outbox WHERE agent_id = ? AND command_id = ?",
            ).use { stmt ->
                stmt.setInt(1, wait.agentId.value)
                stmt.setString(2, initial)
                stmt.executeQuery().use { if (it.next()) it.getLong(1) else null }
            }
        }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        serverLogger.warn(failure) { "Cannot establish delivery evidence for wait ${wait.awaitId.value}." }
        return OrphanWaitEvidence.Uncertain
    }
}

private fun startUnclosedTurnFallbackScanner(
    scope: CoroutineScope,
    database: PostgresDatabase,
    turnStore: TurnStore,
): Job = scope.launch(CoroutineName("cloud-unclosed-turn-scanner")) {
    while (isActive) {
        delay(UnclosedTurnScanInterval)
        try {
            reconcileUnclosedTurnsOnce(database, turnStore)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            serverLogger.warn(failure) { "Periodic unclosed-turn reconciliation sweep failed." }
        }
    }
}

internal suspend fun reconcileUnclosedTurnsOnce(
    database: PostgresDatabase,
    turnStore: TurnStore,
    batchLimit: Int = UnclosedTurnScanBatchLimit,
): Int {
    require(batchLimit > 0)
    var cursor: AgentId? = null
    var sealed = 0
    do {
        val page = database.scanUnclosedTurnAgents(limit = batchLimit, afterAgentId = cursor)
        if (page.isEmpty()) break
        cursor = page.last().agentId
        for (row in page) {
            if (reconcileUnclosedTurn(database, turnStore, row.agentId, row.turnClock)) sealed++
        }
    } while (page.size == batchLimit)
    return sealed
}

private suspend fun reconcileUnclosedTurn(
    database: PostgresDatabase,
    turnStore: TurnStore,
    agentId: AgentId,
    turnClock: io.github.stream29.kodex.agentstorage.contract.TurnClock,
): Boolean {
    currentCoroutineContext().ensureActive()
    return try {
        val recovery = turnStore.inspectTurnRecoveryState(agentId)
        // Watchdog owns active claims and retained expired/cancelling states.
        if (recovery.liveTurn != null || recovery.retainedState != null || recovery.hasActiveClaim) {
            false
        } else {
            database.settleAgentStop(agentId, turnClock)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        serverLogger.warn(failure) {
            "Failed to reconcile unclosed turn agent=${agentId.value} turn=${turnClock.value}; will retry."
        }
        false
    }
}

private fun startCloudTurnWorkers(
    workerScope: CoroutineScope,
    turnScope: CoroutineScope,
    config: CloudBackendServerConfig,
    database: PostgresDatabase,
    repository: KodexSessionRepository,
    turnStore: TurnStore,
    turnWakeupSource: TurnWakeupSource?,
    activeWakeupWorkerRef: AtomicReference<TurnWakeupWorker?>,
    enableTurnWakeupWorker: Boolean,
    enableTurnWatchdog: Boolean,
): TurnWatchdog {
    val watchdog = TurnWatchdog(
        turnStore = turnStore,
        inspectEntry = { entry -> sealAndInspectPostgresAgentSnapshot(database, entry) },
    )
    if (enableTurnWakeupWorker && turnWakeupSource != null) {
        val wakeupWorker = TurnWakeupWorker(
            source = turnWakeupSource,
            prefetch = config.turnWakeupPrefetch,
        ) { agentId ->
            handleCloudTurnWakeup(
                agentId = agentId,
                turnStore = turnStore,
                sessionRepository = repository,
                turnScope = turnScope,
            )
        }
        activeWakeupWorkerRef.set(wakeupWorker)
        workerScope.launch(CoroutineName("cloud-turn-wakeup-worker")) {
            try {
                wakeupWorker.run()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                serverLogger.error(failure) { "TurnWakeupWorker stopped unexpectedly." }
            }
        }
    }
    if (enableTurnWatchdog) {
        workerScope.launch(CoroutineName("cloud-turn-watchdog")) {
            try {
                watchdog.runLoop(config.turnWatchdogIntervalMs)
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (failure: Throwable) {
                serverLogger.error(failure) { "TurnWatchdog stopped unexpectedly." }
            }
        }
    }
    return watchdog
}
