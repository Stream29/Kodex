package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.backend.persistence.CloudMcpOAuthCallbackPath
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.app.backend.persistence.PostgresOAuthAttemptStore
import io.github.stream29.kodex.app.backend.persistence.RedisIpAttemptLimiter
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.auth.AuthenticatedPrincipal
import io.github.stream29.kodex.auth.EffectiveRequestOrigin
import io.github.stream29.kodex.auth.PasskeyRelyingParty
import io.github.stream29.kodex.auth.TenantInvitationService
import io.github.stream29.kodex.auth.TenantMembershipService
import io.github.stream29.kodex.auth.VerifiedDeviceToken
import io.github.stream29.kodex.auth.originsMatch
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.singleLineDiagnostic
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.EnvironmentCliDownloadPrefix
import io.github.stream29.kodex.env.protocol.EnvironmentCliManifestPath
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.contract.http.AuthRoutes
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.encodeValue
import io.github.stream29.kodex.rpc.models.AuthSession
import io.github.stream29.kodex.rpc.models.TenantInvitationPreview
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.application.isHandled
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.Routing
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.util.toMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The shared client owns the connection and reconnect lifecycle. Keep the PING failure for /readyz. */
internal class CloudRedisReadiness(private val client: SharedRedisClient) {
    suspend fun check(): Boolean {
        val conn = client.connectStrings()
        check(conn.async().ping().awaitRedisCancellable().equals("PONG", ignoreCase = true)) {
            "Redis did not return PONG."
        }
        return true
    }
}

