package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.app.backend.persistence.CloudMcpOAuthCallbackPath
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.auth.AgentPrincipal
import io.github.stream29.kodex.auth.AuthenticatedPrincipal
import io.github.stream29.kodex.auth.VerifiedBrowserSession
import io.github.stream29.kodex.auth.VerifiedDeviceToken
import io.github.stream29.kodex.auth.resolvePrincipal
import io.github.stream29.kodex.auth.verifyBrowserSession
import io.github.stream29.kodex.auth.verifyDeviceToken
import io.github.stream29.kodex.backend.http.BusinessCacheControl
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.backend.http.businessProtocolError
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.serializationDiagnostic
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.TokenRole
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.auth.HttpAuthHeader
import io.ktor.http.auth.parseAuthorizationHeader
import io.ktor.http.content.OutgoingContent
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.application.isHandled
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authentication
import io.ktor.server.auth.bearer
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.callid.callId
import io.ktor.server.plugins.callid.callIdMdc
import io.ktor.server.plugins.calllogging.CallLogging
import io.ktor.server.plugins.calllogging.processingTimeMillis
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.compression.CompressionConfig
import io.ktor.server.plugins.compression.condition
import io.ktor.server.plugins.compression.deflate
import io.ktor.server.plugins.compression.excludeContentType
import io.ktor.server.plugins.compression.gzip
import io.ktor.server.plugins.compression.matchContentType
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.sessions.SessionSerializer
import io.ktor.server.sessions.Sessions
import io.ktor.server.sessions.cookie
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.util.cio.ChannelIOException
import io.ktor.util.cio.ChannelWriteException
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

private val authPluginsLogger = KotlinLogging.logger {}

internal const val CloudSessionCookieName: String = "kodex_session"
internal const val MaxJsonBodyBytes: Int = 16_384

internal const val AgentBearerAuth: String = "agent-bearer"

internal val ApplicationWasm: ContentType = ContentType("application", "wasm")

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
internal data class PublicFailureResponse(val error: String, @SerialName("request_id") val requestId: String)

internal fun ApplicationCall.publicFailure(): PublicFailureResponse {
    val id = callId ?: UUID.randomUUID().toString().also { response.header(HttpHeaders.XRequestId, it) }
    return PublicFailureResponse("Internal server error.", id)
}

@Serializable
internal data class HealthzResponse(
    val status: String,
    @SerialName("business_protocol") val businessProtocol: String,
    @SerialName("backend_instance_id") val backendInstanceId: String,
)

@Serializable
@OptIn(ExperimentalSerializationApi::class)
internal data class ReadyzResponse(
    val status: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("business_protocol") val businessProtocol: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val postgres: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val redis: Boolean? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) @SerialName("turn_wakeup_worker") val turnWakeupWorker: Boolean? = null,
) {
    val ready: Boolean get() = status == "ready"
}

internal val AgentPrincipal.tokenContext: AuthenticatedTokenContext
    get() = AuthenticatedTokenContext(record.tokenId, checkNotNull(record.boundEnvironmentId))

internal val AuthenticatedPrincipal.role: TokenRole
    get() = if (agentCliCredential != null) TokenRole.AgentCli else device?.role ?: TokenRole.FrontendClient

internal val NoStoreHeadersPlugin = createRouteScopedPlugin("NoStoreHeaders") {
    onCallRespond { call, _ ->
        if (call.response.headers[HttpHeaders.CacheControl] == null) {
            call.response.headers.append(HttpHeaders.CacheControl, "no-store", safeOnly = false)
        }
    }
}

internal class RpcProtocolVersionConfig {
    lateinit var protocolVersion: String
    var requireHeader: Boolean = false
}

internal val RpcProtocolVersionPlugin = createRouteScopedPlugin("RpcProtocolVersion", ::RpcProtocolVersionConfig) {
    val expected = pluginConfig.protocolVersion
    val requireHeader = pluginConfig.requireHeader
    require(expected.isNotBlank()) { "Business protocol version is required." }
    onCall { call ->
        val headers = call.request.headers.getAll(BusinessProtocolHeader).orEmpty()
        val protocolValid = if (requireHeader) {
            headers.singleOrNull() == expected
        } else {
            val query = call.request.queryParameters.getAll("protocol").orEmpty()
            (headers.isNotEmpty() || query.isNotEmpty()) &&
                (headers.isEmpty() || headers.singleOrNull() == expected) &&
                (query.isEmpty() || query.singleOrNull() == expected)
        }
        if (!protocolValid) {
            call.respondNoStore(
                HttpStatusCode.UpgradeRequired,
                CloudErrorResponse("Incompatible business protocol. Expected $expected."),
            )
        }
    }
}

