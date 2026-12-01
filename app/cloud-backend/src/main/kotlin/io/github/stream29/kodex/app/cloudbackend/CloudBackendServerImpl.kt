@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.TurnWakeupWorker
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.rpc.client.RpcWireSerializers
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.github.stream29.kodex.utils.mq.MqBroker
import io.ktor.client.plugins.HttpTimeout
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
import kotlin.reflect.KClass
import kotlin.time.Duration.Companion.seconds

private val serverLogger = KotlinLogging.logger {}

/**
 * Starts the Ktor Netty Cloud Backend server serving static pre-compressed Wasm assets,
 * health/readiness probes, role-scoped device-token / cookie authentication, same-origin kRPC
 * WebSocket (`/rpc/v1`), Environment Agent execution control WebSocket (`/agent/v1/connect`),
 * environment management APIs, and Cloud OAuth endpoints, and stops it cleanly when [block] completes.
 */
public suspend fun <R> withCloudBackendServer(
    config: CloudBackendServerConfig,
    database: PostgresDatabase,
    tokenStore: PostgresDeviceTokenStore,
    services: BackendServices,
    oauthCallbackHub: CloudOAuthCallbackHub,
    checkRedisReady: suspend () -> Boolean,
    checkRabbitMqReady: suspend () -> Boolean,
    openAiDeviceAuthGateway: OpenAiDeviceAuthGateway? = null,
    environmentHub: EnvironmentConnectionHub? = null,
    turnStore: TurnStore? = null,
    mqBroker: MqBroker? = null,
    enableTurnWakeupWorker: Boolean = true,
    enableTurnWatchdog: Boolean = true,
    block: suspend CoroutineScope.(CloudBackendHandle) -> R,
): R = coroutineScope {
    val trustedProxies = validateTransportConfig(config)
    val loadedTls = config.tls?.let(::loadPemKeyStore)

    var resolvedBackendUrl = config.publicBaseUrl?.trimEnd('/').orEmpty()
    val activeHub = environmentHub ?: EnvironmentConnectionHub(
        tokenStore = tokenStore,
        config = config.environmentHub,
        backendUrlProvider = { resolvedBackendUrl },
    )
    val boundEnvironmentBridge = CloudEnvironmentBridgeRegistry.get(services.sessionRepository)
    boundEnvironmentBridge?.attachHub(activeHub)

    val ownedOpenAiHttpClient = if (openAiDeviceAuthGateway == null) {
        createPlatformHttpClient {
            followRedirects = false
            install(HttpTimeout) {
                connectTimeoutMillis = 15_000
                requestTimeoutMillis = 30_000
                socketTimeoutMillis = 30_000
            }
        }
    } else {
        null
    }
    val deviceAuthGateway = openAiDeviceAuthGateway
        ?: KtorOpenAiDeviceAuthGateway(config.openAiOAuth, requireNotNull(ownedOpenAiHttpClient))

    val connectionsMutex = Mutex()
    val activeRpcSessions: MutableSet<DefaultWebSocketServerSession> = ConcurrentHashMap.newKeySet()
    var stopping = false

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
        installCloudSecurityAndAuthPlugins(config, trustedProxies, database, tokenStore)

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
                activeHub = activeHub,
                oauthCallbackHub = oauthCallbackHub,
                deviceAuthGateway = deviceAuthGateway,
                checkRedisReady = checkRedisReady,
                checkRabbitMqReady = checkRabbitMqReady,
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
                                activeRpcSessions.add(wsSession)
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
                        services.register(this, allowAgentSql = principal.allowAgentSql)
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
    try {
        engine.startSuspend(wait = false)
        val boundPort = engine.engine.resolvedConnectors().single().port
        if (resolvedBackendUrl.isEmpty()) {
            val scheme = if (loadedTls != null) "https" else "http"
            resolvedBackendUrl = "$scheme://${config.host}:$boundPort"
        }
        val activeTurnWatchdog = if (turnStore != null && mqBroker != null) {
            val workerScope = supervisorChildScope().also { turnWorkerScope = it }
            startCloudTurnWorkers(
                workerScope = workerScope,
                config = config,
                database = database,
                services = services,
                turnStore = turnStore,
                mqBroker = mqBroker,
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
            ),
        )
    } catch (failure: Throwable) {
        primaryError = failure
        throw failure
    } finally {
        try {
            withContext(NonCancellable) {
                val toClose = connectionsMutex.withLock {
                    stopping = true
                    activeRpcSessions.toList()
                }
                try {
                    try {
                        turnWorkerScope?.cancelAndJoin()
                    } finally {
                        boundEnvironmentBridge?.detachHub(activeHub)
                        coroutineScope {
                            val rpcClosers = toClose.map { wsSession ->
                                async {
                                    runCatching {
                                        val closedCleanly = withTimeoutOrNull(1.seconds) {
                                            wsSession.close(CloseReason(CloseReason.Codes.NORMAL, ""))
                                            true
                                        }
                                        if (closedCleanly != true) wsSession.cancel()
                                    }
                                }
                            }
                            val hubCloser = async { activeHub.closeAll() }
                            (rpcClosers + hubCloser).awaitAll()
                        }
                    }
                } finally {
                    try {
                        engine.stopSuspend(gracePeriodMillis = 200, timeoutMillis = 2_000)
                    } finally {
                        ownedOpenAiHttpClient?.close()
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
    mqBroker: MqBroker,
    enableTurnWakeupWorker: Boolean,
    enableTurnWatchdog: Boolean,
): TurnWatchdog {
    val watchdog = TurnWatchdog(
        turnStore = turnStore,
        mq = mqBroker,
        sessionRepository = services.sessionRepository,
        inspectAgent = { agentId -> inspectPostgresAgentSnapshot(database, agentId) },
    )
    if (enableTurnWakeupWorker) {
        val wakeupWorker = TurnWakeupWorker(
            mq = mqBroker,
            prefetch = config.turnWakeupPrefetch,
        ) { agentId ->
            handleCloudTurnWakeup(
                agentId = agentId,
                database = database,
                turnStore = turnStore,
                sessionRepository = services.sessionRepository,
            )
        }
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

private fun BackendServices.register(route: KrpcRoute, allowAgentSql: Boolean) {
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
        allowAgentSql = allowAgentSql,
    )
}
