@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpLlmProvider
import io.github.stream29.kodex.acp.backend.DefaultAcpBridgeRegistry
import io.github.stream29.kodex.acp.backend.HubAcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.HubAcpEnvironmentUsagePort
import io.github.stream29.kodex.agentcontext.contract.AgentContextSettings
import io.github.stream29.kodex.agentcontext.contract.AgentContextSourceSettings
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.*
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.SessionTitleGenerationResult
import io.github.stream29.kodex.agentsession.contract.SessionTitleGenerator
import io.github.stream29.kodex.agentsession.contract.getAgentAncestry
import io.github.stream29.kodex.agentsession.contract.sanitizeGeneratedSessionTitle
import io.github.stream29.kodex.agentsession.contract.truncateSessionTitleInput
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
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
import io.github.stream29.kodex.app.cloudbackend.cli.core.installCloudCliRoute
import io.github.stream29.kodex.app.settings.contract.ToolRoutingSettings
import io.github.stream29.kodex.auth.AgentPrincipal
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.auth.AuthenticatedAgentCaller
import io.github.stream29.kodex.auth.monitorAuthRevocations
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.globalRejection
import io.github.stream29.kodex.cli.server.core.CliMediaGateway
import io.github.stream29.kodex.cli.server.core.DaemonCliMediaFiles
import io.github.stream29.kodex.cli.server.core.createCliCoreEngine
import io.github.stream29.kodex.cli.server.streaming.CliEventWaits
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
import io.github.stream29.kodex.environment.host.EnvironmentFileSystem
import io.github.stream29.kodex.environment.host.OnEnvironmentRevoked
import io.github.stream29.kodex.environment.host.OnShellsDiscovered
import io.github.stream29.kodex.environment.host.runAgentWebSocketSession
import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.eventbus.postgres.AskAttachmentWriter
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
import io.github.stream29.kodex.provider.OpenAiTitleResult
import io.github.stream29.kodex.provider.ProviderManager
import io.github.stream29.kodex.provider.ProviderOAuth
import io.github.stream29.kodex.provider.generateImageForCli
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.shell.ShellCatalogService
import io.github.stream29.kodex.shell.withDetectedShells
import io.github.stream29.kodex.terminal.TerminalService
import io.github.stream29.kodex.terminal.TerminalShellPort
import io.github.stream29.kodex.tool.requestuserinput.AskWaits
import io.github.stream29.kodex.tool.spawnterminal.SpawnTerminalTools
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.redis.RedisIpAttemptLimiter
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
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
    private var loginClient: LoginClient? = null
    private var client: ModelClient? = null
    private var providerManager: ProviderManager? = null
    private var remoteService: RemoteMcpService? = null
    private var manager: McpManagerImpl? = null
    private var storage: CloudStorage? = null

    suspend fun close(failure: Throwable?) {
        closeBackendResources(failure, { storage?.closeAndDrain() }, { manager?.close() }, { remoteService?.close() },
            { providerManager?.close() }, { owner.cancelAndJoin() }, { client?.close() }, { loginClient?.close() })
    }

    suspend fun <R> assemble(block: suspend CoroutineScope.(CloudBackendHandle) -> R): R {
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
        val shellStore = PostgresEnvironmentShellStore(database, Clock.System)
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
        // Agent runtime borrows the same session, ACP, shell and environment adapters as HTTP and CLI.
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
            loadAgentPath = loadAgentPath,
            readAgentState = { sessionStore.readAgentState(it) },
            availableShellsProvider = { readAvailableShellNames(shellCatalog, it) },
            additionalToolSpecs = listOf(SpawnTerminalTools.spec),
            toolSetFactory = { storage, deps, invocation -> environmentBridge.createRemoteToolSet(storage, invocation, deps.clock) },
            acpProviderFactory = { id, _, _, _ -> AcpLlmProvider(agentId = id, registry = acpBridges) },
            remoteContextProvider = environmentBridge::provideRemoteContext,
        )
        val persistence = openCloudStorage(
            persistenceScope, database, dependencies, checkAdmission, sharedRedis,
            environments = { environmentBridge.currentHub()?.channel?.inventory?.environmentsFlow?.value.orEmpty() },
            environmentChanges = environmentBridge.getEnvironmentsFlow(),
            acpClientConfigService = acpClientConfigService, acpUsage = acpUsage, acpBridges = acpBridges,
            executionReconfigureHooks = CloudExecutionReconfigureHooks(
                CloudExecutionTargetValidator(
                    environmentBridge, acpClientConfigService::getClientConfig,
                    resolveResponses = { previous, patch -> dependencies.resolveResponses?.invoke(previous, patch) },
                    resolveGemini = { config ->
                        config.takeIf {
                            dependencies.geminiProviderResolver?.invoke(it.providerId)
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
        // Session repository implements AgentControlTargetPort; PostgresDatabase supplies agentLocks.
        val controls = AgentControlSubmission(agents = repository, store = turnStore, checkAdmission = persistence::ensureAdmission)
        val caller = CallerContextPort {
            currentCoroutineContext()[AuthenticatedAgentCaller]?.let { AuthenticatedCaller(it.agentId, it.invocationId) }
        }
        val notifications = MutableSharedFlow<Notification>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        val environments = suspend { admission.read { environmentBridge.getEnvironments() } }
        val titles = OpenAiSessionTitleGenerator(api, providers.execution::resolveSessionTitleTarget)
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
                SessionTitleGenerator { text, model, effort ->
                    when (val result = titles.generateTitle(truncateSessionTitleInput(text), model, effort)) {
                        is OpenAiTitleResult.Rejected -> SessionTitleGenerationResult.Rejected(result.reason)
                        is OpenAiTitleResult.Generated -> sanitizeGeneratedSessionTitle(result.title)
                            ?.let { SessionTitleGenerationResult.Generated(it) }
                            ?: SessionTitleGenerationResult.Rejected("The generated title was invalid after normalization.")
                    }
                },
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
        return coroutineScope {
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
                val environmentAuth = CloudEnvironmentAuth(sharedRedis, tokenStore, namespace)
                val activeHub = EnvironmentConnectionHub(
                    auth = environmentAuth,
                    injector = CloudEnvironmentInjector(effectiveRegistry, config.environmentHub, resolvedBackendUrl::get, environmentAuth),
                    // Hello already holds the admission lock on the store dispatcher. Use the synchronous shell transition.
                    onShellsDiscovered = OnShellsDiscovered { id, detected, default ->
                        shellStore.updateBlocking(id) { it.withDetectedShells(detected, default) }
                    },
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
                    }
                    true
                }

                val backgroundScope = supervisorChildScope()
                // Only a lost environment connection is generation-wide. One ACP process exit is handled by its transport.
                activeHub.channel.onAcpEnvironmentDisconnected = acpBridges::onEnvironmentDisconnected
                val attachmentPolicy = WaitAttachmentPolicy()
                val attachmentStore = EventAwaitAttachmentStore(database, attachmentPolicy)
                val sharedListenHub = persistence.listenHub
                val terminalEvents = PostgresTerminalEvents(database, sharedListenHub.dynamicEventWakeups)
                val terminalOperations = TerminalService(
                    HubTerminalEnvironment(activeHub), TerminalShellPort(shellCatalog.resolver::lowerLaunch),
                    environmentTerminalStore, terminalEvents,
                )
                val cliDrain = CliDrain()
                val businessSubscriptions = CloudBusinessSubscriptions(backgroundScope, config)
                val businessAuthentication = CloudBusinessAuthentication(
                    protocolVersion, config, trustedProxies, database, tokenStore, effectiveRegistry,
                    CloudAgentCliHostLiveness(database, activeHub::activeGeneration, turnStore, acpBridges, environmentTerminalStore),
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
                            onBrowserSessionRevoked = { businessSubscriptions.revokeBrowser(it) },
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

                        route(BusinessHttpPrefix) {
                            val business = CloudBusinessRoutes(this, businessAuthentication, businessSubscriptions, commandAdmission)
                            business.registerAccountAccessDomains(auth, tokenStore, environmentConnectStore, config, trustedProxies) { id ->
                                businessSubscriptions.revokeDevice(id)
                                backgroundScope.launch(CoroutineName("device-token-revocation-close")) {
                                    activeHub.channel.disconnectRevokedToken(id)
                                }
                            }
                            business.registerGlobalDomains(
                                admission, sessions, persistence.scheduleService, providers, unified, edits,
                                acpClientConfigService, acpUsage, shellCatalog,
                                mcp, mcpLogin, oauth, environmentConnectStore, environmentBridge,
                                controls.observeTurnErrors(), { environmentBridge.reportFrontendError(unified, it) },
                                persistence.unifiedSessionCatalogNonce, persistence.catalog,
                            )
                            business.registerEnvironmentFileContent { activeHub }
                            business.registerAgentDomains(agent, sessions, asks)
                            business.registerOAuthDomains(oauth)
                            business.registerEnvironmentTerminalDomains(terminalOperations)
                            installCloudCliRoute(businessAuthentication, cliEngine, protocolVersion, cliDrain)
                        }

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
                    executeHook = activeHub::executeBackendHook,
                    notifications = notifications,
                )
                // SSE errors lack the revert clock. Dispatch only the originating turn event to avoid replica duplicates.
                turnStreaming.setHookSink { notificationHookDispatcher.submit(it) }
                serveCloudBackend(start = {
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
                    // The worker uses its TurnStore-backed WakeupControlSink.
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
                        startCloudTurnWorkers(workerScope, turnScope, repository, activeWakeupWorkerRef)
                    }
                    CloudBackendHandle(boundPort, config.tls != null, activeHub.channel.backendInstanceId,
                        activeHub, activeTurnWatchdog, effectiveRegistry)
                }, stop = {
                    cliDrain.drain()
                    businessSubscriptions.stop()
                    try {
                        try {
                            closeBackendResources(null,
                                { turnWorkerScope?.cancelAndJoin() }, { turnExecutionScope?.cancelAndJoin() },
                                { attachmentSweepJob?.cancelJobAndJoin() }, { waitConsumer?.closeAndJoin() },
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
        val watchdog = TurnWatchdog(turnStore = turnStore, inspectEntry = { sealAndInspectPostgresAgentSnapshot(database, it) })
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