/**
 * Classifies whether a request [path] must pass the pre-routing business `X-Kodex-Protocol` gate
 * (§4.6) before Ktor route and HTTP method matching.
 *
 * Gates `/api` and `/api/...` business/auth/retired HTTP paths (including retired `POST /api/cli`
 * and legacy/method-changed paths such as `GET /api/schedules`), while explicitly excluding
 * non-business endpoints (such as `/oauth/mcp/callback`, `/healthz`, `/readyz`, `/agent/v1/...`,
 * `/auth/device`, `/connect.*`, `/downloads/cli/...`, and static web assets).
 */
internal fun shouldApplyCloudBusinessProtocolGate(path: String): Boolean {
    if (!path.isCloudApiPath()) return false
    if (path == CloudMcpOAuthCallbackPath || path.startsWith("/oauth/")) return false
    return true
}

/**
 * Encodes the frozen HTTP 426 `BusinessError(UPGRADE_REQUIRED, requestId, NotApplied)` JSON wire
 * payload via [BusinessJson] (§4.6).
 */
internal fun encodeBusinessProtocolUpgradeRequiredError(
    requestId: String,
    code: BusinessErrorCode = BusinessErrorCode.UPGRADE_REQUIRED,
): ByteArray {
    require(requestId.isNotBlank()) { "Business protocol error requires a non-blank requestId." }
    val error = BusinessError(
        code = code,
        requestId = requestId,
        effect = BusinessEffect.NotApplied,
    )
    return BusinessJson.encode(BusinessError.serializer(), error).encodeToByteArray()
}

/**
 * Responds with the frozen §4.6 HTTP `426 Upgrade Required` business protocol mismatch payload:
 * `Cache-Control: no-store`, `Content-Type: application/json`, a single non-empty `X-Request-Id`
 * header matching `BusinessError.requestId`, and `BusinessError(UPGRADE_REQUIRED, requestId, NotApplied)`.
 */
internal suspend fun ApplicationCall.respondBusinessProtocolUpgradeRequired(
    code: BusinessErrorCode = BusinessErrorCode.UPGRADE_REQUIRED,
) {
    val requestId = resolveBusinessProtocolGateRequestId()
    if (response.headers[HttpHeaders.CacheControl] == null) {
        response.headers.append(HttpHeaders.CacheControl, BusinessCacheControl, safeOnly = false)
    }
    val payload = encodeBusinessProtocolUpgradeRequiredError(requestId = requestId, code = code)
    respondBytes(
        bytes = payload,
        contentType = ContentType.Application.Json,
        status = HttpStatusCode.fromValue(code.status),
    )
}

/**
 * Installs the pre-routing business `X-Kodex-Protocol` gate on [ApplicationCallPipeline.Plugins],
 * strictly after [installCloudCallObservabilityAndCompression] (`CallId`) and before Ktor `routing`
 * path/method resolution (§4.6).
 *
 * Any gated `/api` request with a missing, duplicate, or mismatched `X-Kodex-Protocol` header is
 * rejected immediately with HTTP `426` (`BusinessError(UPGRADE_REQUIRED, requestId, NotApplied)`)
 * and short-circuited via `finish()` so legacy methods (e.g., `GET /api/schedules`) never fall into
 * Ktor `405 Method Not Allowed` or `404 Not Found`. Same-version requests proceed untouched to
 * normal Ktor route/method matching and downstream authentication.
 */
internal fun Application.installCloudBusinessProtocolGate(protocolVersion: String) {
    require(protocolVersion.isNotBlank()) { "Business protocol version is required." }
    intercept(ApplicationCallPipeline.Plugins) {
        if (call.isHandled || call.response.isCommitted) return@intercept
        val path = call.request.path()
        if (!shouldApplyCloudBusinessProtocolGate(path)) return@intercept
        val errorCode = businessProtocolError(
            expected = protocolVersion,
            headers = call.request.headers.getAll(BusinessProtocolHeader),
        ) ?: return@intercept
        if (path.isCloudBusinessPath()) {
            call.markHttpRequestClass(HttpRequestClass.Business)
        }
        call.respondBusinessProtocolUpgradeRequired(errorCode)
        finish()
    }
}

