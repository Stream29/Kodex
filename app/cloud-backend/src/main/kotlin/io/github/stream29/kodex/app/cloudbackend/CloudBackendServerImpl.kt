@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.utils.redis.SharedRedisClient

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.WakeupOutboxWorker
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.TurnWakeupSource
import io.github.stream29.kodex.agentturn.core.TurnWakeupWorker
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.app.cloudbackend.cli.core.createCliCoreEngine
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliMediaGateway
import io.github.stream29.kodex.app.cloudbackend.cli.core.DaemonCliMediaFiles
import io.github.stream29.kodex.app.cloudbackend.cli.core.installCloudCliRoute
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.CliAgentSqlBackend
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.CliAskWaitOwnership
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.CliTerminalFollowBackend
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.asCliTerminalFollowBackend
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.registerCliAgentSqlCommand
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.registerCliAskWaitCommands
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.registerCliEventAwaitCommand
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.registerCliImageCommand
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.registerCliOAuthCommands
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.registerCliTerminalFollowCommand
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.DefaultEnvironmentMaxFrameBytes
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.CloudAccessOperations
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.server.application.install
import io.ktor.server.application.ApplicationCall
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.principal
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.response.respond
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.time.Duration.Companion.seconds

private val serverLogger = KotlinLogging.logger {}

/**
 * Starts the Ktor Jetty Cloud Backend server serving static pre-compressed Wasm assets,
 * health/readiness probes, role-scoped device-token / cookie authentication, HTTP/SSE
 * business routes (`/api/...`), retired `/rpc/v1` stub, Environment Agent execution control
 * WebSocket (`/agent/v1/connect`), and Cloud OAuth callback endpoints, and stops it cleanly
 * when [block] completes. An owning caller can use [drainSessionsOnShutdown] to cancel
 * session-owned work after wakeup consumers and their handed-off turns stop, while environment
 * connections are still available.
 */
public suspend fun <R> withCloudBackendServer(
    protocolVersion: String,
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
    acpBridges: AcpBridgeRegistry? = null,
    block: suspend CoroutineScope.(CloudBackendHandle) -> R,
): R = withCloudBackendServerInternal(
    protocolVersion = protocolVersion,
    config = config,
    database = database,
    tokenStore = tokenStore,
    services = services,
    oauthCallbackHub = oauthCallbackHub,
    checkRedisReady = checkRedisReady,
    checkTurnWakeupWorkerReady = checkTurnWakeupWorkerReady,
    environmentHub = environmentHub,
    environmentBridge = environmentBridge,
    agentCliRegistry = agentCliRegistry,
    turnStore = turnStore,
    turnWakeupSource = turnWakeupSource,
    enableTurnWakeupWorker = enableTurnWakeupWorker,
    enableTurnWatchdog = enableTurnWatchdog,
    sharedRedis = sharedRedis,
    drainSessionsOnShutdown = drainSessionsOnShutdown,
    acpBridges = acpBridges,
    turnStreaming = null,
    block = block,
)

