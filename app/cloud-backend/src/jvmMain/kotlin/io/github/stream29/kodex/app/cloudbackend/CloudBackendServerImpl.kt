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
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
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
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.CachingOptions
import io.ktor.http.content.EntityTagVersion
import io.ktor.http.content.LastModifiedVersion
import io.ktor.http.content.versions
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.http.content.CompressedFileType
import io.ktor.server.http.content.staticFiles
import io.ktor.server.http.content.staticResources
import io.ktor.server.netty.Netty
import io.ktor.server.plugins.cachingheaders.CachingHeaders
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.conditionalheaders.ConditionalHeaders
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.queryString
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.pingPeriod
import io.ktor.server.websocket.timeout
import io.ktor.server.websocket.webSocket
import io.ktor.util.AttributeKey
import io.ktor.util.toMap
import io.ktor.utils.io.readRemaining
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
import kotlinx.io.readByteArray
import kotlinx.rpc.krpc.rpcServerConfig
import kotlinx.rpc.krpc.serialization.json.json
import kotlinx.rpc.krpc.server.KrpcServer
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import kotlin.time.Duration.Companion.seconds

private val serverLogger = KotlinLogging.logger {}

internal const val CloudSessionCookieName: String = "kodex_session"
private const val MaxJsonBodyBytes: Int = 16_384

private val ApplicationWasm: ContentType = ContentType("application", "wasm")

@OptIn(ExperimentalSerializationApi::class)
private val WireJson: Json = Json {
    encodeDefaults = true
    explicitNulls = true
    ignoreUnknownKeys = true
}

private data class AuthenticatedPrincipal(
    val tokenId: String,
    val label: String?,
    val role: TokenRole,
    val boundEnvironmentId: EnvironmentId?,
    val viaCookie: Boolean,
    val allowAgentSql: Boolean,
) {
    fun toTokenContext(): AuthenticatedTokenContext = AuthenticatedTokenContext(
        tokenId = tokenId,
        role = role,
        boundEnvironmentId = boundEnvironmentId,
        revoked = false,
    )
}