private fun ApplicationCall.resolveBusinessProtocolGateRequestId(): String {
    val existingCallId = callId?.takeIf { it.isNotBlank() }
    if (existingCallId != null) return existingCallId
    val existingHeader = response.headers.allValues().getAll(HttpHeaders.XRequestId)?.singleOrNull()?.takeIf { it.isNotBlank() }
    if (existingHeader != null) return existingHeader
    val requestId = request.headers.getAll(HttpHeaders.XRequestId)
        ?.singleOrNull()
        ?.takeIf(::isCanonicalBusinessRequestUuid)
        ?: UUID.randomUUID().toString()
    response.header(HttpHeaders.XRequestId, requestId)
    return requestId
}

private fun isCanonicalBusinessRequestUuid(value: String): Boolean =
    value.length == 36 && runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)

/**
 * Dedicated [ChannelIOException] thrown only after confirming a request-channel read disconnect
 * before response commit, allowing Ktor's silent [ChannelIOException] exit without forging
 * [PureResponseWriteDisconnectMarker].
 */
internal class RequestReadDisconnectException(
    message: String,
    cause: Throwable,
) : ChannelIOException(message, cause)

/** Marker nested inside a [ChannelWriteException] to identify disconnects caught at a pure response write boundary. */
internal class PureResponseWriteDisconnectMarker(cause: Throwable? = null) :
    IOException("Response write interrupted by client disconnect", cause)

internal fun pureResponseWriteDisconnect(cause: Throwable? = null): ChannelWriteException =
    ChannelWriteException(
        "Response write interrupted by client disconnect",
        PureResponseWriteDisconnectMarker(cause),
    )

internal fun Throwable.isPureResponseWriteDisconnect(): Boolean =
    businessFailureCauses().any { it is PureResponseWriteDisconnectMarker }

private fun Throwable.hasPayloadTooLargeCause(): Boolean =
    generateSequence(this) { current -> current.cause?.takeIf { it !== current } }
        .any { it is PayloadTooLargeException }

internal fun Application.installCloudJsonAndStatusPages() {
    install(ContentNegotiation) { json(WireJson) }
    install(StatusPages) {
        exception<StorageHandoff> { call, _ ->
            if (!call.response.isCommitted) {
                call.respondNoStore(HttpStatusCode.UpgradeRequired, CloudErrorResponse("Upgrade required."))
            }
        }
        exception<PayloadTooLargeException> { call, _ ->
            call.respondNoStore(HttpStatusCode.PayloadTooLarge, CloudErrorResponse("Request body exceeds $MaxJsonBodyBytes bytes."))
        }
        exception<BadRequestException> { call, cause ->
            if (cause.hasPayloadTooLargeCause()) {
                call.respondNoStore(HttpStatusCode.PayloadTooLarge, CloudErrorResponse("Request body exceeds $MaxJsonBodyBytes bytes."))
            } else {
                call.respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse(cause.requestBodyDiagnostic()))
            }
        }
        exception<ContentTransformationException> { call, cause ->
            if (cause.hasPayloadTooLargeCause()) {
                call.respondNoStore(HttpStatusCode.PayloadTooLarge, CloudErrorResponse("Request body exceeds $MaxJsonBodyBytes bytes."))
            } else {
                call.respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse(cause.requestBodyDiagnostic()))
            }
        }
        exception<Throwable> { call, cause ->
            if (cause is CancellationException) throw cause
            if (call.response.isCommitted && call.isDisconnectedWrite(cause)) return@exception
            if (!call.response.isCommitted && cause is RequestReadDisconnectException) {
                throw cause
            }
            if (!call.response.isCommitted && cause.isPureResponseWriteDisconnect() && call.isDisconnectedWrite(cause)) {
                throw (cause as? ChannelIOException
                    ?: ChannelWriteException("Response write interrupted by client disconnect", cause))
            }
            if (cause.hasPayloadTooLargeCause()) {
                call.respondNoStore(HttpStatusCode.PayloadTooLarge, CloudErrorResponse("Request body exceeds $MaxJsonBodyBytes bytes."))
            } else {
                val path = call.request.path().protectDiagnosticCredentials().singleLineDiagnostic()
                // BusinessWire errors are encoded at the endpoint. The fallback has no verified identity.
                val failure = call.publicFailure()
                authPluginsLogger.error(cause.forDiagnosticLog()) {
                    "Unhandled error on ${call.request.httpMethod.value} $path (requestId=${failure.requestId})"
                }
                call.respondNoStore(HttpStatusCode.InternalServerError, failure)
            }
        }
    }
}