internal suspend fun runReadinessChecks(
    protocolVersion: String? = null,
    isDraining: () -> Boolean,
    timeout: Duration = 2.seconds,
    checkPostgres: suspend () -> Boolean,
    checkRedis: suspend () -> Boolean,
    checkTurnWakeupWorker: (suspend () -> Boolean)?,
): ReadyzResponse = coroutineScope {
    if (isDraining()) return@coroutineScope ReadyzResponse("not_ready", protocolVersion)
    fun probe(component: String, check: suspend () -> Boolean) = async {
        val failure = try {
            when (withTimeoutOrNull(timeout) { check() }) {
                true -> null
                false -> "Probe reported not ready."
                null -> "Readiness probe timed out after $timeout."
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failure.businessDiagnostic()
        }
        if (failure != null) httpRoutesLogger.warn { "Readiness failed for $component: ${failure.singleLineDiagnostic()}" }
        failure == null
    }
    val pg = probe("postgres", checkPostgres)
    val redis = probe("redis", checkRedis)
    val worker = checkTurnWakeupWorker?.let { probe("turn_wakeup_worker", it) }
    val pgOk = pg.await()
    val redisOk = redis.await()
    val workerOk = worker?.await()
    val ready = pgOk && redisOk && workerOk != false && !isDraining()
    ReadyzResponse(if (ready) "ready" else "not_ready", protocolVersion, pgOk, redisOk, workerOk)
}

private val httpRoutesLogger = KotlinLogging.logger {}

internal fun Routing.installCloudHealthRoutes(
    protocolVersion: String,
    backendInstanceId: () -> String,
    checkPostgresReady: suspend () -> Boolean,
    checkRedisReady: suspend () -> Boolean,
    checkTurnWakeupWorkerReady: (suspend () -> Boolean)?,
    isDraining: () -> Boolean = { false },
    readinessTimeout: Duration = 2.seconds,
    webRelease: () -> String? = { null },
) {
    route("/healthz") {
        install(NoStoreHeadersPlugin)
        install(PureResponseWritePlugin)
        get {
            call.trackBusinessDisconnect()
            val payload = HealthzResponse(
                status = "ok",
                businessProtocol = protocolVersion,
                backendInstanceId = backendInstanceId(),
            )
            call.respondWithPureWrite(
                routeLabel = "GET /healthz",
                status = HttpStatusCode.OK,
                logger = httpRoutesLogger,
                payload = payload,
            )
        }.markHttpRequestClass(HttpRequestClass.Probe)
    }

    route("/readyz") {
        install(NoStoreHeadersPlugin)
        install(PureResponseWritePlugin)
        get {
            call.trackBusinessDisconnect()
            val payload = runReadinessChecks(
                protocolVersion = protocolVersion,
                isDraining = isDraining,
                timeout = readinessTimeout,
                checkPostgres = checkPostgresReady,
                checkRedis = checkRedisReady,
                checkTurnWakeupWorker = checkTurnWakeupWorkerReady,
            )
            val status = if (payload.ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
            if (payload.ready) {
                webRelease()?.let { release ->
                    call.response.header(KodexWebReleaseHeader, release)
                }
            }
            call.respondWithPureWrite(
                routeLabel = "GET /readyz",
                status = status,
                logger = httpRoutesLogger,
                payload = payload,
            )
        }.markHttpRequestClass(HttpRequestClass.Probe)
    }
}

internal fun <B, R> Route.authEndpoint(
    spec: BusinessHttpRoute<Unit, B, R>, handleRequest: suspend RoutingCall.(B) -> R,
) {
    route(spec.pathTemplate, HttpMethod.parse(spec.method.name)) {
        install(NoStoreHeadersPlugin)
        handle {
            val result = try {
                translateAuthRejection {
                    val body = call.readBody(spec.requestSerializer, spec.requestBytes)
                    call.handleRequest(body)
                }
            } catch (failure: BusinessRejected) {
                val details = failure.retryAfterSeconds?.let { seconds ->
                    call.response.header(HttpHeaders.RetryAfter, seconds.toString())
                    buildJsonObject { put("retry_after_seconds", seconds) }
                }
                // Never include a decoder diagnostic, a credential, or a database error in a public rejection.
                val error = BusinessError(failure.code, call.publicFailure().requestId, failure.effect, details)
                call.respondText(
                    BusinessJson.encode(BusinessError.serializer(), error), ContentType.Application.Json,
                    HttpStatusCode.fromValue(error.code.status),
                )
                return@handle
            }
            val status = HttpStatusCode.fromValue(spec.successStatus)
            if (status == HttpStatusCode.NoContent) call.respond(status)
            else call.respondText(spec.encodeValue(result), ContentType.Application.Json, status)
        }
    }
}

internal class CloudAuthFacade(
    private val root: Route,
    private val protocolVersion: String,
    val config: CloudBackendServerConfig,
    private val proxies: TrustedProxyAllowlist,
    val database: PostgresDatabase,
    private val tokens: PostgresAuthTokenStore,
    private val registry: AgentCliCredentialRegistry,
    val auth: AuthService,
    private val membership: TenantMembershipService,
    private val backendId: String,
) {
    inner class Request(val call: RoutingCall, val origin: EffectiveRequestOrigin, val principal: AuthenticatedPrincipal?) {
        val ip: String get() = clientIpRateLimitKey(call, proxies)
        val user: UserContext get() = principal?.user ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)

        suspend fun session(current: UserContext?, label: String?): AuthSession {
            val passkeyAvailable = PasskeyRelyingParty.from(origin) != null
            if (current == null) return AuthSession(false, protocolVersion, passkeyAvailable = passkeyAvailable)
            val snapshot = membership.membership(current)
            val member = snapshot.members.singleOrNull { it.userId == current.userId && it.role == current.role }
                ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
            return AuthSession(
                authenticated = true, businessProtocol = protocolVersion, tokenLabel = label, backendInstanceId = backendId,
                passkeyAvailable = passkeyAvailable, userId = current.userId, displayName = member.displayName,
                tenantId = current.tenantId, tenantName = snapshot.tenant.name, role = current.role,
            )
        }

        suspend fun finishLogin(id: String): AuthSession {
            val verified = withContext(database.ioDispatcher) { auth.verifyBrowserSession(id) }
                ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
            val result = session(verified.user, verified.token?.label)
            call.appendBrowserSessionCookie(id, config.sessionTtlSeconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), origin.isSecure)
            return result
        }
    }

    suspend fun request(call: RoutingCall, requireOrigin: Boolean, resolveSession: Boolean): Request {
        val origin = resolveEffectiveOrigin(call, config, proxies)
        val supplied = call.request.headers.getAll(HttpHeaders.Origin)
        if ((requireOrigin || supplied != null) && supplied?.singleOrNull()?.let { originsMatch(it, origin.origin) } != true) {
            rejectBusiness(BusinessErrorCode.FORBIDDEN)
        }
        val explicit = call.request.headers[HttpHeaders.Authorization] != null
        val principal = if (resolveSession || explicit) call.resolveOptionalSessionPrincipal(database, tokens, registry) else null
        if (explicit && principal == null) rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        if (principal != null && principal.role != TokenRole.FrontendClient) rejectBusiness(BusinessErrorCode.FORBIDDEN)
        return Request(call, origin, principal)
    }

    fun <B, R> endpoint(
        spec: BusinessHttpRoute<Unit, B, R>, requireOrigin: Boolean = false, action: suspend Request.(B) -> R,
    ) {
        val authenticated = spec in AuthRoutes.authenticated
        root.authEndpoint(spec) { body ->
            val context = this@CloudAuthFacade.request(this, requireOrigin, authenticated || spec == AuthRoutes.session)
            if (authenticated && context.principal == null) rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
            if (authenticated && context.principal?.viaCookie == true && request.headers[HttpHeaders.Origin] == null) {
                rejectBusiness(BusinessErrorCode.FORBIDDEN)
            }
            context.action(body)
        }
    }
}

