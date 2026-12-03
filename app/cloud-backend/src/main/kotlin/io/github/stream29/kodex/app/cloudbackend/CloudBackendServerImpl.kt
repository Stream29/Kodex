@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentruntime.contract.AgentResumeNotAdmittedException
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.TurnWakeupSource
import io.github.stream29.kodex.agentturn.core.TurnWakeupWorker
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.client.RpcWireSerializers
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.CloudAccessOperations
import io.github.stream29.kodex.rpc.server.RpcCallerIdentity
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.KotlinxWebsocketSerializationConverter
import io.ktor.server.application.install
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
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.rpc.RpcServer
import kotlinx.rpc.krpc.ktor.server.Krpc
import kotlinx.rpc.krpc.ktor.server.KrpcRoute
import kotlinx.rpc.krpc.ktor.server.rpc
import kotlinx.rpc.krpc.serialization.json.json as krpcJson
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val serverLogger = KotlinLogging.logger {}

/**
 * Starts the Ktor Netty Cloud Backend server serving static pre-compressed Wasm assets,
 * health/readiness probes, role-scoped device-token / cookie authentication, same-origin kRPC
 * WebSocket (`/rpc/v1`), Environment Agent execution control WebSocket (`/agent/v1/connect`),
 * and Cloud OAuth callback endpoints, and stops it cleanly when [block] completes.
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
    block: suspend CoroutineScope.(CloudBackendHandle) -> R,
): R = coroutineScope {
    val trustedProxies = validateTransportConfig(config)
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
    val passkeyAuth = CloudPasskeyAuth(adminStore, CloudPasskeyStore(database), tokenStore, activeHub.backendInstanceId)
    val deviceAuth = CloudDeviceAuth()
    environmentBridge?.attachHub(activeHub)

    val connectionsMutex = Mutex()
    val activeRpcSessions = ConcurrentHashMap<DefaultWebSocketServerSession, AuthenticatedPrincipal>()
    var stopping = false
    val activeWakeupWorkerRef = AtomicReference<TurnWakeupWorker?>(null)
    val effectiveCheckTurnWakeupWorkerReady: suspend () -> Boolean = checkTurnWakeupWorkerReady ?: {
        if (turnStore != null && turnWakeupSource != null && enableTurnWakeupWorker) {
            activeWakeupWorkerRef.get()?.isReady == true
        } else {
            true
        }
    }

    val backgroundScope = supervisorChildScope()

    suspend fun closeRpcSessionBounded(
        wsSession: DefaultWebSocketServerSession,
        reason: CloseReason,
    ) {
        runCatching {
            val closedCleanly = withTimeoutOrNull(1.seconds) {
                wsSession.close(reason)
                wsSession.coroutineContext[Job]?.join()
                true
            }
            if (closedCleanly != true) {
                wsSession.cancel()
                withTimeoutOrNull(500.milliseconds) {
                    wsSession.coroutineContext[Job]?.join()
                }
            }
        }
    }

    suspend fun closeRpcSessionsMatching(
        reason: CloseReason,
        predicate: (AuthenticatedPrincipal) -> Boolean,
    ) {
        val matching = activeRpcSessions.entries
            .filter { predicate(it.value) }
            .map { it.key }
        if (matching.isEmpty()) return
        coroutineScope {
            matching.map { ws ->
                async { closeRpcSessionBounded(ws, reason) }
            }.awaitAll()
        }
    }

    effectiveRegistry.setRevocationListener { revokedIds ->
        if (revokedIds.isEmpty()) return@setRevocationListener
        backgroundScope.launch(CoroutineName("agentcli-revocation-close")) {
            closeRpcSessionsMatching(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Credential revoked")) { principal ->
                principal.agentCliCredential?.credentialId in revokedIds
            }
        }
    }

    val engine = embeddedServer(
        factory = Netty,
        configure = {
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
            maxFrameSize = 16L * 1024L * 1024L
            pingPeriod = 30.seconds
            timeout = 60.seconds
            contentConverter = KotlinxWebsocketSerializationConverter(EnvironmentControlJson)
        }

        install(Krpc) {
            serialization {
                krpcJson {
                    serializersModule = RpcWireSerializers
                }
            }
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
                    closeRpcSessionsMatching(CloseReason(CloseReason.Codes.NORMAL, "Logged out")) { principal ->
                        principal.viaCookie && principal.sessionId == revokedSessionId
                    }
                },
                checkRedisReady = checkRedisReady,
                checkTurnWakeupWorkerReady = effectiveCheckTurnWakeupWorkerReady,
            )

            route("/rpc/v1") {
                install(NoStoreHeadersPlugin)
                install(RpcProtocolVersionPlugin)
                authenticate(FrontendBearerAuth, FrontendSessionAuth) {
                    rpc {
                        val principal = call.principal<AuthenticatedPrincipal>()!!
                        val wsSession: DefaultWebSocketServerSession = this
                        val admitted = connectionsMutex.withLock {
                            if (stopping) {
                                false
                            } else {
                                activeRpcSessions[wsSession] = principal
                                true
                            }
                        }
                        if (!admitted) {
                            close(CloseReason(CloseReason.Codes.GOING_AWAY, "Server stopping"))
                            return@rpc
                        }
                        coroutineContext[Job]?.invokeOnCompletion {
                            activeRpcSessions.remove(wsSession)
                        }
                        val stillValid = withContext(database.ioDispatcher) {
                            when {
                                principal.sessionId != null -> tokenStore.verifyBrowserSession(principal.sessionId) != null
                                principal.agentCliCredential != null -> effectiveRegistry.isActive(principal.agentCliCredential.credentialId)
                                principal.tokenId != null -> tokenStore.isTokenActive(principal.tokenId)
                                else -> false
                            }
                        }
                        if (!stillValid) {
                            close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Authentication revoked"))
                            return@rpc
                        }
                        val caller: RpcCallerIdentity = principal.agentCliCredential?.let { cred ->
                            RpcCallerIdentity.AgentCli(
                                boundAgentId = cred.hostKey.agentId,
                                boundInvocationId = cred.hostKey.invocationId,
                                boundEnvironmentId = cred.hostKey.environmentId.value,
                            )
                        } ?: RpcCallerIdentity.Operator(allowAgentSql = principal.allowAgentSql)
                        val cloudAccess = if (caller is RpcCallerIdentity.Operator) {
                            CloudAccessOperationsImpl(
                                tokenStore, passkeyAuth.store, adminStore, passwordAuth,
                                rateLimitIp = clientIpRateLimitKey(call, trustedProxies),
                                onTokenRevoked = { tokenId ->
                                    backgroundScope.launch(CoroutineName("device-token-revocation-close")) {
                                        coroutineScope {
                                            launch { activeHub.disconnectRevokedToken(tokenId) }
                                            closeRpcSessionsMatching(
                                                CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Device token revoked"),
                                            ) { it.tokenId == tokenId }
                                        }
                                    }
                                },
                            )
                        } else {
                            null
                        }
                        services.register(this, caller = caller, cloudAccess = cloudAccess)
                    }
                    get {
                        call.respond(HttpStatusCode.BadRequest, CloudErrorResponse("WebSocket upgrade required."))
                    }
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
        notifications = services.notifications,
        hooksProvider = { services.settings.unified.current.backend.hooks },
        database = database,
        sessionRepository = services.sessionRepository,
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
                coroutineScope {
                    activeRpcSessions.entries.mapNotNull { (session, principal) ->
                        principal.sessionId?.let { id ->
                            async {
                                if (tokenStore.verifyBrowserSession(id) == null) {
                                    closeRpcSessionBounded(
                                        session, CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Authentication revoked"),
                                    )
                                }
                            }
                        }
                    }.awaitAll()
                }
            }
        }
        // Start bounded periodic PG re-verification for active persistent frontend & daemon connections (§1.5.3).
        backgroundScope.launch(CoroutineName("cloud-auth-reverify")) {
            while (isActive) {
                delay(config.authReverifyIntervalMs)
                runCatching {
                    val rpcSnapshot = activeRpcSessions.entries.map { it.key to it.value }
                    for ((wsSession, principal) in rpcSnapshot) {
                        val stillValid = withTimeoutOrNull(2.seconds) {
                            when {
                                principal.agentCliCredential != null ->
                                    effectiveRegistry.isActive(principal.agentCliCredential.credentialId)
                                principal.viaCookie && principal.sessionId != null ->
                                    withContext(database.ioDispatcher) {
                                        tokenStore.verifyBrowserSession(principal.sessionId) != null
                                    }
                                principal.role == TokenRole.FrontendClient && principal.tokenId != null ->
                                    withContext(database.ioDispatcher) {
                                        tokenStore.isTokenActive(principal.tokenId)
                                    }
                                else -> false
                            }
                        }
                        if (stillValid == false) {
                            closeRpcSessionBounded(
                                wsSession,
                                CloseReason(CloseReason.Codes.VIOLATED_POLICY, "Authentication revoked"),
                            )
                        }
                    }
                    withTimeoutOrNull(3.seconds) {
                        activeHub.reverifyActiveConnections()
                    }
                }.onFailure { failure ->
                    if (failure is CancellationException) throw failure
                    serverLogger.warn(failure) { "Periodic auth/environment PG re-verification failed." }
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
                effectiveRegistry.setRevocationListener(null)
                effectiveRegistry.revokeAll()
                val toClose = connectionsMutex.withLock {
                    stopping = true
                    activeRpcSessions.keys.toList()
                }
                try {
                    try {
                        backgroundScope.cancelAndJoin()
                        turnWorkerScope?.cancelAndJoin()
                    } finally {
                        runCatching { notificationHookDispatcher.closeAndJoin() }
                        environmentBridge?.detachHub(activeHub)
                        coroutineScope {
                            val rpcClosers = toClose.map { wsSession ->
                                async {
                                    closeRpcSessionBounded(
                                        wsSession = wsSession,
                                        reason = CloseReason(CloseReason.Codes.GOING_AWAY, "Server stopping"),
                                    )
                                }
                            }
                            val hubCloser = async { activeHub.closeAll() }
                            (rpcClosers + hubCloser).awaitAll()
                        }
                    }
                } finally {
                    engine.stopSuspend(gracePeriodMillis = 200, timeoutMillis = 2_000)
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
                database = database,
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

private fun BackendServices.register(route: KrpcRoute, caller: RpcCallerIdentity, cloudAccess: CloudAccessOperations?) {
    register(
        server = object : RpcServer {
            override fun <Service : Any> registerService(
                serviceKClass: KClass<Service>,
                serviceFactory: () -> Service,
            ) {
                route.registerService(serviceKClass, serviceFactory)
            }

            override fun <Service : Any> deregisterService(serviceKClass: KClass<Service>) {
                throw UnsupportedOperationException("KrpcRoute does not support deregisterService.")
            }
        },
        caller = caller,
        cloudAccess = cloudAccess,
    )
}