private fun Throwable.requestBodyDiagnostic(): String {
    val failure = generateSequence(this) { it.cause }.take(16).firstOrNull { it is SerializationException }
    return "Invalid JSON request body: ${failure?.serializationDiagnostic() ?: javaClass.simpleName}."
}

internal fun Application.installCloudCallObservabilityAndCompression() {
    install(CallId) {
        retrieve { call ->
            val ids = call.request.headers.getAll(HttpHeaders.XRequestId)
            if (call.request.path().isCloudBusinessPath()) {
                // Correlate UUIDs without letting arbitrary header strings enter business logs.
                ids?.singleOrNull()?.takeIf { id ->
                    id.length == 36 && runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
                }
            } else ids?.firstOrNull()
        }
        replyToHeader(HttpHeaders.XRequestId)
        generate { UUID.randomUUID().toString() }
        verify { callId ->
            callId.length in 1..128 && callId.all { ch ->
                ch.isLetterOrDigit() || ch == '-' || ch == '_' || ch == '.' || ch == ':' || ch == '/' || ch == '+' || ch == '='
            }
        }
    }
    install(CallLogging) {
        // Business requests have their own correlated, template-based observations.
        filter { call -> !call.request.path().isCloudBusinessPath() }
        disableDefaultColors()
        callIdMdc("requestId")
        format { call ->
            val status = call.response.status()?.value ?: 0
            val durationMs = call.processingTimeMillis()
            val path = call.request.path()
            val template = if (path.startsWith("/api/v1/")) "/api/v1/{auth-facade}" else path
            "${call.request.httpMethod.value} $template -> $status (${durationMs}ms)"
        }
    }
    install(Compression) {
        mode = CompressionConfig.Mode.CompressResponse
        matchContentType(ContentType.Application.Json)
        excludeContentType(ApplicationWasm, ContentType.Text.EventStream)
        condition { content ->
            request.path().startsWith("/api/") &&
                content !is OutgoingContent.ProtocolUpgrade
        }
        gzip { priority = 1.0 }
        deflate { priority = 0.9 }
    }
}

internal fun Application.installCloudSessionCredentials(config: CloudBackendServerConfig) {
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
            cookie.extensions["SameSite"] = "Strict"
        }
    }
}

internal fun Application.installCloudSecurityAndAuthPlugins(
    config: CloudBackendServerConfig,
    trustedProxies: TrustedProxyAllowlist,
    database: PostgresDatabase,
    tokenStore: PostgresAuthTokenStore,
    agentCliRegistry: AgentCliCredentialRegistry,
) {
    install(DefaultHeaders) {
        header("X-Content-Type-Options", "nosniff")
    }
    installCloudSessionCredentials(config)
    install(Authentication) {
        bearer(AgentBearerAuth) {
            authHeader { call -> call.singleAuthHeaderOrNull() }
            authenticate { credential ->
                val rawToken = credential.token.trim()
                if (rawToken.isEmpty()) {
                    return@authenticate rejectAuth(HttpStatusCode.Unauthorized, "EnvironmentAgent Bearer token is required.")
                }
                if (agentCliRegistry.isCliToken(rawToken)) {
                    val cliPrincipal = try {
                        agentCliRegistry.verify(rawToken)
                    } catch (_: StorageHandoff) {
                        return@authenticate rejectAuth(HttpStatusCode.UpgradeRequired, "Upgrade required.")
                    }
                    if (cliPrincipal == null) {
                        return@authenticate rejectAuth(HttpStatusCode.Unauthorized, "Invalid or revoked AgentCli token.")
                    }
                    return@authenticate rejectAuth(
                        HttpStatusCode.Forbidden,
                        "Token role ${TokenRole.AgentCli} is forbidden on $AgentConnectWebSocketPath.",
                    )
                }
                val tokenContext = try {
                    withContext(database.ioDispatcher) { tokenStore.verifyDeviceToken(rawToken) }
                } catch (_: StorageHandoff) {
                    return@authenticate rejectAuth(HttpStatusCode.UpgradeRequired, "Upgrade required.")
                }
                if (tokenContext == null) {
                    return@authenticate rejectAuth(HttpStatusCode.Unauthorized, "Invalid or revoked EnvironmentAgent token.")
                }
                if (tokenContext !is VerifiedDeviceToken.Environment) {
                    return@authenticate rejectAuth(
                        HttpStatusCode.Forbidden,
                        "Token role ${tokenContext.record.role} is forbidden on $AgentConnectWebSocketPath.",
                    )
                }
                AgentPrincipal(tokenContext)
            }
        }

    }
}

