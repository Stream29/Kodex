@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.utils.redis.SharedRedisClient

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpSessionService
import io.github.stream29.kodex.acp.backend.AcpSqlQueryService
import io.github.stream29.kodex.acp.backend.DefaultAcpRedisKeyPrefix
import io.github.stream29.kodex.acp.backend.InMemoryAcpHotStateBacking
import io.github.stream29.kodex.acp.backend.InMemoryAcpStore
import io.github.stream29.kodex.acp.backend.PostgresAcpStore
import io.github.stream29.kodex.acp.backend.RedisAcpHotStateBacking
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentruntime.contract.AgentResumeNotAdmittedException
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.TurnWakeupSource
import io.github.stream29.kodex.agentturn.core.TurnWakeupWorker
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.CloudAccessOperations
import io.github.stream29.kodex.rpc.server.RpcCallerIdentity
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.server.application.install
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.netty.Netty
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.merge
import java.io.File
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.seconds

private val serverLogger = KotlinLogging.logger {}

/**
 * Starts the Ktor Netty Cloud Backend server serving static pre-compressed Wasm assets,
 * health/readiness probes, role-scoped device-token / cookie authentication, HTTP/SSE
 * business routes (`/api/...`), retired `/rpc/v1` stub, Environment Agent execution control
 * WebSocket (`/agent/v1/connect`), and Cloud OAuth callback endpoints, and stops it cleanly
 * when [block] completes. An owning caller can use [drainSessionsOnShutdown] to cancel
 * session-owned work after Turn workers stop, while environment connections are still available.
 */
