package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.app.backend.persistence.AdmissionPresealController
import io.github.stream29.kodex.app.backend.persistence.AdmissionPresealedException
import io.github.stream29.kodex.app.backend.persistence.CloudMcpOAuthCallbackPath
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.app.backend.persistence.PresealInFlightKind
import io.github.stream29.kodex.app.backend.persistence.PresealLease
import io.github.stream29.kodex.auth.AgentPrincipal
import io.github.stream29.kodex.auth.AuthenticatedPrincipal
import io.github.stream29.kodex.auth.VerifiedBrowserSession
import io.github.stream29.kodex.auth.VerifiedDeviceToken
import io.github.stream29.kodex.auth.resolvePrincipal
import io.github.stream29.kodex.auth.verifyBrowserSession
import io.github.stream29.kodex.auth.verifyDeviceToken
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.backend.http.protectDiagnosticCredentials
import io.github.stream29.kodex.backend.http.serializationDiagnostic
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.AgentFileTransferPathPrefix
import io.github.stream29.kodex.env.protocol.AgentTerminalReportPathPrefix
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.TerminalMetadataReportSuffix
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.contract.http.AuthRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.contract.http.BusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.WebPushSubscriptionPath
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.CookieEncoding
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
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
import io.ktor.server.response.respondText
import io.ktor.server.sessions.SessionSerializer
import io.ktor.server.sessions.Sessions
import io.ktor.server.sessions.cookie
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.util.AttributeKey
import io.ktor.util.cio.ChannelIOException
import io.ktor.util.cio.ChannelWriteException
import io.ktor.util.pipeline.PipelinePhase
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
        exception<AdmissionPresealedException> { call, _ ->
            if (!call.response.isCommitted) {
                if (call.request.path() == WebPushSubscriptionPath) {
                    if (call.response.headers[HttpHeaders.CacheControl] == null) {
                        call.response.headers.append(HttpHeaders.CacheControl, "no-store", safeOnly = false)
                    }
                    call.respond(HttpStatusCode.UpgradeRequired)
                } else {
                    call.respondNoStore(HttpStatusCode.UpgradeRequired, CloudErrorResponse("Upgrade required."))
                }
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

private const val CloudPresealUpgradeHtml: String =
    "<!doctype html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>Upgrade Required</title></head>" +
        "<body><h1>Upgrade required</h1><p>This backend instance is preparing for an upgrade. Please retry shortly.</p></body></html>"

private fun isSingleSafePathSegment(segment: String): Boolean =
    segment.isNotEmpty() &&
        '/' !in segment &&
        '\\' !in segment &&
        segment != "." &&
        segment != ".." &&
        segment.none { it <= '\u001F' || it == '\u007F' }

/**
 * Exact allowlist of HTTP endpoints retained during `0.23.10` pre-seal (`V0240M38` §4 L26):
 * - `/healthz` and `/readyz` probes (pre-seal is not premature drain);
 * - `POST /agent/v1/terminals/{ref}/report/v2` (60s terminal metadata keepalive & exit settlement)
 *   and retired `POST /agent/v1/terminals/{ref}/report` (zero-write 400 guard for legacy daemons);
 * - `PUT`/`GET /agent/v1/file-transfers/{transferId}` (existing environment file transfer settlement).
 *
 * Existing established WebSocket sessions on `/agent/v1/connect` do not re-enter Ktor `Call` and
 * remain open for command/ACP settlement, while new WebSocket handshakes and all business, auth,
 * subscription, Web Push, device auth, OAuth, connect-script, CLI download, and static/cache
 * requests (including subsequent streams on existing HTTP/2 connections) are rejected with HTTP 426.
 */
internal fun isRetainedCloudPresealPath(method: HttpMethod, path: String): Boolean {
    if ((method == HttpMethod.Get || method == HttpMethod.Head) && (path == "/healthz" || path == "/readyz")) {
        return true
    }
    if (method == HttpMethod.Post && path.startsWith("$AgentTerminalReportPathPrefix/")) {
        val tail = path.removePrefix("$AgentTerminalReportPathPrefix/")
        if (tail.endsWith(TerminalMetadataReportSuffix)) {
            return isSingleSafePathSegment(tail.removeSuffix(TerminalMetadataReportSuffix))
        }
        if (tail.endsWith("/report")) {
            return isSingleSafePathSegment(tail.removeSuffix("/report"))
        }
    }
    if ((method == HttpMethod.Put || method == HttpMethod.Get) && path.startsWith("$AgentFileTransferPathPrefix/")) {
        return isSingleSafePathSegment(path.removePrefix("$AgentFileTransferPathPrefix/"))
    }
    return false
}

private val CloudPresealLifecyclePhase = PipelinePhase("CloudPresealHttpLifecycle")
private val PresealHttpLeaseKey = AttributeKey<PresealLease>("kodex-preseal-http-lease")
private val CloudPresealRejectedKey = AttributeKey<Unit>("kodex-preseal-rejected")

private class PresealBusinessRouteMatcher(
    val method: String,
    private val segments: List<String>,
    val isCommandRoute: Boolean,
) {
    fun matches(requestMethod: HttpMethod, pathSegments: List<String>): Boolean {
        if (!method.equals(requestMethod.value, ignoreCase = true)) return false
        if (segments.size != pathSegments.size) return false
        for (index in segments.indices) {
            val expected = segments[index]
            val actual = pathSegments[index]
            if (expected.startsWith("{") && expected.endsWith("}")) {
                if (actual.isEmpty()) return false
            } else if (expected != actual) {
                return false
            }
        }
        return true
    }
}

private val CloudPresealBusinessRouteMatchers: List<PresealBusinessRouteMatcher> by lazy {
    (BusinessRoutes.all + AuthRoutes.all).map { route: BusinessHttpRoute<*, *, *> ->
        val isCommand = route.recovery == BusinessRecovery.NeverReplay ||
            route.recovery == BusinessRecovery.TurnControl
        PresealBusinessRouteMatcher(
            method = route.method.name,
            segments = route.pathTemplate.split('/'),
            isCommandRoute = isCommand,
        )
    }
}

private fun resolvePresealApiEffect(method: HttpMethod, path: String): BusinessEffect? {
    val pathSegments = path.split('/')
    val matched = CloudPresealBusinessRouteMatchers.firstOrNull { it.matches(method, pathSegments) }
    if (matched != null) {
        return if (matched.isCommandRoute) BusinessEffect.NotApplied else null
    }
    return when (method) {
        HttpMethod.Get, HttpMethod.Head, HttpMethod.Options -> null
        else -> BusinessEffect.NotApplied
    }
}

/**
 * Releases the HTTP admission pre-seal lease once a `/agent/v1/connect` WebSocket upgrade has
 * published its live session, so long-lived settlement sockets do not block HTTP in-flight join.
 */
internal fun ApplicationCall.releasePresealHttpLease() {
    attributes.getOrNull(PresealHttpLeaseKey)?.close()
}

/**
 * Installs the entry-owner pre-seal gate in two coordinated phases (`P2-4`):
 * 1. Outermost [CloudPresealLifecyclePhase] (inserted strictly before Ktor `StatusPages`/`BeforeSetup`)
 *    acquires and holds [PresealInFlightKind.HttpBusiness] across the full HTTP lifecycle including
 *    `StatusPages` exception mapping and response flush (except explicit one-shot WS handoff).
 * 2. [ApplicationCallPipeline.Plugins] (after `CallId`, before auth/body/routing) emits the exact
 *    route-family HTTP 426 `no-store` rejection envelope with the canonical `X-Request-Id`.
 */
internal fun Application.installCloudPresealAdmissionGate(preseal: AdmissionPresealController) {
    val firstPhase = items.firstOrNull() ?: ApplicationCallPipeline.Setup
    insertPhaseBefore(firstPhase, CloudPresealLifecyclePhase)
    intercept(CloudPresealLifecyclePhase) {
        val path = call.request.path()
        val method = call.request.httpMethod
        if (isRetainedCloudPresealPath(method, path)) {
            return@intercept proceed()
        }
        val lease = preseal.tryEnter(PresealInFlightKind.HttpBusiness)
        if (lease == null) {
            call.attributes.put(CloudPresealRejectedKey, Unit)
            return@intercept proceed()
        }
        call.attributes.put(PresealHttpLeaseKey, lease)
        try {
            proceed()
        } finally {
            call.attributes.remove(PresealHttpLeaseKey)
            lease.close()
        }
    }
    intercept(ApplicationCallPipeline.Plugins) {
        if (call.attributes.getOrNull(CloudPresealRejectedKey) != null) {
            call.respondCloudPresealed(call.request.httpMethod, call.request.path())
            finish()
            return@intercept
        }
        proceed()
    }
}

private suspend fun ApplicationCall.respondCloudPresealed(method: HttpMethod, path: String) {
    if (response.isCommitted) return
    if (response.headers[HttpHeaders.CacheControl] == null) {
        response.headers.append(HttpHeaders.CacheControl, "no-store", safeOnly = false)
    }
    val requestId = publicFailure().requestId
    when {
        path == WebPushSubscriptionPath -> {
            // Standalone Web Push routes use status-only HTTP 426 + no-store (matching StorageHandoff).
            respond(HttpStatusCode.UpgradeRequired)
        }
        path.isCloudApiPath() -> {
            if (method == HttpMethod.Head) {
                respond(HttpStatusCode.UpgradeRequired)
            } else {
                val effect = resolvePresealApiEffect(method, path)
                val payload = BusinessJson.encode(
                    BusinessError.serializer(),
                    BusinessError(BusinessErrorCode.UPGRADE_REQUIRED, requestId, effect),
                )
                respondText(payload, ContentType.Application.Json, HttpStatusCode.UpgradeRequired)
            }
        }
        path == "/auth/device" || path == CloudMcpOAuthCallbackPath -> {
            response.header("Referrer-Policy", "no-referrer")
            respondText(
                text = CloudPresealUpgradeHtml,
                contentType = ContentType.Text.Html.withParameter("charset", "utf-8"),
                status = HttpStatusCode.UpgradeRequired,
            )
        }
        method == HttpMethod.Head -> {
            respond(HttpStatusCode.UpgradeRequired)
        }
        else -> {
            respondNoStore(HttpStatusCode.UpgradeRequired, CloudErrorResponse("Upgrade required."))
        }
    }
}