internal suspend fun ApplicationCall.resolveOptionalSessionPrincipal(
    database: PostgresDatabase,
    tokenStore: PostgresAuthTokenStore,
    agentCliRegistry: AgentCliCredentialRegistry,
): AuthenticatedPrincipal? = resolveOptionalSessionPrincipal(
    agentCliRegistry,
    verifyDevice = { token -> withContext(database.ioDispatcher) { tokenStore.verifyDeviceToken(token) } },
    verifyBrowser = { id -> withContext(database.ioDispatcher) { tokenStore.verifyBrowserSession(id) } },
)

internal suspend fun ApplicationCall.resolveOptionalSessionPrincipal(
    agentCliRegistry: AgentCliCredentialRegistry,
    verifyDevice: suspend (String) -> VerifiedDeviceToken?,
    verifyBrowser: suspend (String) -> VerifiedBrowserSession?,
): AuthenticatedPrincipal? {
    val bearer = (singleAuthHeaderOrNull() as? HttpAuthHeader.Single)
        ?.takeIf { it.authScheme.equals("Bearer", ignoreCase = true) }
        ?.blob
        ?.trim()
    return resolvePrincipal(bearer, request.headers[HttpHeaders.Authorization] != null,
        { sessions.get<CloudSessionCookie>()?.sessionId?.trim() }, agentCliRegistry, verifyDevice, verifyBrowser)
}

internal fun ApplicationCall.singleAuthHeaderOrNull(): HttpAuthHeader? =
    request.headers.getAll(HttpHeaders.Authorization)
        ?.singleOrNull()
        ?.let { raw -> runCatching { parseAuthorizationHeader(raw) }.getOrNull() }

internal suspend fun ApplicationCall.rejectAuth(status: HttpStatusCode, message: String): Nothing? {
    respondNoStore(status, CloudErrorResponse(message))
    authentication.challenge.complete()
    return null
}

internal suspend fun ApplicationCall.allowIpAttempt(limiter: IpAttemptLimiter, proxies: TrustedProxyAllowlist): Boolean {
    if (limiter.tryAcquire(clientIpRateLimitKey(this, proxies))) return true
    respondNoStore(HttpStatusCode.TooManyRequests, CloudErrorResponse("Too many requests. Try again later."))
    return false
}

internal suspend inline fun <reified T : Any> ApplicationCall.respondNoStore(status: HttpStatusCode, payload: T) {
    if (response.headers[HttpHeaders.CacheControl] == null) {
        response.headers.append(HttpHeaders.CacheControl, "no-store", safeOnly = false)
    }
    respond(status, payload)
}

internal fun ApplicationCall.appendBrowserSessionCookie(value: String, maxAgeSeconds: Int, secure: Boolean) {
    response.cookies.append(
        Cookie(
            name = CloudSessionCookieName,
            value = value,
            maxAge = maxAgeSeconds,
            path = "/",
            secure = secure,
            httpOnly = true,
            extensions = mapOf("SameSite" to "Strict"),
        ),
    )
}

internal fun isStaticWebPath(path: String): Boolean =
    !path.isCloudApiPath() &&
        !path.startsWith("/rpc/") &&
        !path.startsWith("/agent/") &&
        !path.startsWith("/oauth/") &&
        !path.startsWith("/auth/") &&
        !path.startsWith("/downloads/") &&
        path != "/connect.sh" &&
        path != "/connect.ps1" &&
        path != "/healthz" &&
        path != "/readyz"

internal fun String.isCloudApiPath(): Boolean = this == "/api" || startsWith("/api/")
private fun String.isCloudBusinessPath(): Boolean = isCloudApiPath() && !startsWith("/api/v1/")
