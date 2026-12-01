@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.TurnWakeupWorker
import io.github.stream29.kodex.agentturn.core.TurnWatchdog
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.env.protocol.validateFrontendRole
import io.github.stream29.kodex.rpc.client.RpcWireSerializers
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.websocket.WebSocketRpcTransport
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.coroutines.supervisorChildScope
import io.github.stream29.kodex.utils.mq.MqBroker
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.http.CacheControl
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.http.auth.parseAuthorizationHeader
import io.ktor.http.content.CachingOptions
import io.ktor.http.content.EntityTagVersion
import io.ktor.http.content.LastModifiedVersion
import io.ktor.http.content.versions
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.application.isHandled
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.auth.authentication
import io.ktor.server.auth.bearer
import io.ktor.server.auth.principal
import io.ktor.server.auth.session
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.http.content.CompressedFileType
import io.ktor.server.http.content.staticFiles
import io.ktor.server.http.content.staticResources
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.plugins.cachingheaders.CachingHeaders
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.conditionalheaders.ConditionalHeaders
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.queryString
import io.ktor.server.request.receiveNullable
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sessions.SessionSerializer
import io.ktor.server.sessions.Sessions
import io.ktor.server.sessions.cookie
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.util.toMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.rpc.krpc.rpcServerConfig
import kotlinx.rpc.krpc.serialization.json.json as krpcJson
import kotlinx.rpc.krpc.server.KrpcServer
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.time.Duration.Companion.seconds

private val serverLogger = KotlinLogging.logger {}

internal const val CloudSessionCookieName: String = "kodex_session"
internal const val MaxJsonBodyBytes: Int = 16_384

private const val AgentBearerAuth: String = "agent-bearer"
private const val FrontendBearerAuth: String = "frontend-bearer"
private const val FrontendSessionAuth: String = "frontend-session"

private val ApplicationWasm: ContentType = ContentType("application", "wasm")

@OptIn(ExperimentalSerializationApi::class)
internal val WireJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

@Serializable
internal data class CloudSessionCookie(val sessionId: String)

@Serializable
internal data class CloudErrorResponse(val error: String)

@Serializable
private data class HealthzResponse(
    val status: String,
    @SerialName("business_protocol") val businessProtocol: String,
    @SerialName("backend_instance_id") val backendInstanceId: String,
)

@Serializable
private data class ReadyzResponse(
    val status: String,
    @SerialName("business_protocol") val businessProtocol: String,
    val postgres: Boolean,
    val redis: Boolean,
    val rabbitmq: Boolean,
)

@Serializable
internal data class LoginRequest(val token: String? = null)

@Serializable
internal data class DevicePollRequest(
    @SerialName("device_auth_id") val deviceAuthId: String? = null,
    @SerialName("user_code") val userCode: String? = null,
)

@Serializable
private data class OAuthConfigResponse(
    @SerialName("public_base_url") val publicBaseUrl: String,
    @SerialName("mcp_callback_url") val mcpCallbackUrl: String,
    @SerialName("openai_callback_url") val openAiCallbackUrl: String,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
private data class RevokeEnvironmentResponse(
    @SerialName("environment_id") val environmentId: String,
    val revoked: Boolean,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val error: String? = null,
)

private data class AuthenticatedPrincipal(
    val tokenId: String,
    val label: String?,
    val role: TokenRole,
    val boundEnvironmentId: EnvironmentId?,
    val viaCookie: Boolean,
    val allowAgentSql: Boolean,
)

private data class AgentPrincipal(val tokenContext: AuthenticatedTokenContext)

internal val NoStoreHeadersPlugin = createRouteScopedPlugin("NoStoreHeaders") {
    onCallRespond { call, _ ->
        if (call.response.headers[HttpHeaders.CacheControl] == null) {
            call.response.headers.append(HttpHeaders.CacheControl, "no-store", safeOnly = false)
        }
    }
}

internal val RpcProtocolVersionPlugin = createRouteScopedPlugin("RpcProtocolVersion") {
    onCall { call ->
        val queryProtocol = call.request.queryParameters["protocol"]
        val headerProtocol = call.request.headers.getAll("X-Kodex-Protocol")?.singleOrNull()
        val protocolValid = (queryProtocol == null || queryProtocol == BackendBusinessProtocol) &&
            (headerProtocol == null || headerProtocol == BackendBusinessProtocol)
        if (!protocolValid) {
            call.respondNoStore(
                HttpStatusCode.UpgradeRequired,
                CloudErrorResponse("Incompatible business protocol. Expected $BackendBusinessProtocol."),
            )
        }
    }
}

internal fun Application.installCloudJsonAndStatusPages() {
    install(ContentNegotiation) { json(WireJson) }
    install(StatusPages) {
        exception<PayloadTooLargeException> { call, _ ->
            call.respondNoStore(HttpStatusCode.PayloadTooLarge, CloudErrorResponse("Request body exceeds $MaxJsonBodyBytes bytes."))
        }
        exception<BadRequestException> { call, _ ->
            call.respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse("Invalid JSON request body."))
        }
        exception<ContentTransformationException> { call, _ ->
            call.respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse("Invalid JSON request body."))
        }
        exception<Throwable> { call, cause ->
            if (cause is CancellationException) throw cause
            serverLogger.error(cause) { "Unhandled error on ${call.request.httpMethod.value} ${call.request.path()}" }
            call.respondNoStore(HttpStatusCode.InternalServerError, CloudErrorResponse("Internal server error."))
        }
    }
}

