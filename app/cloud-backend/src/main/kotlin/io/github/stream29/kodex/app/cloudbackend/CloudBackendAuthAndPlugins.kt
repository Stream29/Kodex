package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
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
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.versions
import io.ktor.server.http.content.LocalFileContent
import io.ktor.utils.io.toByteArray
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.application.isHandled
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authentication
import io.ktor.server.auth.bearer
import io.ktor.server.auth.session
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.ContentTransformationException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.cachingheaders.CachingHeaders
import io.ktor.server.plugins.callid.CallId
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
import io.ktor.server.plugins.conditionalheaders.ConditionalHeaders
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.defaultheaders.DefaultHeaders
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.respond
import io.ktor.server.sessions.SessionSerializer
import io.ktor.server.sessions.Sessions
import io.ktor.server.sessions.cookie
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.util.UUID
import kotlin.time.Instant

private val authPluginsLogger = KotlinLogging.logger {}

internal const val CloudSessionCookieName: String = "kodex_session"
internal const val MaxJsonBodyBytes: Int = 16_384

internal const val AgentBearerAuth: String = "agent-bearer"
internal const val FrontendBearerAuth: String = "frontend-bearer"
internal const val FrontendSessionAuth: String = "frontend-session"

private val AcpCliRegistryKey = AttributeKey<AcpCliCredentialRegistry>("AcpCliCredentialRegistry")

internal val ApplicationCall.acpCliRegistry: AcpCliCredentialRegistry?
    get() = application.attributes.getOrNull(AcpCliRegistryKey)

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
internal data class HealthzResponse(
    val status: String,
    @SerialName("business_protocol") val businessProtocol: String,
    @SerialName("backend_instance_id") val backendInstanceId: String,
)

@Serializable
internal data class ReadyzResponse(
    val status: String,
    @SerialName("business_protocol") val businessProtocol: String,
    val postgres: Boolean,
    val redis: Boolean,
    @SerialName("turn_wakeup_worker") val turnWakeupWorker: Boolean,
)

@Serializable
internal data class LoginRequest(val token: String? = null)

internal data class AuthenticatedPrincipal(
    val tokenId: String?,
    val label: String?,
    val role: TokenRole,
    val boundEnvironmentId: EnvironmentId?,
    val viaCookie: Boolean,
    val allowAgentSql: Boolean,
    val sessionId: String? = null,
    val agentCliCredential: ActiveAgentCliCredential? = null,
    val acpCliCredential: ActiveAcpCliCredential? = null,
    val expiresAt: Instant? = null,
)

internal data class AgentPrincipal(val tokenContext: AuthenticatedTokenContext)

internal val NoStoreHeadersPlugin = createRouteScopedPlugin("NoStoreHeaders") {
    onCallRespond { call, _ ->
        if (call.response.headers[HttpHeaders.CacheControl] == null) {
            call.response.headers.append(HttpHeaders.CacheControl, "no-store", safeOnly = false)
        }
    }
}

internal val RpcProtocolVersionPlugin = createRouteScopedPlugin("RpcProtocolVersion") {
    onCall { call ->
        val queryValues = call.request.queryParameters.getAll("protocol").orEmpty()
        val headerValues = call.request.headers.getAll("X-Kodex-Protocol").orEmpty()
        val hasAtLeastOne = queryValues.isNotEmpty() || headerValues.isNotEmpty()
        val noDuplicates = queryValues.size <= 1 && headerValues.size <= 1
        val queryProtocol = queryValues.singleOrNull()
        val headerProtocol = headerValues.singleOrNull()
        val protocolValid = hasAtLeastOne &&
            noDuplicates &&
            (queryProtocol == null || queryProtocol == BackendBusinessProtocol) &&
            (headerProtocol == null || headerProtocol == BackendBusinessProtocol)
        if (!protocolValid) {
            call.respondNoStore(
                HttpStatusCode.UpgradeRequired,
                CloudErrorResponse("Incompatible business protocol. Expected $BackendBusinessProtocol."),
            )
        }
    }
}

private fun Throwable.hasPayloadTooLargeCause(): Boolean =
    generateSequence(this) { current -> current.cause?.takeIf { it !== current } }
        .any { it is PayloadTooLargeException }