private val PrincipalKey = AttributeKey<AuthenticatedPrincipal>("KodexCloudPrincipal")
private val AgentTokenContextKey = AttributeKey<AuthenticatedTokenContext>("KodexAgentTokenContext")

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
        install(CallLogging) {
            // Log only method, path, and status — never query strings, cookies, or Authorization headers.
            format { call ->
                val status = call.response.status()?.value ?: 0
                "${call.request.httpMethod.value} ${call.request.path()} -> $status"
            }
        }

        install(StatusPages) {
            exception<Throwable> { call, cause ->
                if (cause is CancellationException) throw cause
                serverLogger.error(cause) { "Unhandled error on ${call.request.httpMethod.value} ${call.request.path()}" }
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondJson(
                    HttpStatusCode.InternalServerError,
                    buildJsonObject { put("error", "Internal server error.") }.toString(),
                )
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

        suspend fun ApplicationCall.authenticateRequest(): AuthenticatedPrincipal? {
            val bearer = request.headers.getAll(HttpHeaders.Authorization)
                ?.singleOrNull()
                ?.takeIf { it.startsWith("Bearer ") }
                ?.removePrefix("Bearer ")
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
            val cookie = request.cookies[CloudSessionCookieName]
            if (!cookie.isNullOrBlank()) {
                val record = withContext(Dispatchers.IO) { tokenStore.verifyBrowserSession(cookie) }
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

        suspend fun ApplicationCall.requireAuthenticatedApi(effectiveOrigin: EffectiveRequestOrigin): AuthenticatedPrincipal? {
            val principal = authenticateRequest()
            if (principal == null) {
                respondJson(
                    HttpStatusCode.Unauthorized,
                    buildJsonObject { put("error", "Authentication required.") }.toString(),
                )
                return null
            }
            if (!validateFrontendRole(principal.toTokenContext(), allowAgentSql = true)) {
                respondJson(
                    HttpStatusCode.Forbidden,
                    buildJsonObject { put("error", "Token role ${principal.role} is not permitted on frontend APIs.") }.toString(),
                )
                return null
            }
            if (principal.viaCookie) {
                val originHeader = request.headers.getAll(HttpHeaders.Origin)?.singleOrNull()
                if (originHeader != null && !originsMatch(originHeader, effectiveOrigin.origin)) {
                    respondJson(
                        HttpStatusCode.Forbidden,
                        buildJsonObject { put("error", "Cross-origin request rejected.") }.toString(),
                    )
                    return null
                }
            }
            return principal
        }

        suspend fun DefaultWebSocketServerSession.serveKrpc() {
            val principal = call.attributes[PrincipalKey]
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
                            json {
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

        intercept(ApplicationCallPipeline.Plugins) {
            val requestPath = call.request.path()
            if (requestPath == AgentConnectWebSocketPath) {
                val bearer = call.request.headers.getAll(HttpHeaders.Authorization)
                    ?.singleOrNull()
                    ?.takeIf { it.startsWith("Bearer ") }
                    ?.removePrefix("Bearer ")
                    ?.trim()
                if (bearer.isNullOrEmpty()) {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respondJson(
                        HttpStatusCode.Unauthorized,
                        buildJsonObject { put("error", "EnvironmentAgent Bearer token is required.") }.toString(),
                    )
                    finish()
                    return@intercept
                }
                val tokenContext = withContext(Dispatchers.IO) { tokenStore.verifyTokenContext(bearer) }
                if (tokenContext == null || tokenContext.revoked) {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respondJson(
                        HttpStatusCode.Unauthorized,
                        buildJsonObject { put("error", "Invalid or revoked EnvironmentAgent token.") }.toString(),
                    )
                    finish()
                    return@intercept
                }
                if (tokenContext.role != TokenRole.EnvironmentAgent) {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respondJson(
                        HttpStatusCode.Forbidden,
                        buildJsonObject {
                            put("error", "Token role ${tokenContext.role} is forbidden on $AgentConnectWebSocketPath.")
                        }.toString(),
                    )
                    finish()
                    return@intercept
                }
                call.attributes.put(AgentTokenContextKey, tokenContext)
                return@intercept
            }

            if (requestPath != "/rpc/v1") return@intercept

            val queryProtocol = call.request.queryParameters["protocol"]
            val headerProtocol = call.request.headers.getAll("X-Kodex-Protocol")?.singleOrNull()
            val protocolValid = when {
                queryProtocol != null && queryProtocol != BackendBusinessProtocol -> false
                headerProtocol != null && headerProtocol != BackendBusinessProtocol -> false
                else -> true
            }
            if (!protocolValid) {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondJson(
                    HttpStatusCode.UpgradeRequired,
                    buildJsonObject {
                        put("error", "Incompatible business protocol. Expected $BackendBusinessProtocol.")
                    }.toString(),
                )
                finish()
                return@intercept
            }

            val bearer = call.request.headers.getAll(HttpHeaders.Authorization)
                ?.singleOrNull()
                ?.takeIf { it.startsWith("Bearer ") }
                ?.removePrefix("Bearer ")
                ?.trim()
            if (!bearer.isNullOrEmpty()) {
                val tokenContext = withContext(Dispatchers.IO) { tokenStore.verifyTokenContext(bearer) }
                if (tokenContext == null || tokenContext.revoked) {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respondJson(
                        HttpStatusCode.Unauthorized,
                        buildJsonObject { put("error", "Invalid or revoked device token.") }.toString(),
                    )
                    finish()
                    return@intercept
                }
                if (!validateFrontendRole(tokenContext, allowAgentSql = true)) {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respondJson(
                        HttpStatusCode.Forbidden,
                        buildJsonObject {
                            put("error", "Token role ${tokenContext.role} is forbidden on /rpc/v1.")
                        }.toString(),
                    )
                    finish()
                    return@intercept
                }
                call.attributes.put(
                    PrincipalKey,
                    AuthenticatedPrincipal(
                        tokenId = tokenContext.tokenId,
                        label = null,
                        role = tokenContext.role,
                        boundEnvironmentId = tokenContext.boundEnvironmentId,
                        viaCookie = false,
                        allowAgentSql = true,
                    ),
                )
                return@intercept
            }

            val cookie = call.request.cookies[CloudSessionCookieName]
            if (!cookie.isNullOrBlank()) {
                val originHeaders = call.request.headers.getAll(HttpHeaders.Origin)
                val origin = originHeaders?.singleOrNull()
                val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
                if (origin == null || !originsMatch(origin, effectiveOrigin.origin)) {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respondJson(
                        HttpStatusCode.Forbidden,
                        buildJsonObject { put("error", "Cross-origin WebSocket upgrade rejected.") }.toString(),
                    )
                    finish()
                    return@intercept
                }
                val record = withContext(Dispatchers.IO) { tokenStore.verifyBrowserSession(cookie) }
                if (record == null) {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respondJson(
                        HttpStatusCode.Unauthorized,
                        buildJsonObject { put("error", "Invalid or expired browser session.") }.toString(),
                    )
                    finish()
                    return@intercept
                }
                if (record.role == TokenRole.EnvironmentAgent) {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.respondJson(
                        HttpStatusCode.Forbidden,
                        buildJsonObject { put("error", "EnvironmentAgent tokens are forbidden on /rpc/v1.") }.toString(),
                    )
                    finish()
                    return@intercept
                }
                call.attributes.put(
                    PrincipalKey,
                    AuthenticatedPrincipal(
                        tokenId = record.tokenId,
                        label = record.label,
                        role = record.role,
                        boundEnvironmentId = record.boundEnvironmentId,
                        viaCookie = true,
                        allowAgentSql = false,
                    ),
                )
                return@intercept
            }

            call.response.header(HttpHeaders.CacheControl, "no-store")
            call.respondJson(
                HttpStatusCode.Unauthorized,
                buildJsonObject { put("error", "Authentication required.") }.toString(),
            )
            finish()
        }

        routing {
            get("/healthz") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                call.respondJson(
                    HttpStatusCode.OK,
                    buildJsonObject {
                        put("status", "ok")
                        put("business_protocol", BackendBusinessProtocol)
                        put("backend_instance_id", activeHub.backendInstanceId.value)
                    }.toString(),
                )
            }

            get("/readyz") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val pgOk = runCatching {
                    withContext(Dispatchers.IO) {
                        database.withConnection { conn -> conn.query("SELECT 1").isNotEmpty() }
                    }
                }.getOrDefault(false)
                val redisOk = runCatching { checkRedisReady() }.getOrDefault(false)
                val rabbitOk = runCatching { checkRabbitMqReady() }.getOrDefault(false)
                val ready = pgOk && redisOk && rabbitOk
                val status = if (ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
                call.respondJson(
                    status,
                    buildJsonObject {
                        put("status", if (ready) "ready" else "not_ready")
                        put("business_protocol", BackendBusinessProtocol)
                        put("postgres", pgOk)
                        put("redis", redisOk)
                        put("rabbitmq", rabbitOk)
                    }.toString(),
                )
            }

            get("/api/v1/auth/session") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val principal = call.authenticateRequest()
                if (principal != null && principal.role == TokenRole.EnvironmentAgent) {
                    call.respondJson(
                        HttpStatusCode.Forbidden,
                        buildJsonObject { put("error", "EnvironmentAgent tokens are forbidden on frontend endpoints.") }.toString(),
                    )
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
                    CloudSessionAuthInfo(
                        authenticated = false,
                        businessProtocol = BackendBusinessProtocol,
                        workingDirectory = null,
                        tokenLabel = null,
                        backendInstanceId = null,
                    )
                }
                call.respondJson(HttpStatusCode.OK, WireJson.encodeToString(CloudSessionAuthInfo.serializer(), payload))
            }

            post("/api/v1/auth/login") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val body = call.readJsonObjectOrNull()
                val token = (body?.get("token") as? JsonPrimitive)?.contentOrNull?.trim()
                if (token.isNullOrEmpty()) {
                    call.respondJson(
                        HttpStatusCode.BadRequest,
                        buildJsonObject { put("error", "Device token is required.") }.toString(),
                    )
                    return@post
                }
                val record = withContext(Dispatchers.IO) { tokenStore.verifyDeviceToken(token) }
                if (record == null) {
                    call.respondJson(
                        HttpStatusCode.Unauthorized,
                        buildJsonObject { put("error", "Invalid or revoked device token.") }.toString(),
                    )
                    return@post
                }
                if (record.role != TokenRole.FrontendClient) {
                    call.respondJson(
                        HttpStatusCode.Forbidden,
                        buildJsonObject {
                            put("error", "Token role ${record.role} is not permitted for browser login.")
                        }.toString(),
                    )
                    return@post
                }
                val sessionId = withContext(Dispatchers.IO) {
                    tokenStore.createBrowserSession(record.tokenId, config.sessionTtlSeconds)
                }
                val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
                call.response.cookies.append(
                    Cookie(
                        name = CloudSessionCookieName,
                        value = sessionId,
                        maxAge = config.sessionTtlSeconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                        path = "/",
                        secure = effectiveOrigin.isSecure,
                        httpOnly = true,
                        extensions = mapOf("SameSite" to "Lax"),
                    ),
                )
                val payload = CloudSessionAuthInfo(
                    authenticated = true,
                    businessProtocol = BackendBusinessProtocol,
                    workingDirectory = config.workingDirectory,
                    tokenLabel = record.label,
                    backendInstanceId = activeHub.backendInstanceId.value,
                )
                call.respondJson(HttpStatusCode.OK, WireJson.encodeToString(CloudSessionAuthInfo.serializer(), payload))
            }

            post("/api/v1/auth/logout") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val cookie = call.request.cookies[CloudSessionCookieName]
                if (!cookie.isNullOrBlank()) {
                    withContext(Dispatchers.IO) { tokenStore.revokeBrowserSession(cookie) }
                }
                val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
                call.response.cookies.append(
                    Cookie(
                        name = CloudSessionCookieName,
                        value = "",
                        maxAge = 0,
                        path = "/",
                        secure = effectiveOrigin.isSecure,
                        httpOnly = true,
                        extensions = mapOf("SameSite" to "Lax"),
                    ),
                )
                call.respond(HttpStatusCode.NoContent)
            }

            get("/api/v1/oauth/config") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
                if (call.requireAuthenticatedApi(effectiveOrigin) == null) return@get
                val base = effectiveOrigin.effectivePublicBaseUrl
                call.respondJson(
                    HttpStatusCode.OK,
                    buildJsonObject {
                        put("public_base_url", base)
                        put("mcp_callback_url", "$base$CloudMcpOAuthCallbackPath")
                        put("openai_callback_url", "$base$CloudOpenAiOAuthCallbackPath")
                    }.toString(),
                )
            }

            post("/api/v1/oauth/openai/probe") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
                if (call.requireAuthenticatedApi(effectiveOrigin) == null) return@post
                val base = effectiveOrigin.effectivePublicBaseUrl
                val httpsCallbackUrl = if (base.startsWith("https://", ignoreCase = true)) {
                    "$base$CloudOpenAiOAuthCallbackPath"
                } else {
                    null
                }
                val response = OpenAiCloudAuthProbeResponse(
                    mode = if (httpsCallbackUrl != null) "https_callback" else "device_code",
                    callbackUrl = httpsCallbackUrl,
                    deviceAuthSupported = true,
                )
                call.respondJson(
                    HttpStatusCode.OK,
                    WireJson.encodeToString(OpenAiCloudAuthProbeResponse.serializer(), response),
                )
            }

            post("/api/v1/oauth/openai/device/start") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
                if (call.requireAuthenticatedApi(effectiveOrigin) == null) return@post
                val started = try {
                    deviceAuthGateway.startDeviceAuth()
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Exception) {
                    serverLogger.warn { "OpenAI device auth start failed: ${failure.message}" }
                    call.respondJson(
                        HttpStatusCode.BadGateway,
                        buildJsonObject { put("error", failure.message ?: "Failed to start device authorization.") }.toString(),
                    )
                    return@post
                }
                call.respondJson(
                    HttpStatusCode.OK,
                    WireJson.encodeToString(OpenAiDeviceAuthStartResponse.serializer(), started),
                )
            }

            post("/api/v1/oauth/openai/device/poll") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
                if (call.requireAuthenticatedApi(effectiveOrigin) == null) return@post
                val body = call.readJsonObjectOrNull()
                val deviceAuthId = (body?.get("device_auth_id") as? JsonPrimitive)?.contentOrNull?.trim()
                val userCode = (body?.get("user_code") as? JsonPrimitive)?.contentOrNull?.trim()
                if (deviceAuthId.isNullOrEmpty()) {
                    call.respondJson(
                        HttpStatusCode.BadRequest,
                        buildJsonObject { put("error", "device_auth_id is required.") }.toString(),
                    )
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
                call.respondJson(
                    HttpStatusCode.OK,
                    WireJson.encodeToString(OpenAiDeviceAuthPollResponse.serializer(), poll),
                )
            }

            for (callbackPath in listOf(CloudMcpOAuthCallbackPath, CloudOpenAiOAuthCallbackPath)) {
                get(callbackPath) {
                    call.response.header(HttpHeaders.CacheControl, "no-store")
                    call.response.header("Referrer-Policy", "no-referrer")
                    call.response.header("X-Content-Type-Options", "nosniff")
                    val rawQuery = call.request.queryString()
                    val queryMap = call.request.queryParameters.toMap()
                    val accepted = oauthCallbackHub.handleCallback(
                        path = callbackPath,
                        query = queryMap,
                        rawQuery = rawQuery,
                    )
                    if (accepted) {
                        call.respondText(
                            text = OAuthCallbackSuccessHtml,
                            contentType = ContentType.Text.Html.withParameter("charset", "utf-8"),
                            status = HttpStatusCode.OK,
                        )
                    } else {
                        call.respondText(
                            text = OAuthCallbackRejectedHtml,
                            contentType = ContentType.Text.Html.withParameter("charset", "utf-8"),
                            status = HttpStatusCode.BadRequest,
                        )
                    }
                }
            }

            get("/api/v1/environments") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
                if (call.requireAuthenticatedApi(effectiveOrigin) == null) return@get
                val descriptors = withContext(Dispatchers.IO) { activeHub.refreshEnvironments() }
                call.respondJson(
                    HttpStatusCode.OK,
                    EnvironmentControlJson.encodeToString(
                        ListSerializer(EnvironmentDescriptor.serializer()),
                        descriptors,
                    ),
                )
            }

            post("/api/v1/environments/{id}/revoke") {
                call.response.header(HttpHeaders.CacheControl, "no-store")
                val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
                if (call.requireAuthenticatedApi(effectiveOrigin) == null) return@post
                val rawId = call.parameters["id"]?.trim()
                if (rawId.isNullOrEmpty()) {
                    call.respondJson(
                        HttpStatusCode.BadRequest,
                        buildJsonObject { put("error", "Environment ID is required.") }.toString(),
                    )
                    return@post
                }
                if (rawId == BuiltInLocalEnvironmentIdValue) {
                    call.respondJson(
                        HttpStatusCode.BadRequest,
                        buildJsonObject {
                            put("environment_id", rawId)
                            put("revoked", false)
                            put("error", "Built-in 'local' environment cannot be revoked.")
                        }.toString(),
                    )
                    return@post
                }
                val revoked = activeHub.revokeEnvironment(EnvironmentId(rawId))
                call.respondJson(
                    HttpStatusCode.OK,
                    buildJsonObject {
                        put("environment_id", rawId)
                        put("revoked", revoked)
                    }.toString(),
                )
            }

            route("/rpc/v1") {
                webSocket {
                    serveKrpc()
                }
            }

            route(AgentConnectWebSocketPath) {
                webSocket {
                    val tokenContext = call.attributes[AgentTokenContextKey]
                    activeHub.handleAgentWebSocket(this, tokenContext)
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

private fun isStaticWebPath(path: String): Boolean =
    !path.startsWith("/api/") &&
        !path.startsWith("/rpc/") &&
        !path.startsWith("/agent/") &&
        !path.startsWith("/oauth/") &&
        path != "/healthz" &&
        path != "/readyz"

private suspend fun ApplicationCall.respondJson(status: HttpStatusCode, body: String) {
    respondText(
        text = body,
        contentType = ContentType.Application.Json.withParameter("charset", "utf-8"),
        status = status,
    )
}

private suspend fun ApplicationCall.readJsonObjectOrNull(): JsonObject? {
    val bytes = receiveChannel().readRemaining(MaxJsonBodyBytes.toLong() + 1L).use { it.readByteArray() }
    if (bytes.size > MaxJsonBodyBytes) return null
    val text = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (_: Exception) {
        return null
    }
    return try {
        Json.parseToJsonElement(text) as? JsonObject
    } catch (_: Exception) {
        null
    }
}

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