public actual suspend fun <R> withCloudBackendServer(
    config: CloudBackendServerConfig,
    database: PostgresDatabase,
    tokenStore: PostgresDeviceTokenStore,
    services: BackendServices,
    oauthCallbackHub: CloudOAuthCallbackHub,
    checkRedisReady: suspend () -> Boolean,
    checkRabbitMqReady: suspend () -> Boolean,
    openAiDeviceAuthGateway: OpenAiDeviceAuthGateway?,
    environmentHub: EnvironmentConnectionHub?,
    turnStore: TurnStore?,
    mqBroker: MqBroker?,
    enableTurnWakeupWorker: Boolean,
    enableTurnWatchdog: Boolean,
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
        HttpClient(CIO) { followRedirects = false }
    } else {
        null
    }
    val deviceAuthGateway = openAiDeviceAuthGateway
        ?: KtorOpenAiDeviceAuthGateway(config.openAiOAuth, requireNotNull(ownedOpenAiHttpClient))

    val connectionsMutex = Mutex()
    val activeTransports = mutableSetOf<WebSocketRpcTransport>()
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

        install(DefaultHeaders) {
            header("X-Content-Type-Options", "nosniff")
        }

        install(CallLogging) {
            // Log only method, path, and status — never query strings, cookies, or Authorization headers.
            format { call ->
                val status = call.response.status()?.value ?: 0
                "${call.request.httpMethod.value} ${call.request.path()} -> $status"
            }
        }

        install(Sessions) {
            cookie<CloudSessionCookie>(CloudSessionCookieName) {
                serializer = object : SessionSerializer<CloudSessionCookie> {
                    override fun serialize(session: CloudSessionCookie): String = session.sessionId
                    override fun deserialize(text: String): CloudSessionCookie = CloudSessionCookie(text)
                }
                cookie.encoding = CookieEncoding.RAW
                cookie.maxAgeInSeconds = config.sessionTtlSeconds
                cookie.path = "/"
                cookie.secure = config.tls != null
                cookie.httpOnly = true
                cookie.extensions["SameSite"] = "Lax"
            }
        }

        install(Authentication) {
            bearer(AgentBearerAuth) {
                authHeader { call -> call.singleAuthHeaderOrNull() }
                authenticate { credential ->
                    val rawToken = credential.token.trim()
                    if (rawToken.isEmpty()) {
                        return@authenticate rejectAuth(HttpStatusCode.Unauthorized, "EnvironmentAgent Bearer token is required.")
                    }
                    val tokenContext = withContext(Dispatchers.IO) { tokenStore.verifyTokenContext(rawToken) }
                    if (tokenContext == null || tokenContext.revoked) {
                        return@authenticate rejectAuth(HttpStatusCode.Unauthorized, "Invalid or revoked EnvironmentAgent token.")
                    }
                    if (tokenContext.role != TokenRole.EnvironmentAgent) {
                        return@authenticate rejectAuth(
                            HttpStatusCode.Forbidden,
                            "Token role ${tokenContext.role} is forbidden on $AgentConnectWebSocketPath.",
                        )
                    }
                    AgentPrincipal(tokenContext)
                }
            }

            bearer(FrontendBearerAuth) {
                authHeader { call -> call.singleAuthHeaderOrNull() }
                skipWhen { call -> !call.hasBearerHeader() }
                authenticate { credential ->
                    val rawToken = credential.token.trim()
                    val tokenContext = if (rawToken.isNotEmpty()) {
                        withContext(Dispatchers.IO) { tokenStore.verifyTokenContext(rawToken) }
                    } else {
                        null
                    }
                    if (tokenContext == null || tokenContext.revoked) {
                        return@authenticate rejectAuth(HttpStatusCode.Unauthorized, "Invalid or revoked device token.")
                    }
                    if (!validateFrontendRole(tokenContext, allowAgentSql = true)) {
                        return@authenticate rejectAuth(
                            HttpStatusCode.Forbidden,
                            "Token role ${tokenContext.role} is not permitted on frontend APIs.",
                        )
                    }
                    AuthenticatedPrincipal(
                        tokenId = tokenContext.tokenId,
                        label = null,
                        role = tokenContext.role,
                        boundEnvironmentId = tokenContext.boundEnvironmentId,
                        viaCookie = false,
                        allowAgentSql = true,
                    )
                }
            }

            session<CloudSessionCookie>(FrontendSessionAuth) {
                skipWhen { call -> call.isHandled || call.hasBearerHeader() }
                validate { sessionCookie ->
                    val sessionId = sessionCookie.sessionId.trim()
                    if (sessionId.isEmpty()) return@validate null
                    val isRpcWebSocket = request.path() == "/rpc/v1"
                    val originHeaders = request.headers.getAll(HttpHeaders.Origin)
                    if (originHeaders != null && originHeaders.size > 1) {
                        return@validate rejectAuth(HttpStatusCode.Forbidden, "Cross-origin request rejected.")
                    }
                    val origin = originHeaders?.singleOrNull()
                    val effectiveOrigin = resolveEffectiveOrigin(this, config, trustedProxies)
                    if (isRpcWebSocket) {
                        if (origin == null || !originsMatch(origin, effectiveOrigin.origin)) {
                            return@validate rejectAuth(HttpStatusCode.Forbidden, "Cross-origin WebSocket upgrade rejected.")
                        }
                    } else if (origin != null && !originsMatch(origin, effectiveOrigin.origin)) {
                        return@validate rejectAuth(HttpStatusCode.Forbidden, "Cross-origin request rejected.")
                    }
                    val record = withContext(Dispatchers.IO) { tokenStore.verifyBrowserSession(sessionId) }
                        ?: return@validate null
                    if (record.role == TokenRole.EnvironmentAgent) {
                        return@validate rejectAuth(
                            HttpStatusCode.Forbidden,
                            "EnvironmentAgent tokens are forbidden on frontend endpoints.",
                        )
                    }
                    AuthenticatedPrincipal(
                        tokenId = record.tokenId,
                        label = record.label,
                        role = record.role,
                        boundEnvironmentId = record.boundEnvironmentId,
                        viaCookie = true,
                        allowAgentSql = false,
                    )
                }
                challenge {
                    if (!call.isHandled) {
                        call.respondNoStore(HttpStatusCode.Unauthorized, CloudErrorResponse("Authentication required."))
                    }
                }
            }
        }

        install(WebSockets) {
            maxFrameSize = 16L * 1024L * 1024L
            pingPeriod = 30.seconds
            timeout = 60.seconds
        }

        install(ConditionalHeaders) {
            version { call, content ->
                val path = call.request.path()
                if (isStaticWebPath(path) && content.versions.none { it is EntityTagVersion }) {
                    val length = content.contentLength ?: -1L
                    val lastMod = content.versions
                        .filterIsInstance<LastModifiedVersion>()
                        .firstOrNull()?.lastModified?.timestamp ?: 0L
                    val encoding = content.headers[HttpHeaders.ContentEncoding] ?: "identity"
                    val etagHash = sha256Hex("$path:$length:$lastMod:$encoding").take(24)
                    listOf(EntityTagVersion(etagHash))
                } else {
                    emptyList()
                }
            }
        }

        install(CachingHeaders) {
            options { call, content ->
                val path = call.request.path()
                if (!isStaticWebPath(path)) return@options null
                val ct = content.contentType?.withoutParameters()
                when {
                    ct == ContentType.Text.Html || path == "/" || path.endsWith(".html", ignoreCase = true) ->
                        CachingOptions(CacheControl.NoCache(null))

                    ct == ApplicationWasm ||
                        ct == ContentType.Application.JavaScript ||
                        ct == ContentType.Text.JavaScript ||
                        ct == ContentType.Text.CSS ||
                        path.endsWith(".wasm", ignoreCase = true) ||
                        path.endsWith(".js", ignoreCase = true) ||
                        path.endsWith(".css", ignoreCase = true) ->
                        CachingOptions(
                            CacheControl.MaxAge(
                                maxAgeSeconds = 31_536_000,
                                visibility = CacheControl.Visibility.Public,
                            ),
                        )

                    else -> CachingOptions(CacheControl.MaxAge(maxAgeSeconds = 3600, visibility = CacheControl.Visibility.Public))
                }
            }
        }

        suspend fun ApplicationCall.resolveOptionalSessionPrincipal(): AuthenticatedPrincipal? {
            val bearer = (singleAuthHeaderOrNull() as? HttpAuthHeader.Single)
                ?.takeIf { it.authScheme.equals("Bearer", ignoreCase = true) }
                ?.blob
                ?.trim()
            if (!bearer.isNullOrEmpty()) {
                val record = withContext(Dispatchers.IO) { tokenStore.verifyDeviceToken(bearer) }
                return record?.let {
                    AuthenticatedPrincipal(
                        tokenId = it.tokenId,
                        label = it.label,
                        role = it.role,
                        boundEnvironmentId = it.boundEnvironmentId,
                        viaCookie = false,
                        allowAgentSql = it.role == TokenRole.FrontendClient || it.role == TokenRole.AgentCli,
                    )
                }
            }
            val sessionCookie = sessions.get<CloudSessionCookie>()?.sessionId?.trim()
            if (!sessionCookie.isNullOrEmpty()) {
                val record = withContext(Dispatchers.IO) { tokenStore.verifyBrowserSession(sessionCookie) }
                return record?.let {
                    AuthenticatedPrincipal(
                        tokenId = it.tokenId,
                        label = it.label,
                        role = it.role,
                        boundEnvironmentId = it.boundEnvironmentId,
                        viaCookie = true,
                        allowAgentSql = false,
                    )
                }
            }
            return null
        }

        suspend fun DefaultWebSocketServerSession.serveKrpc() {
            val principal = call.principal<AuthenticatedPrincipal>()!!
            val transport = WebSocketRpcTransport(this, coroutineContext)
            try {
                val admitted = connectionsMutex.withLock {
                    if (stopping) false else {
                        activeTransports.add(transport)
                        true
                    }
                }
                if (!admitted) return
                val rpcServer = object : KrpcServer(
                    rpcServerConfig {
                        serialization {
                            krpcJson {
                                serializersModule = RpcWireSerializers
                            }
                        }
                    },
                    transport,
                ) {}
                services.register(rpcServer, allowAgentSql = principal.allowAgentSql)
                transport.awaitClosed()
            } finally {
                withContext(NonCancellable) {
                    try {
                        transport.shutdown()
                    } finally {
                        connectionsMutex.withLock { activeTransports.remove(transport) }
                    }
                }
            }
        }

        routing {
            route("/healthz") {
                install(NoStoreHeadersPlugin)
                get {
                    call.respond(
                        HttpStatusCode.OK,
                        HealthzResponse(
                            status = "ok",
                            businessProtocol = BackendBusinessProtocol,
                            backendInstanceId = activeHub.backendInstanceId.value,
                        ),
                    )
                }
            }

            route("/readyz") {
                install(NoStoreHeadersPlugin)
                get {
                    val pgOk = runCatching {
                        withContext(Dispatchers.IO) {
                            database.transaction { exec("SELECT 1") { it.next() } == true }
                        }
                    }.getOrDefault(false)
                    val redisOk = runCatching { checkRedisReady() }.getOrDefault(false)
                    val rabbitOk = runCatching { checkRabbitMqReady() }.getOrDefault(false)
                    val ready = pgOk && redisOk && rabbitOk
                    val status = if (ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
                    call.respond(
                        status,
                        ReadyzResponse(
                            status = if (ready) "ready" else "not_ready",
                            businessProtocol = BackendBusinessProtocol,
                            postgres = pgOk,
                            redis = redisOk,
                            rabbitmq = rabbitOk,
                        ),
                    )
                }
            }

            route("/api/v1") {
                install(NoStoreHeadersPlugin)
                install(RequestBodyLimit) {
                    bodyLimit { MaxJsonBodyBytes.toLong() }
                }

                get("/auth/session") {
                    val principal = call.resolveOptionalSessionPrincipal()
                    if (principal != null && principal.role == TokenRole.EnvironmentAgent) {
                        call.respond(HttpStatusCode.Forbidden, CloudErrorResponse("EnvironmentAgent tokens are forbidden on frontend endpoints."))
                        return@get
                    }
                    val payload = if (principal != null) {
                        CloudSessionAuthInfo(
                            authenticated = true,
                            businessProtocol = BackendBusinessProtocol,
                            workingDirectory = config.workingDirectory,
                            tokenLabel = principal.label,
                            backendInstanceId = activeHub.backendInstanceId.value,
                        )
                    } else {
                        CloudSessionAuthInfo(authenticated = false, businessProtocol = BackendBusinessProtocol)
                    }
                    call.respond(HttpStatusCode.OK, payload)
                }

                post("/auth/login") {
                    val token = call.receiveNullable<LoginRequest>()?.token?.trim()
                    if (token.isNullOrEmpty()) {
                        call.respond(HttpStatusCode.BadRequest, CloudErrorResponse("Device token is required."))
                        return@post
                    }
                    val record = withContext(Dispatchers.IO) { tokenStore.verifyDeviceToken(token) }
                    if (record == null) {
                        call.respond(HttpStatusCode.Unauthorized, CloudErrorResponse("Invalid or revoked device token."))
                        return@post
                    }
                    if (record.role != TokenRole.FrontendClient) {
                        call.respond(HttpStatusCode.Forbidden, CloudErrorResponse("Token role ${record.role} is not permitted for browser login."))
                        return@post
                    }
                    val sessionId = withContext(Dispatchers.IO) {
                        tokenStore.createBrowserSession(record.tokenId, config.sessionTtlSeconds)
                    }
                    val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
                    call.appendBrowserSessionCookie(
                        value = sessionId,
                        maxAgeSeconds = config.sessionTtlSeconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        secure = effectiveOrigin.isSecure,
                    )
                    call.respond(
                        HttpStatusCode.OK,
                        CloudSessionAuthInfo(
                            authenticated = true,
                            businessProtocol = BackendBusinessProtocol,
                            workingDirectory = config.workingDirectory,
                            tokenLabel = record.label,
                            backendInstanceId = activeHub.backendInstanceId.value,
                        ),
                    )
                }

                post("/auth/logout") {
                    val sessionId = call.sessions.get<CloudSessionCookie>()?.sessionId
                    if (!sessionId.isNullOrBlank()) {
                        withContext(Dispatchers.IO) { tokenStore.revokeBrowserSession(sessionId) }
                    }
                    val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
                    call.appendBrowserSessionCookie(value = "", maxAgeSeconds = 0, secure = effectiveOrigin.isSecure)
                    call.respond(HttpStatusCode.NoContent)
                }

                authenticate(FrontendBearerAuth, FrontendSessionAuth) {
                    get("/oauth/config") {
                        val base = resolveEffectiveOrigin(call, config, trustedProxies).effectivePublicBaseUrl
                        call.respond(
                            HttpStatusCode.OK,
                            OAuthConfigResponse(
                                publicBaseUrl = base,
                                mcpCallbackUrl = "$base$CloudMcpOAuthCallbackPath",
                                openAiCallbackUrl = "$base$CloudOpenAiOAuthCallbackPath",
                            ),
                        )
                    }

                    post("/oauth/openai/probe") {
                        val base = resolveEffectiveOrigin(call, config, trustedProxies).effectivePublicBaseUrl
                        val httpsCallbackUrl = "$base$CloudOpenAiOAuthCallbackPath".takeIf {
                            base.startsWith("https://", ignoreCase = true)
                        }
                        call.respond(
                            HttpStatusCode.OK,
                            OpenAiCloudAuthProbeResponse(
                                mode = if (httpsCallbackUrl != null) "https_callback" else "device_code",
                                callbackUrl = httpsCallbackUrl,
                                deviceAuthSupported = true,
                            ),
                        )
                    }

                    post("/oauth/openai/device/start") {
                        val started = try {
                            deviceAuthGateway.startDeviceAuth()
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (failure: Exception) {
                            serverLogger.warn { "OpenAI device auth start failed: ${failure.message}" }
                            call.respond(
                                HttpStatusCode.BadGateway,
                                CloudErrorResponse(failure.message ?: "Failed to start device authorization."),
                            )
                            return@post
                        }
                        call.respond(HttpStatusCode.OK, started)
                    }

                    post("/oauth/openai/device/poll") {
                        val body = call.receiveNullable<DevicePollRequest>()
                        val deviceAuthId = body?.deviceAuthId?.trim()
                        val userCode = body?.userCode?.trim()
                        if (deviceAuthId.isNullOrEmpty()) {
                            call.respond(HttpStatusCode.BadRequest, CloudErrorResponse("device_auth_id is required."))
                            return@post
                        }
                        val poll = try {
                            deviceAuthGateway.pollDeviceAuth(deviceAuthId = deviceAuthId, userCode = userCode)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (failure: Exception) {
                            serverLogger.warn { "OpenAI device auth poll failed." }
                            OpenAiDeviceAuthPollResponse(status = "failed", error = failure.message ?: "Device auth poll failed.")
                        }
                        call.respond(HttpStatusCode.OK, poll)
                    }

                    get("/environments") {
                        val descriptors = withContext(Dispatchers.IO) { activeHub.refreshEnvironments() }
                        call.respond(HttpStatusCode.OK, descriptors)
                    }

                    post("/environments/{id}/revoke") {
                        val rawId = call.parameters["id"]?.trim()
                        if (rawId.isNullOrEmpty()) {
                            call.respond(HttpStatusCode.BadRequest, CloudErrorResponse("Environment ID is required."))
                            return@post
                        }
                        if (rawId == BuiltInLocalEnvironmentIdValue) {
                            call.respond(
                                HttpStatusCode.BadRequest,
                                RevokeEnvironmentResponse(
                                    environmentId = rawId,
                                    revoked = false,
                                    error = "Built-in 'local' environment cannot be revoked.",
                                ),
                            )
                            return@post
                        }
                        val revoked = activeHub.revokeEnvironment(EnvironmentId(rawId))
                        call.respond(HttpStatusCode.OK, RevokeEnvironmentResponse(environmentId = rawId, revoked = revoked))
                    }
                }
            }

            for (callbackPath in listOf(CloudMcpOAuthCallbackPath, CloudOpenAiOAuthCallbackPath)) {
                route(callbackPath) {
                    install(NoStoreHeadersPlugin)
                    get {
                        call.response.header("Referrer-Policy", "no-referrer")
                        val rawQuery = call.request.queryString()
                        val queryMap = call.request.queryParameters.toMap()
                        val accepted = oauthCallbackHub.handleCallback(
                            path = callbackPath,
                            query = queryMap,
                            rawQuery = rawQuery,
                        )
                        val html = if (accepted) OAuthCallbackSuccessHtml else OAuthCallbackRejectedHtml
                        val status = if (accepted) HttpStatusCode.OK else HttpStatusCode.BadRequest
                        call.respondText(
                            text = html,
                            contentType = ContentType.Text.Html.withParameter("charset", "utf-8"),
                            status = status,
                        )
                    }
                }
            }

            route("/rpc/v1") {
                install(NoStoreHeadersPlugin)
                install(RpcProtocolVersionPlugin)
                authenticate(FrontendBearerAuth, FrontendSessionAuth) {
                    webSocket {
                        serveKrpc()
                    }
                    get {
                        call.respond(
                            HttpStatusCode.BadRequest,
                            CloudErrorResponse("WebSocket upgrade required."),
                        )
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
                        call.respond(
                            HttpStatusCode.BadRequest,
                            CloudErrorResponse("WebSocket upgrade required."),
                        )
                    }
                }
            }

            if (config.staticDir != null) {
                val rootDir = File(config.staticDir)
                require(rootDir.isDirectory) { "Static web directory does not exist: ${config.staticDir}" }
                staticFiles("/", rootDir) {
                    default("index.html")
                    preCompressed(CompressedFileType.BROTLI, CompressedFileType.GZIP)
                    contentType { file ->
                        val baseName = file.name.removeSuffix(".br").removeSuffix(".gz")
                        if (baseName.endsWith(".wasm", ignoreCase = true)) ApplicationWasm else null
                    }
                }
            } else {
                staticResources("/", "static/web") {
                    default("index.html")
                    preCompressed(CompressedFileType.BROTLI, CompressedFileType.GZIP)
                    contentType { url ->
                        val basePath = url.path.removeSuffix(".br").removeSuffix(".gz")
                        if (basePath.endsWith(".wasm", ignoreCase = true)) ApplicationWasm else null
                    }
                }
            }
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
            watchdog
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
                    activeTransports.toList()
                }
                try {
                    try {
                        turnWorkerScope?.cancelAndJoin()
                    } finally {
                        boundEnvironmentBridge?.detachHub(activeHub)
                        coroutineScope {
                            val rpcClosers = toClose.map { async { it.shutdown() } }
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

private fun ApplicationCall.singleAuthHeaderOrNull(): HttpAuthHeader? =
    request.headers.getAll(HttpHeaders.Authorization)
        ?.singleOrNull()
        ?.let { raw -> runCatching { parseAuthorizationHeader(raw) }.getOrNull() }

private fun ApplicationCall.hasBearerHeader(): Boolean =
    (singleAuthHeaderOrNull() as? HttpAuthHeader.Single)
        ?.authScheme.equals("Bearer", ignoreCase = true)

private suspend fun ApplicationCall.rejectAuth(status: HttpStatusCode, message: String): Nothing? {
    respondNoStore(status, CloudErrorResponse(message))
    authentication.challenge.complete()
    return null
}

private suspend inline fun <reified T : Any> ApplicationCall.respondNoStore(status: HttpStatusCode, payload: T) {
    if (response.headers[HttpHeaders.CacheControl] == null) {
        response.headers.append(HttpHeaders.CacheControl, "no-store", safeOnly = false)
    }
    respond(status, payload)
}

private fun ApplicationCall.appendBrowserSessionCookie(value: String, maxAgeSeconds: Int, secure: Boolean) {
    response.cookies.append(
        Cookie(
            name = CloudSessionCookieName,
            value = value,
            maxAge = maxAgeSeconds,
            path = "/",
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Lax"),
        ),
    )
}

private fun isStaticWebPath(path: String): Boolean =
    !path.startsWith("/api/") &&
        !path.startsWith("/rpc/") &&
        !path.startsWith("/agent/") &&
        !path.startsWith("/oauth/") &&
        path != "/healthz" &&
        path != "/readyz"

private val OAuthCallbackSuccessHtml: String = """
    <!doctype html>
    <html lang="en">
    <head><meta charset="utf-8"><title>Kodex Authorization Complete</title></head>
    <body>
    <h1>Authorization received</h1>
    <p>You may close this window and return to Kodex.</p>
    </body>
    </html>
""".trimIndent()

private val OAuthCallbackRejectedHtml: String = """
    <!doctype html>
    <html lang="en">
    <head><meta charset="utf-8"><title>Kodex Authorization Rejected</title></head>
    <body>
    <h1>Authorization callback rejected</h1>
    <p>This authorization link is invalid, expired, or has already been used.</p>
    </body>
    </html>
""".trimIndent()