public suspend fun <R> withCloudBackendServer(
    config: CloudBackendServerConfig,
    database: PostgresDatabase,
    tokenStore: PostgresDeviceTokenStore,
    services: BackendServices,
    oauthCallbackHub: CloudOAuthCallbackHub,
    checkRedisReady: suspend () -> Boolean,
    checkTurnWakeupWorkerReady: (suspend () -> Boolean)? = null,
    environmentHub: EnvironmentConnectionHub? = null,
    environmentBridge: CloudEnvironmentRuntimeBridge? = null,
    agentCliRegistry: AgentCliCredentialRegistry? = null,
    turnStore: TurnStore? = null,
    turnWakeupSource: TurnWakeupSource? = null,
    enableTurnWakeupWorker: Boolean = true,
    enableTurnWatchdog: Boolean = true,
    sharedRedis: SharedRedisClient? = null,
    drainSessionsOnShutdown: suspend () -> Unit = {},
    block: suspend CoroutineScope.(CloudBackendHandle) -> R,
): R = coroutineScope {
    val trustedProxies = validateTransportConfig(config)
    val acpDataSource = if (config.acpInMemory) null else CloudAcpDataSource(database)
    val acpStore = if (acpDataSource == null) InMemoryAcpStore() else {
        PostgresAcpStore(acpDataSource).also { withContext(database.ioDispatcher) { it.ensureSchema() } }
    }
    val acpSql = acpDataSource?.let(::AcpSqlQueryService)
    val commandAdmission = CloudCommandAdmission(sharedRedis, config.commandAdmissionNamespace)
    val oauthAttemptStore = RedisOAuthAttemptStore(sharedRedis, namespace = config.commandAdmissionNamespace)
    val environmentConnectStore = CloudEnvironmentConnectStore(
        sharedRedis = sharedRedis,
        tokenStore = tokenStore,
        namespace = config.commandAdmissionNamespace,
    )
    val cliAssetService = CloudCliAssetService(
        cliAssetsDir = config.cliAssetsDir?.let(::File),
        releaseBaseUrl = config.cliReleaseBaseUrl,
    )
    val activeTextStore = sharedRedis?.let {
        RedisActiveTextStore(it, keyPrefix = "${config.turnKeyPrefix.trimEnd(':')}:active-text")
    }
    val loadedTls = config.tls?.let(::loadPemKeyStore)
    val adminStore = CloudAdminStore(database)
    val bootstrapCode = withContext(database.ioDispatcher) {
        if (adminStore.read() == null) randomUrlSafeToken(24) else null
    }
    val passwordAuth = CloudPasswordAuth(adminStore, bootstrapCode)

    var resolvedBackendUrl = config.publicBaseUrl?.trimEnd('/').orEmpty()
    val effectiveRegistry = environmentHub?.agentCliRegistry ?: agentCliRegistry ?: AgentCliCredentialRegistry()
    val activeHub = environmentHub ?: EnvironmentConnectionHub(
        tokenStore = tokenStore,
        config = config.environmentHub,
        backendUrlProvider = { resolvedBackendUrl },
        agentCliRegistry = effectiveRegistry,
    )
    val environmentTerminalStore = (sharedRedis ?: environmentBridge?.terminalRedis)?.let {
        EnvironmentTerminalStore(
            sharedClient = it,
            keyPrefix = "${config.turnKeyPrefix.trimEnd(':')}:env-terminal",
            clock = activeHub.clock,
        )
    }
    val passkeyAuth = CloudPasskeyAuth(adminStore, CloudPasskeyStore(database), tokenStore, activeHub.backendInstanceId)
    val deviceAuth = CloudDeviceAuth()
    environmentBridge?.attachHub(activeHub)
    environmentTerminalStore?.let {
        activeHub.attachTerminalStore(it)
        environmentBridge?.attachTerminalStore(it)
    }

    val activeWakeupWorkerRef = AtomicReference<TurnWakeupWorker?>(null)
    val effectiveCheckTurnWakeupWorkerReady: suspend () -> Boolean = checkTurnWakeupWorkerReady ?: {
        if (turnStore != null && turnWakeupSource != null && enableTurnWakeupWorker) {
            activeWakeupWorkerRef.get()?.isReady == true
        } else {
            true
        }
    }

    val backgroundScope = supervisorChildScope()
    val acpRedis = sharedRedis?.takeUnless { config.acpInMemory }
    val acpPubSub = acpRedis?.let(::RedisPubSubBus)
    val turnPrefix = config.turnKeyPrefix.trimEnd(':')
    val acpPrefix = if (turnPrefix == CloudBackendServerConfig.DefaultTurnKeyPrefix) DefaultAcpRedisKeyPrefix
        else "$turnPrefix:acp:v1"
    val redisAcpState = acpRedis?.let { RedisAcpHotStateBacking(it, acpPrefix, pubSub = checkNotNull(acpPubSub)) }
    val acpEnvironments = HubAcpEnvironmentBridgeProvider(activeHub) {
        activeHub.backendUrlProvider().ifBlank { resolvedBackendUrl }
    }
    val acpEventBus by lazy {
        environmentBridge?.agentEventBus ?: AgentEventBus(services.sessionRepository, turnStore) { agentId ->
            readCloudAgentFrontier(database, database.ioDispatcher, agentId)?.epoch
        }
    }
    val acpEvents = CloudAcpStopEvents({ acpEventBus }, activeHub.clock)
    val acpSessions = AcpSessionService(
        scope = backgroundScope,
        store = acpStore,
        hotState = redisAcpState ?: InMemoryAcpHotStateBacking(),
        envProvider = acpEnvironments,
        injectKodexSystemPrompt = config.injectKodexSystemPrompt,
        onStopEvent = acpEvents::publish,
        onAskCreated = acpEvents::publishAskCreated,
        onDeleteSession = { services.deleteAcpSessionSchedules(ScheduleTarget.AcpSession(it)) },
    )
    activeHub.acpSessions = acpSessions
    val awaitEventSources = CloudAwaitEventSources(
        environmentTerminalStore, acpSessions, acpEvents, acpPubSub, acpPrefix,
        services.sessionRepository, services.runtime, database,
    )
    val awaitEvents = AwaitEventsCoordinator(awaitEventSources::observe, activeHub.clock)
    val businessSubscriptions = CloudBusinessSubscriptions(backgroundScope, config)
    activeHub.acpCliRegistry.onRevoked = businessSubscriptions::revokeAcpCli
    val businessAuthentication = CloudBusinessAuthentication(
        config, trustedProxies, database, tokenStore, effectiveRegistry,
    ) { host ->
        // Inspect the current owner, never open/renew an Agent for authentication. The credential
        // already binds its environment; an older connection generation cannot authenticate.
        val owner = services.sessionRepository.openSessions.value[host.agentId]
        owner != null && owner.isActive && owner.runtime.invocationId == host.invocationId &&
            activeHub.activeGeneration(host.environmentId) == host.connectionGeneration &&
            services.sessionRepository.getSessionEnvironmentId(host.agentId) == host.environmentId.value &&
            services.sessionRepository.openSessions.value[host.agentId] === owner && owner.isActive &&
            activeHub.activeGeneration(host.environmentId) == host.connectionGeneration
    }

    effectiveRegistry.setRevocationListener { revokedIds ->
        if (revokedIds.isEmpty()) return@setRevocationListener
        businessSubscriptions.revokeAgentCli(revokedIds)
    }
    val detachEnvTokenListener = activeHub.addEnvironmentTokenRevocationListener { revokedIds ->
        for (tokenId in revokedIds) {
            businessSubscriptions.revokeDevice(tokenId)
        }
    }

    fun cloudAccess(call: ApplicationCall): CloudAccessOperations =
        CloudAccessOperationsImpl(
            tokenStore, passkeyAuth.store, adminStore, passwordAuth,
            connectStore = environmentConnectStore,
            backendBaseUrl = resolveEffectiveOrigin(call, config, trustedProxies).effectivePublicBaseUrl,
            rateLimitIp = clientIpRateLimitKey(call, trustedProxies),
            onTokenRevoked = { tokenId ->
                businessSubscriptions.revokeDevice(tokenId)
                backgroundScope.launch(CoroutineName("device-token-revocation-close")) {
                    activeHub.disconnectRevokedToken(tokenId)
                }
            },
        )

    val engine = embeddedServer(
        factory = Netty,
        configure = {
            channelPipelineConfig = { captureBusinessHttp2Head() }
            if (loadedTls != null) {
                sslConnector(
                    keyStore = loadedTls.keyStore,
                    keyAlias = loadedTls.keyAlias,
                    keyStorePassword = { loadedTls.keyStorePassword },
                    privateKeyPassword = { loadedTls.privateKeyPassword },
                ) {
                    host = config.host
                    port = config.port
                }
            } else {
                connector {
                    host = config.host
                    port = config.port
                }
            }
        },
    ) {
        installTrustedForwardedHeaders(trustedProxies)
        installCloudJsonAndStatusPages()
        installCloudCallObservabilityAndCompression()
        installCloudSecurityAndAuthPlugins(config, trustedProxies, database, tokenStore, effectiveRegistry, activeHub.acpCliRegistry)

        install(WebSockets) {
            maxFrameSize = 16L * 1024L * 1024L
            pingPeriod = 30.seconds
            timeout = 60.seconds
            contentConverter = KotlinxWebsocketSerializationConverter(EnvironmentControlJson)
        }

        installCloudStaticAssetCaching()

        routing {
            installCloudHttpRoutes(
                config = config,
                trustedProxies = trustedProxies,
                database = database,
                tokenStore = tokenStore,
                agentCliRegistry = effectiveRegistry,
                adminStore = adminStore,
                passwordAuth = passwordAuth,
                passkeyAuth = passkeyAuth,
                deviceAuth = deviceAuth,
                activeHub = activeHub,
                oauthCallbackHub = oauthCallbackHub,
                onBrowserSessionRevoked = { revokedSessionId ->
                    businessSubscriptions.revokeBrowser(revokedSessionId)
                },
                checkRedisReady = checkRedisReady,
                checkTurnWakeupWorkerReady = effectiveCheckTurnWakeupWorkerReady,
            )

            installCloudEnvironmentConnectRoutes(
                config = config,
                trustedProxies = trustedProxies,
                connectStore = environmentConnectStore,
                cliAssets = cliAssetService,
            )

            installCloudBusinessRoutes(businessAuthentication::authenticate, businessSubscriptions, commandAdmission, legacy = { call, identity ->
                val caller = identity.rpcCaller()
                BusinessLegacyServices(
                    global = services.authorizedGlobal(
                        caller,
                        if (caller is RpcCallerIdentity.Operator || caller is RpcCallerIdentity.AgentCli) cloudAccess(call) else null,
                    ),
                    agent = services.authorizedRuntime(caller),
                )
            }) {
                registerGlobalDomains(services, acpSessions)
                registerAgentDomains(CloudAgentWorkspaceService(services, environmentBridge, database))
                registerOAuthDomains(services, oauthAttemptStore)
                registerAcpDomains(acpSessions, acpEnvironments, acpSql)
                registerAwaitEventDomain(awaitEvents)
                environmentTerminalStore?.let { registerEnvironmentTerminalDomains(activeHub, it) }
                activeTextStore?.let { registerActiveTextDomains(services, it) }
            }

            route("/rpc/v1") {
                install(NoStoreHeadersPlugin)
                handle {
                    call.respond(
                        HttpStatusCode.UpgradeRequired,
                        CloudErrorResponse("Frontend business protocol upgraded; /rpc/v1 is retired ($BackendBusinessProtocol)."),
                    )
                }
            }

            route(AgentConnectWebSocketPath) {
                install(NoStoreHeadersPlugin)
                authenticate(AgentBearerAuth) {
                    webSocket {
                        val agentPrincipal = call.principal<AgentPrincipal>()!!
                        activeHub.handleAgentWebSocket(this, agentPrincipal.tokenContext)
                    }
                    get {
                        call.respond(HttpStatusCode.BadRequest, CloudErrorResponse("WebSocket upgrade required."))
                    }
                }
            }

            installCloudStaticWebRoutes(config)
        }
    }

    var primaryError: Throwable? = null
    var turnWorkerScope: CoroutineScope? = null
    val notificationHookDispatcher = CloudNotificationHookDispatcher(
        parentScope = this,
        notifications = merge(services.notifications, acpEvents.notifications),
        hooksProvider = { services.settings.unified.current.backend.hooks },
        database = database,
        hub = activeHub,
    )
    try {
        // Register in-process bounded notification hook dispatcher BEFORE readiness (§2.3.4).
        notificationHookDispatcher.start()
        engine.startSuspend(wait = false)
        if (bootstrapCode != null) {
            serverLogger.warn { "No administrator is configured. One-time browser setup code: $bootstrapCode" }
        }
        val boundPort = engine.engine.resolvedConnectors().single().port
        if (resolvedBackendUrl.isEmpty()) {
            val scheme = if (loadedTls != null) "https" else "http"
            resolvedBackendUrl = "$scheme://${config.host}:$boundPort"
        }
        backgroundScope.launch(CoroutineName("cloud-browser-revocations")) {
            listenForBrowserRevocations(database) {
                businessSubscriptions.reverifyActive(browserOnly = true)
            }
        }
        backgroundScope.launch(CoroutineName("cloud-business-auth-reverify")) {
            while (isActive) {
                delay(15.seconds)
                businessSubscriptions.reverifyActive()
                serverLogger.debug { "business SSE capacity ${businessSubscriptions.snapshot()}" }
            }
        }
        environmentTerminalStore?.let {
            startEnvironmentTerminalLeaseReaper(backgroundScope, activeHub, it, activeHub.clock)
        }
        // Start bounded periodic PG re-verification for active persistent environment connections (§1.5.3).
        backgroundScope.launch(CoroutineName("cloud-auth-reverify")) {
            while (isActive) {
                delay(config.authReverifyIntervalMs)
                runCatching {
                    withTimeoutOrNull(3.seconds) {
                        activeHub.reverifyActiveConnections()
                    }
                }.onFailure { failure ->
                    if (failure is CancellationException) throw failure
                    serverLogger.warn(failure) { "Periodic environment PG re-verification failed." }
                }
            }
        }
        val activeTurnWatchdog = if (turnStore != null) {
            val workerScope = supervisorChildScope().also { turnWorkerScope = it }
            startCloudTurnWorkers(
                workerScope = workerScope,
                config = config,
                database = database,
                services = services,
                turnStore = turnStore,
                turnWakeupSource = turnWakeupSource,
                activeWakeupWorkerRef = activeWakeupWorkerRef,
                enableTurnWakeupWorker = enableTurnWakeupWorker,
                enableTurnWatchdog = enableTurnWatchdog,
            )
        } else {
            null
        }
        block(
            CloudBackendHandle(
                boundPort = boundPort,
                isTls = loadedTls != null,
                backendInstanceId = activeHub.backendInstanceId,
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
                businessSubscriptions.stop()
                try {
                    try {
                        backgroundScope.cancelAndJoin()
                        turnWorkerScope?.cancelAndJoin()
                        drainSessionsOnShutdown()
                    } finally {
                        activeHub.acpCliRegistry.onRevoked = null
                        effectiveRegistry.setRevocationListener(null)
                        effectiveRegistry.revokeAll()
                        runCatching { notificationHookDispatcher.closeAndJoin() }
                        environmentBridge?.attachTerminalStore(null)
                        activeHub.attachTerminalStore(null)
                        environmentBridge?.detachHub(activeHub)
                        activeHub.closeAll()
                    }
                } finally {
                    try {
                        engine.stopSuspend(gracePeriodMillis = 200, timeoutMillis = 2_000)
                    } finally {
                        activeHub.acpSessions = null
                        detachEnvTokenListener()
                        runCatching { oauthAttemptStore.close() }
                        runCatching { activeTextStore?.close() }
                        runCatching { environmentTerminalStore?.close() }
                        runCatching { acpSessions.close() }
                        runCatching { redisAcpState?.close() }
                        runCatching { acpPubSub?.close() }
                    }
                }
            }
        } catch (cleanup: Throwable) {
            if (primaryError == null) throw cleanup else primaryError.addSuppressed(cleanup)
        }
    }
}

private fun startCloudTurnWorkers(
    workerScope: CoroutineScope,
    config: CloudBackendServerConfig,
    database: PostgresDatabase,
    services: BackendServices,
    turnStore: TurnStore,
    turnWakeupSource: TurnWakeupSource?,
    activeWakeupWorkerRef: AtomicReference<TurnWakeupWorker?>,
    enableTurnWakeupWorker: Boolean,
    enableTurnWatchdog: Boolean,
): TurnWatchdog {
    val watchdog = TurnWatchdog(
        turnStore = turnStore,
        inspectAgent = { agentId -> inspectPostgresAgentSnapshot(database, agentId) },
    )
    if (enableTurnWakeupWorker && turnWakeupSource != null) {
        val wakeupWorker = TurnWakeupWorker(
            source = turnWakeupSource,
            prefetch = config.turnWakeupPrefetch,
            isTerminalRejection = { it is AgentResumeNotAdmittedException },
        ) { agentId ->
            handleCloudTurnWakeup(
                agentId = agentId,
                turnStore = turnStore,
                sessionRepository = services.sessionRepository,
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