internal suspend fun <R> withCloudBackendServerInternal(
    protocolVersion: String,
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
    acpBridges: AcpBridgeRegistry? = null,
    turnStreaming: CloudTurnStreaming? = null,
    block: suspend CoroutineScope.(CloudBackendHandle) -> R,
): R = coroutineScope {
    require(protocolVersion.isNotBlank()) { "Business protocol version is required." }
    services.controlSubmission.observeEnqueue = CloudTelemetry.active()?.controlObserver
    val trustedProxies = validateTransportConfig(config)
    val commandAdmission = CloudCommandAdmission(sharedRedis, config.commandAdmissionNamespace)
    val oauthAttemptStore = RedisOAuthAttemptStore(sharedRedis, namespace = config.commandAdmissionNamespace)
    val subscriptionMultiplexer = CloudSubscriptionMultiplexer(sharedRedis, namespace = config.commandAdmissionNamespace)
    val environmentConnectStore = CloudEnvironmentConnectStore(
        sharedRedis = sharedRedis,
        tokenStore = tokenStore,
        namespace = config.commandAdmissionNamespace,
    )
    val cliAssetService = CloudCliAssetService(
        cliAssetsDir = config.cliAssetsDir?.let(::File),
        releaseBaseUrl = config.cliReleaseBaseUrl,
        version = protocolVersion,
    )
    val webAssets = withContext(Dispatchers.IO) { CloudWebAssetIndex.load(config) }
    val loadedTls = config.tls?.let(::loadPemKeyStore)
    val adminStore = CloudAdminStore(database)
    val bootstrapCode = withContext(database.ioDispatcher) {
        if (adminStore.read() == null) randomUrlSafeToken(24) else null
    }
    val passwordAuth = CloudPasswordAuth(adminStore, bootstrapCode)

    val resolvedBackendUrl = AtomicReference(config.publicBaseUrl?.trimEnd('/').orEmpty())
    val effectiveRegistry = environmentHub?.agentCliRegistry ?: agentCliRegistry ?: AgentCliCredentialRegistry()
    val activeHub = environmentHub ?: EnvironmentConnectionHub(
        tokenStore = tokenStore,
        config = config.environmentHub,
        backendUrlProvider = resolvedBackendUrl::get,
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
    environmentBridge?.attachHub(activeHub, resolvedBackendUrl::get)
    environmentTerminalStore?.let {
        activeHub.attachTerminalStore(it)
        environmentBridge?.attachTerminalStore(it)
    }

    val activeWakeupWorkerRef = AtomicReference<TurnWakeupWorker?>(null)
    val effectiveCheckTurnWakeupWorkerReady: suspend () -> Boolean = checkTurnWakeupWorkerReady ?: {
        if (turnStore != null && turnWakeupSource != null && enableTurnWakeupWorker) {
            val worker = checkNotNull(activeWakeupWorkerRef.get()) { "Turn wakeup worker has not started." }
            check(worker.isReady) { "Turn wakeup source is not ready." }
            true
        } else {
            true
        }
    }

    val backgroundScope = supervisorChildScope()
    // Only a lost environment connection is generation-wide. One ACP process exit is handled by its transport.
    activeHub.onAcpEnvironmentDisconnected = acpBridges?.let { it::onEnvironmentDisconnected }
    val activeTurnStore = turnStore ?: services.sessionRepository.turnStore
    val awaitEventSources = CloudAwaitEventSources(
        environmentTerminalStore,
        services.sessionRepository,
    )
    val awaitEvents = AwaitEventsCoordinator(awaitEventSources::observe, activeHub.clock)
    val terminalOperations = environmentTerminalStore?.let { CloudTerminalOperations(activeHub, it) }
    val cliDraining = CompletableDeferred<Unit>()
    val askWaitOwnership = CliAskWaitOwnership(sharedRedis ?: environmentBridge?.terminalRedis, config.commandAdmissionNamespace)
    // Keep the already-published reconnect windows alive while this HTTP instance drains.
    val askWaitJob = SupervisorJob()
    val askWaitScope = CoroutineScope(coroutineContext + askWaitJob)
    val businessSubscriptions = CloudBusinessSubscriptions(backgroundScope, config)
    val businessAuthentication = CloudBusinessAuthentication(
        protocolVersion, config, trustedProxies, database, tokenStore, effectiveRegistry, activeHub, activeTurnStore,
        acpBridges, environmentTerminalStore,
    )
    val cliBackend = CloudCliBackend(
        services, activeTurnStore, terminalOperations, environmentConnectStore, oauthAttemptStore,
        resolvedBackendUrl::get, activeHub.clock,
        environmentBridge ?: CloudEnvironmentRuntimeBridge(initialHub = activeHub),
    )
    val cliMedia = CliMediaGateway(cliBackend, DaemonCliMediaFiles(activeHub))
    val cliEngine = createCliCoreEngine(cliBackend, media = cliMedia, configureStreaming = {
        registerCliEventAwaitCommand(awaitEvents, cliDraining, activeHub.clock)
        registerCliTerminalFollowCommand(
            environmentTerminalStore?.asCliTerminalFollowBackend(draining = cliDraining) ?: object : CliTerminalFollowBackend {
                override suspend fun validateFollow(ref: io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef, offset: ULong) =
                    rejectBusiness(BusinessErrorCode.UNAVAILABLE)
                override fun follow(ref: io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef, offset: ULong) =
                    rejectBusiness(BusinessErrorCode.UNAVAILABLE)
            },
        )
        registerCliAskWaitCommands(
            cliBackend, services.agent::awaitAskUserAnswer, cliDraining,
            ownership = askWaitOwnership,
            cleanupScope = askWaitScope,
            cancelAskUser = { agentId, askId, reason, revertClock ->
                services.agent.cancelAskUser(agentId, askId, reason, revertClock)
            },
        )
        registerCliOAuthCommands(cliBackend)
        registerCliImageCommand(cliMedia) { agentId, arguments ->
            if (agentId == null) services.providerTools.generateGlobalImage(arguments)
            else services.agent.generateImage(agentId, arguments)
        }
        registerCliAgentSqlCommand(CliAgentSqlBackend.fromPostgresDatabase(database))
    })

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
        factory = Jetty,
        configure = {
            configureCloudJetty(enableHttp2 = true)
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
                webAssets = webAssets,
            )

            installCloudEnvironmentConnectRoutes(
                config = config,
                trustedProxies = trustedProxies,
                connectStore = environmentConnectStore,
                cliAssets = cliAssetService,
            )

            installCloudBusinessRoutes(businessAuthentication, businessSubscriptions, commandAdmission, access = ::cloudAccess) {
                registerGlobalDomains(services)
                registerAgentDomains(services)
                registerOAuthDomains(services, oauthAttemptStore)
                terminalOperations?.let { registerEnvironmentTerminalDomains(it) }
                registerSubscriptionMultiplexer(subscriptionMultiplexer)
            }
            route(BusinessHttpPrefix) { installCloudCliRoute(businessAuthentication, cliEngine, protocolVersion = protocolVersion) }

            route("/rpc/v1") {
                install(NoStoreHeadersPlugin)
                handle {
                    call.respond(
                        HttpStatusCode.UpgradeRequired,
                        CloudErrorResponse("Frontend business protocol upgraded; /rpc/v1 is retired ($protocolVersion)."),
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

            environmentTerminalStore?.let { installCloudAgentTerminalReportRoutes(it) }
            installCloudAgentFileTransferRoutes(activeHub.fileTransfers)

            installCloudStaticWebRoutes(config, webAssets = webAssets)
        }
    }

    var primaryError: Throwable? = null
    var turnWorkerScope: CoroutineScope? = null
    var turnExecutionScope: CoroutineScope? = null
    var outboxWorker: WakeupOutboxWorker? = null
    val notificationHookDispatcher = CloudNotificationHookDispatcher(
        parentScope = this,
        hooksProvider = { services.settings.unified.current.backend.hooks },
        agents = services.sessionRepository,
        hub = activeHub,
        notifications = services.notifications,
    )
    turnStreaming?.setHookSink { notificationHookDispatcher.submit(it) }
    try {
        // Register in-process bounded notification hook dispatcher BEFORE readiness (§2.3.4).
        notificationHookDispatcher.start()
        outboxWorker = WakeupOutboxWorker(database, backgroundScope, delivery = { connection, entry ->
            deliverCloudEventWakeup(connection, entry, activeTurnStore)
        })
        engine.startSuspend(wait = false)
        if (bootstrapCode != null) {
            serverLogger.warn { "No administrator is configured. One-time browser setup code: $bootstrapCode" }
        }
        val boundPort = engine.engine.resolvedConnectors().single().port
        if (resolvedBackendUrl.get().isEmpty()) {
            val scheme = if (loadedTls != null) "https" else "http"
            resolvedBackendUrl.set("$scheme://${config.host}:$boundPort")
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
            startEnvironmentTerminalLeaseReaper(backgroundScope, activeHub, it, activeHub.clock, services.eventBus.controlSubmission)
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
                cliDraining.complete(Unit)
                businessSubscriptions.stop()
                try {
                    try {
                        turnWorkerScope?.cancelAndJoin()
                        turnExecutionScope?.cancelAndJoin()
                        outboxWorker?.close()
                        backgroundScope.cancelAndJoin()
                        drainSessionsOnShutdown()
                    } finally {
                        effectiveRegistry.setRevocationListener(null)
                        effectiveRegistry.revokeAll()
                        runCatching { turnStreaming?.setHookSink(null) }
                        runCatching { notificationHookDispatcher.closeAndJoin() }
                        environmentBridge?.attachTerminalStore(null)
                        activeHub.attachTerminalStore(null)
                        try {
                            activeHub.closeAll()
                        } finally {
                            environmentBridge?.detachHub(activeHub)
                        }
                    }
                } finally {
                    try {
                        engine.stopSuspend(gracePeriodMillis = 200, timeoutMillis = 2_000)
                    } finally {
                        try {
                            askWaitJob.complete()
                            withTimeoutOrNull(20_000L) { askWaitJob.join() }
                        } finally {
                            askWaitJob.cancel()
                            askWaitOwnership.close()
                        }
                        activeHub.onAcpEnvironmentDisconnected = null
                        detachEnvTokenListener()
                        runCatching { oauthAttemptStore.close() }
                        runCatching { subscriptionMultiplexer.close() }
                        runCatching { environmentTerminalStore?.close() }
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
    turnScope: CoroutineScope,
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
        ) { agentId ->
            handleCloudTurnWakeup(
                agentId = agentId,
                turnStore = turnStore,
                sessionRepository = services.sessionRepository,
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