internal fun Application.installCloudJsonAndStatusPages() {
    install(ContentNegotiation) { json(WireJson) }
    install(StatusPages) {
        exception<PayloadTooLargeException> { call, _ ->
            call.respondNoStore(HttpStatusCode.PayloadTooLarge, CloudErrorResponse("Request body exceeds $MaxJsonBodyBytes bytes."))
        }
        exception<BadRequestException> { call, cause ->
            if (cause.hasPayloadTooLargeCause()) {
                call.respondNoStore(HttpStatusCode.PayloadTooLarge, CloudErrorResponse("Request body exceeds $MaxJsonBodyBytes bytes."))
            } else {
                call.respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse("Invalid JSON request body."))
            }
        }
        exception<ContentTransformationException> { call, cause ->
            if (cause.hasPayloadTooLargeCause()) {
                call.respondNoStore(HttpStatusCode.PayloadTooLarge, CloudErrorResponse("Request body exceeds $MaxJsonBodyBytes bytes."))
            } else {
                call.respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse("Invalid JSON request body."))
            }
        }
        exception<Throwable> { call, cause ->
            if (cause is CancellationException) throw cause
            if (cause.hasPayloadTooLargeCause()) {
                call.respondNoStore(HttpStatusCode.PayloadTooLarge, CloudErrorResponse("Request body exceeds $MaxJsonBodyBytes bytes."))
            } else {
                if (call.request.path().isCloudApiPath()) {
                    authPluginsLogger.error { "Unhandled Cloud API error" }
                } else {
                    authPluginsLogger.error(cause) { "Unhandled error on ${call.request.httpMethod.value} ${call.request.path()}" }
                }
                call.respondNoStore(HttpStatusCode.InternalServerError, CloudErrorResponse("Internal server error."))
            }
        }
    }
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