internal fun Routing.installCloudHttpRoutes(
    protocolVersion: String,
    config: CloudBackendServerConfig,
    sharedRedis: SharedRedisClient,
    trustedProxies: TrustedProxyAllowlist,
    database: PostgresDatabase,
    tokenStore: PostgresAuthTokenStore,
    agentCliRegistry: AgentCliCredentialRegistry,
    auth: AuthService,
    membership: TenantMembershipService,
    invitations: TenantInvitationService,
    activeHub: EnvironmentConnectionHub,
    oauthAttempts: PostgresOAuthAttemptStore?,
    onBrowserSessionRevoked: suspend (sessionId: String) -> Unit,
    checkRedisReady: suspend () -> Boolean,
    checkTurnWakeupWorkerReady: (suspend () -> Boolean)?,
    webAssets: CloudWebAssetIndex = CloudWebAssetIndex.load(config),
    isDraining: () -> Boolean = { false },
) {
    // Ktor reuses these route nodes when the handlers are registered. Parent validators
    // run before the nested bearer authentication and only once per HTTP handshake.
    fun limitPublicRoute(path: String, bucket: String, perMinute: Int) {
        val limiter = RedisIpAttemptLimiter(sharedRedis, config.commandAdmissionNamespace, bucket, perMinute, 1.minutes)
        route(path) {
            install(createRouteScopedPlugin("IpLimit-$bucket") {
                onCallValidators { call ->
                    if (!call.isHandled) call.allowIpAttempt(limiter, trustedProxies)
                }
            })
        }
    }
    limitPublicRoute(AgentConnectWebSocketPath, "agent-handshake", 60)
    limitPublicRoute(EnvironmentCliManifestPath, "cli-manifest", 120)
    limitPublicRoute("$EnvironmentCliDownloadPrefix/{asset}", "cli-asset", 30)
    val loginLimiter = RedisIpAttemptLimiter(sharedRedis, config.commandAdmissionNamespace, "token-login", 10, 5.minutes)

    installCloudHealthRoutes(
        protocolVersion = protocolVersion,
        backendInstanceId = { activeHub.channel.backendInstanceId.value },
        checkPostgresReady = {
            database.isReady()
        },
        checkRedisReady = checkRedisReady,
        checkTurnWakeupWorkerReady = checkTurnWakeupWorkerReady,
        isDraining = isDraining,
        webRelease = { webAssets.release },
    )

    val facade = CloudAuthFacade(
        this, protocolVersion, config, trustedProxies, database, tokenStore, agentCliRegistry,
        auth, membership, activeHub.channel.backendInstanceId.value,
    )
    with(facade) {
        endpoint(AuthRoutes.session) {
            webAssets.release?.let { release ->
                call.response.header(KodexWebReleaseHeader, release)
            }
            config.publicStaticBaseUrl?.let { call.response.header(KodexStaticOriginHeader, it) }
            session(principal?.user, principal?.label)
        }
        installCloudPasswordRoutes()
        installCloudPasskeyRoutes(sharedRedis)
        installCloudDeviceAuthApi()
        endpoint(AuthRoutes.loginToken) { input ->
            if (!loginLimiter.tryAcquire(ip)) rejectBusiness(BusinessErrorCode.RATE_LIMITED)
            val token = input.token.trim()
            if (agentCliRegistry.isCliToken(token)) rejectBusiness(BusinessErrorCode.FORBIDDEN)
            val id = withContext(database.ioDispatcher) {
                val verified = auth.verifyDeviceToken(token) ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
                if (verified !is VerifiedDeviceToken.Personal) rejectBusiness(BusinessErrorCode.FORBIDDEN)
                tokenStore.createBrowserSession(verified, config.sessionTtlSeconds)
            }
            finishLogin(id)
        }
        endpoint(AuthRoutes.logout) {
            val sessionId = call.sessions.get<CloudSessionCookie>()?.sessionId?.trim()
            if (!sessionId.isNullOrEmpty()) {
                withContext(database.ioDispatcher) { auth.revokeBrowserSession(sessionId) }
                onBrowserSessionRevoked(sessionId)
            }
            call.appendBrowserSessionCookie(value = "", maxAgeSeconds = 0, secure = origin.isSecure)
        }
        endpoint(AuthRoutes.lookupTenantInvitation) { input ->
            val invite = invitations.lookup(ip, input.token)
            TenantInvitationPreview(invite.tenantId, invite.role, invite.expiresAt)
        }
        endpoint(AuthRoutes.acceptTenantInvitation) { input ->
            invitations.accept(ip, input)
        }
    }

    installCloudDeviceApproval(facade)

    if (oauthAttempts != null) {
        route(CloudMcpOAuthCallbackPath) {
            install(NoStoreHeadersPlugin)
            get {
                call.response.header("Referrer-Policy", "no-referrer")
                val accepted = oauthAttempts.handleCallback(call.request.queryParameters.toMap())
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
}

internal fun Routing.installCloudStaticWebRoutes(
    config: CloudBackendServerConfig,
    webAssets: CloudWebAssetIndex = CloudWebAssetIndex.load(config),
) {
    // Never fall back unmatched /api or /api/* routes or methods to SPA index.html.
    route("/api/{...}") {
        install(NoStoreHeadersPlugin)
        handle {
            call.respond(HttpStatusCode.NotFound)
        }
    }
    installCloudWebAssetsRoutes(webAssets, config.publicStaticBaseUrl)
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