internal fun Application.installCloudSessionCredentials(
    config: CloudBackendServerConfig,
    acpCliRegistry: AcpCliCredentialRegistry?,
) {
    acpCliRegistry?.let { attributes.put(AcpCliRegistryKey, it) }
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
    tokenStore: PostgresDeviceTokenStore,
    agentCliRegistry: AgentCliCredentialRegistry,
    acpCliRegistry: AcpCliCredentialRegistry? = null,
) {
    install(DefaultHeaders) {
        header("X-Content-Type-Options", "nosniff")
    }
    installCloudSessionCredentials(config, acpCliRegistry)
    install(Authentication) {
        bearer(AgentBearerAuth) {
            authHeader { call -> call.singleAuthHeaderOrNull() }
            authenticate { credential ->
                val rawToken = credential.token.trim()
                if (rawToken.isEmpty()) {
                    return@authenticate rejectAuth(HttpStatusCode.Unauthorized, "EnvironmentAgent Bearer token is required.")
                }
                if (rawToken.startsWith(AcpCliTokenPrefix)) {
                    return@authenticate if (acpCliRegistry?.verify(rawToken) == null) {
                        rejectAuth(HttpStatusCode.Unauthorized, "Invalid or revoked EnvironmentAgent token.")
                    } else {
                        rejectAuth(
                            HttpStatusCode.Forbidden,
                            "Token role ${TokenRole.AcpCli} is forbidden on $AgentConnectWebSocketPath.",
                        )
                    }
                }
                if (agentCliRegistry.verify(rawToken) != null) {
                    return@authenticate rejectAuth(
                        HttpStatusCode.Forbidden,
                        "Token role ${TokenRole.AgentCli} is forbidden on $AgentConnectWebSocketPath.",
                    )
                }
                val tokenContext = withContext(database.ioDispatcher) { tokenStore.verifyTokenContext(rawToken) }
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
            skipWhen { call -> call.request.headers[HttpHeaders.Authorization] == null }
            authenticate { credential ->
                val rawToken = credential.token.trim()
                if (rawToken.isEmpty()) {
                    return@authenticate rejectAuth(HttpStatusCode.Unauthorized, "Invalid or revoked device token.")
                }
                if (rawToken.startsWith(AcpCliTokenPrefix)) {
                    return@authenticate if (acpCliRegistry?.verify(rawToken) == null) {
                        rejectAuth(HttpStatusCode.Unauthorized, "Invalid or revoked device token.")
                    } else {
                        rejectAuth(HttpStatusCode.Forbidden, "Token role ${TokenRole.AcpCli} is not permitted on frontend APIs.")
                    }
                }
                agentCliRegistry.verify(rawToken)?.let { activeCli ->
                    return@authenticate AuthenticatedPrincipal(
                        tokenId = activeCli.credentialId,
                        label = null,
                        role = TokenRole.AgentCli,
                        boundEnvironmentId = activeCli.hostKey.environmentId,
                        viaCookie = false,
                        allowAgentSql = false,
                        agentCliCredential = activeCli,
                    )
                }
                val tokenContext = withContext(database.ioDispatcher) { tokenStore.verifyTokenContext(rawToken) }
                if (tokenContext == null || tokenContext.revoked) {
                    return@authenticate rejectAuth(HttpStatusCode.Unauthorized, "Invalid or revoked device token.")
                }
                if (tokenContext.role != TokenRole.FrontendClient) {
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
            skipWhen { call -> call.isHandled || call.request.headers[HttpHeaders.Authorization] != null }
            validate { sessionCookie ->
                val sessionId = sessionCookie.sessionId.trim()
                if (sessionId.isEmpty()) return@validate null
                val originHeaders = request.headers.getAll(HttpHeaders.Origin)
                if (originHeaders != null && originHeaders.size > 1) {
                    return@validate rejectAuth(HttpStatusCode.Forbidden, "Cross-origin request rejected.")
                }
                val origin = originHeaders?.singleOrNull()
                val effectiveOrigin = resolveEffectiveOrigin(this, config, trustedProxies)
                if (origin != null && !originsMatch(origin, effectiveOrigin.origin)) {
                    return@validate rejectAuth(HttpStatusCode.Forbidden, "Cross-origin request rejected.")
                }
                val record = withContext(database.ioDispatcher) { tokenStore.verifyBrowserSession(sessionId) }
                    ?: return@validate null
                AuthenticatedPrincipal(
                    tokenId = record.token?.tokenId,
                    label = record.token?.label,
                    role = TokenRole.FrontendClient,
                    boundEnvironmentId = null,
                    viaCookie = true,
                    allowAgentSql = false,
                    sessionId = sessionId,
                )
            }
            challenge {
                if (!call.isHandled) {
                    call.respondNoStore(HttpStatusCode.Unauthorized, CloudErrorResponse("Authentication required."))
                }
            }
        }
    }
}

private val StripStaticLastModifiedPlugin = createApplicationPlugin("StripStaticLastModified") {
    onCallRespond { call, subject ->
        if (isStaticWebPath(call.request.path()) && subject is OutgoingContent) {
            if (subject.versions.any { it is LastModifiedVersion }) {
                subject.versions = subject.versions.filterNot { it is LastModifiedVersion }
            }
        }
    }
}

internal fun Application.installCloudStaticAssetCaching() {
    val digestCache = ConcurrentHashMap<String, String>()
    install(StripStaticLastModifiedPlugin)
    install(ConditionalHeaders) {
        version { call, content ->
            val path = call.request.path()
            if (isStaticWebPath(path) && content.versions.none { it is EntityTagVersion }) {
                val length = content.contentLength ?: -1L
                val lastMod = content.versions
                    .filterIsInstance<LastModifiedVersion>()
                    .firstOrNull()?.lastModified?.timestamp ?: 0L
                val encoding = content.headers[HttpHeaders.ContentEncoding] ?: "identity"
                val cacheKey = "$path:$length:$lastMod:$encoding"
                val etagHash = digestCache[cacheKey] ?: computeContentSha256Hex(content)?.take(24)?.also {
                    if (digestCache.size < 256) digestCache[cacheKey] = it
                } ?: sha256Hex(cacheKey).take(24)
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
                ct == ContentType.Text.Html ||
                    ct == ContentType.Application.JavaScript ||
                    ct == ContentType.Text.JavaScript ||
                    ct == ContentType.Text.CSS ||
                    path == "/" ||
                    path.endsWith(".html", ignoreCase = true) ||
                    path.endsWith(".js", ignoreCase = true) ||
                    path.endsWith(".css", ignoreCase = true) ->
                    CachingOptions(CacheControl.NoCache(null))

                ct == ApplicationWasm || path.endsWith(".wasm", ignoreCase = true) ->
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
}

private suspend fun computeContentSha256Hex(content: OutgoingContent): String? = runCatching {
    val digest = MessageDigest.getInstance("SHA-256")
    when (content) {
        is LocalFileContent -> {
            content.file.inputStream().use { input ->
                val buf = ByteArray(8192)
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    digest.update(buf, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
        is OutgoingContent.ByteArrayContent -> {
            digest.digest(content.bytes()).joinToString("") { "%02x".format(it) }
        }
        is OutgoingContent.ReadChannelContent -> {
            val bytes = content.readFrom().toByteArray()
            digest.digest(bytes).joinToString("") { "%02x".format(it) }
        }
        else -> null
    }
}.getOrNull()

internal suspend fun ApplicationCall.resolveOptionalSessionPrincipal(
    database: PostgresDatabase,
    tokenStore: PostgresDeviceTokenStore,
    agentCliRegistry: AgentCliCredentialRegistry,
): AuthenticatedPrincipal? = resolveOptionalSessionPrincipal(
    agentCliRegistry,
    verifyDevice = { token -> withContext(database.ioDispatcher) { tokenStore.verifyDeviceToken(token) } },
    verifyBrowser = { id -> withContext(database.ioDispatcher) { tokenStore.verifyBrowserSession(id) } },
)

internal suspend fun ApplicationCall.resolveOptionalSessionPrincipal(
    agentCliRegistry: AgentCliCredentialRegistry,
    verifyDevice: suspend (String) -> DeviceTokenRecord?,
    verifyBrowser: suspend (String) -> VerifiedBrowserSession?,
): AuthenticatedPrincipal? {
    val bearer = (singleAuthHeaderOrNull() as? HttpAuthHeader.Single)
        ?.takeIf { it.authScheme.equals("Bearer", ignoreCase = true) }
        ?.blob
        ?.trim()
    if (!bearer.isNullOrEmpty()) {
        if (bearer.startsWith(AcpCliTokenPrefix)) {
            val activeCli = acpCliRegistry?.verify(bearer) ?: return null
            return AuthenticatedPrincipal(
                tokenId = activeCli.credentialId,
                label = null,
                role = TokenRole.AcpCli,
                boundEnvironmentId = activeCli.hostKey.environmentId,
                viaCookie = false,
                allowAgentSql = false,
                acpCliCredential = activeCli,
                expiresAt = activeCli.expiresAt,
            )
        }
        agentCliRegistry.verify(bearer)?.let { activeCli ->
            return AuthenticatedPrincipal(
                tokenId = activeCli.credentialId,
                label = null,
                role = TokenRole.AgentCli,
                boundEnvironmentId = activeCli.hostKey.environmentId,
                viaCookie = false,
                allowAgentSql = false,
                agentCliCredential = activeCli,
                expiresAt = activeCli.expiresAt,
            )
        }
        val record = verifyDevice(bearer)
        return record?.let {
            AuthenticatedPrincipal(
                tokenId = it.tokenId,
                label = it.label,
                role = it.role,
                boundEnvironmentId = it.boundEnvironmentId,
                viaCookie = false,
                allowAgentSql = it.role == TokenRole.FrontendClient,
                expiresAt = it.expiresAt,
            )
        }
    }
    if (request.headers[HttpHeaders.Authorization] != null) return null
    val sessionCookie = sessions.get<CloudSessionCookie>()?.sessionId?.trim()
    if (!sessionCookie.isNullOrEmpty()) {
        val record = verifyBrowser(sessionCookie)
        return record?.let {
            AuthenticatedPrincipal(
                tokenId = it.token?.tokenId,
                label = it.token?.label,
                role = TokenRole.FrontendClient,
                boundEnvironmentId = null,
                viaCookie = true,
                allowAgentSql = false,
                sessionId = sessionCookie,
                expiresAt = minOf(it.expiresAt, it.token?.expiresAt ?: it.expiresAt),
            )
        }
    }
    return null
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
