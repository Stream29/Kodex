package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.backend.persistence.CloudMcpOAuthCallbackPath
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.app.backend.persistence.PostgresOAuthAttemptStore
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.auth.PasskeyRelyingParty
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.Hook
import io.ktor.server.application.PipelineCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.receive
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.util.AttributeKey
import io.ktor.util.pipeline.PipelineContext
import io.ktor.util.toMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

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
    timeout: Duration = 2.seconds,
    checkPostgres: suspend () -> Boolean,
    checkRedis: suspend () -> Boolean,
    checkTurnWakeupWorker: suspend () -> Boolean,
    onFailure: (component: String, diagnostic: String) -> Unit = { _, _ -> },
): Triple<Boolean, Boolean, Boolean> = coroutineScope {
    val probes = listOf("postgres" to checkPostgres, "redis" to checkRedis, "turn_wakeup_worker" to checkTurnWakeupWorker)
    val failures = probes.map { (_, check) ->
        async {
            try {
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
        }
    }.awaitAll()
    failures.forEachIndexed { index, failure -> if (failure != null) onFailure(probes[index].first, failure) }
    Triple(failures[0] == null, failures[1] == null, failures[2] == null)
}

private val httpRoutesLogger = KotlinLogging.logger {}

private val ProbePureWriteScopeKey = AttributeKey<ProbePureWriteScope>("ProbePureWriteScope")

private class ProbePureWriteScope(
    val routeLabel: String,
    val expectedStatus: HttpStatusCode,
)

private object ProbePureWriteHook : Hook<suspend PipelineContext<Any, PipelineCall>.(Any) -> Unit> {
    override fun install(
        pipeline: ApplicationCallPipeline,
        handler: suspend PipelineContext<Any, PipelineCall>.(Any) -> Unit,
    ) {
        pipeline.sendPipeline.intercept(ApplicationSendPipeline.After, handler)
    }
}

private val ProbePureWritePlugin = createRouteScopedPlugin("ProbePureWrite") {
    on(ProbePureWriteHook) { subject ->
        val scope = context.attributes.getOrNull(ProbePureWriteScopeKey) ?: return@on
        if (subject !is OutgoingContent) return@on
        context.attributes.remove(ProbePureWriteScopeKey)
        val status = subject.status ?: context.response.status() ?: scope.expectedStatus
        val completed = context.respondPureWrite(
            routeLabel = scope.routeLabel,
            status = status,
            logger = httpRoutesLogger,
        ) {
            proceed()
        }
        if (!completed) finish()
    }
}

private suspend inline fun <reified T : Any> ApplicationCall.respondProbe(
    routeLabel: String,
    status: HttpStatusCode,
    payload: T,
) {
    attributes.put(ProbePureWriteScopeKey, ProbePureWriteScope(routeLabel, status))
    try {
        respond(status, payload)
    } finally {
        attributes.remove(ProbePureWriteScopeKey)
    }
}

internal fun Routing.installCloudHealthRoutes(
    protocolVersion: String,
    backendInstanceId: () -> String,
    checkPostgresReady: suspend () -> Boolean,
    checkRedisReady: suspend () -> Boolean,
    checkTurnWakeupWorkerReady: suspend () -> Boolean,
    isDraining: () -> Boolean = { false },
    readinessTimeout: Duration = 2.seconds,
) {
    route("/healthz") {
        install(NoStoreHeadersPlugin)
        install(ProbePureWritePlugin)
        get {
            call.trackBusinessDisconnect()
            val payload = HealthzResponse(
                status = "ok",
                businessProtocol = protocolVersion,
                backendInstanceId = backendInstanceId(),
            )
            call.respondProbe(
                routeLabel = "GET /healthz",
                status = HttpStatusCode.OK,
                payload = payload,
            )
        }
    }

    route("/readyz") {
        install(NoStoreHeadersPlugin)
        install(ProbePureWritePlugin)
        get {
            call.trackBusinessDisconnect()
            val failures = linkedMapOf<String, String>()
            val (pgOk, redisOk, wakeupWorkerOk) = runReadinessChecks(
                timeout = readinessTimeout,
                checkPostgres = checkPostgresReady,
                checkRedis = checkRedisReady,
                checkTurnWakeupWorker = checkTurnWakeupWorkerReady,
                onFailure = { component, diagnostic -> failures[component] = diagnostic },
            )
            if (isDraining()) failures["backend"] = "Backend is draining."
            val ready = failures.isEmpty()
            val status = if (ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
            val payload = ReadyzResponse(
                status = if (ready) "ready" else "not_ready",
                businessProtocol = protocolVersion,
                postgres = pgOk,
                redis = redisOk,
                turnWakeupWorker = wakeupWorkerOk,
                failures = failures,
            )
            call.respondProbe(
                routeLabel = "GET /readyz",
                status = status,
                payload = payload,
            )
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
    activeHub: EnvironmentConnectionHub,
    oauthAttempts: PostgresOAuthAttemptStore?,
    onBrowserSessionRevoked: suspend (sessionId: String) -> Unit,
    checkRedisReady: suspend () -> Boolean,
    checkTurnWakeupWorkerReady: suspend () -> Boolean,
    webAssets: CloudWebAssetIndex = CloudWebAssetIndex.load(config),
    isDraining: () -> Boolean = { false },
) {
    installCloudHealthRoutes(
        protocolVersion = protocolVersion,
        backendInstanceId = { activeHub.channel.backendInstanceId.value },
        checkPostgresReady = {
            database.suspendTransaction { exec("SELECT 1") { it.next() } == true }
        },
        checkRedisReady = checkRedisReady,
        checkTurnWakeupWorkerReady = checkTurnWakeupWorkerReady,
        isDraining = isDraining,
    )

    route("/api/v1") {
        install(NoStoreHeadersPlugin)
        install(RequestBodyLimit) {
            bodyLimit { MaxJsonBodyBytes.toLong() }
        }

        get("/auth/session") {
            val principal = call.resolveOptionalSessionPrincipal(database, tokenStore, agentCliRegistry)
            if (principal != null && principal.role != TokenRole.FrontendClient) {
                call.respond(
                    HttpStatusCode.Forbidden,
                    CloudErrorResponse("Token role ${principal.role} is forbidden on /api/v1/auth/session."),
                )
                return@get
            }
            val admin = withContext(database.ioDispatcher) { auth.status() }
            val payload = CloudSessionAuthInfo(
                authenticated = principal != null,
                businessProtocol = protocolVersion,
                tokenLabel = principal?.label,
                backendInstanceId = activeHub.channel.backendInstanceId.value.takeIf { principal != null },
                setupRequired = admin.username == null,
                passkeyAvailable = admin.passkeyAvailable &&
                    PasskeyRelyingParty.from(resolveEffectiveOrigin(call, config, trustedProxies)) != null,
                username = admin.username,
            )
            webAssets.release?.let { release ->
                call.response.header(KodexWebReleaseHeader, release)
            }
            call.respond(HttpStatusCode.OK, payload)
        }

        installCloudPasswordRoutes(
            protocolVersion, config, trustedProxies, database, tokenStore, agentCliRegistry, auth, activeHub.channel.backendInstanceId,
        )
        installCloudPasskeyRoutes(
            protocolVersion, config, trustedProxies, database, tokenStore, agentCliRegistry, auth, activeHub.channel.backendInstanceId,
            sharedRedis,
        )
        installCloudDeviceAuthApi(config, trustedProxies, database, tokenStore, agentCliRegistry, auth)

        post("/auth/login") {
            val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
            if (!call.allowAuthFacadeRequest(database, tokenStore, agentCliRegistry, effectiveOrigin)) return@post
            val token = call.receive<LoginRequest?>()?.token?.trim()
            if (token.isNullOrEmpty()) {
                call.respond(HttpStatusCode.BadRequest, CloudErrorResponse("Device token is required."))
                return@post
            }
            if (agentCliRegistry.isCliToken(token)) {
                call.respond(
                    HttpStatusCode.Forbidden,
                    CloudErrorResponse("Token role ${TokenRole.AgentCli} is not permitted for browser login."),
                )
                return@post
            }
            val record = withContext(database.ioDispatcher) { auth.verifyDeviceToken(token) }
            if (record == null) {
                call.respond(HttpStatusCode.Unauthorized, CloudErrorResponse("Invalid or revoked device token."))
                return@post
            }
            if (record.role != TokenRole.FrontendClient) {
                call.respond(HttpStatusCode.Forbidden, CloudErrorResponse("Token role ${record.role} is not permitted for browser login."))
                return@post
            }
            val sessionId = withContext(database.ioDispatcher) {
                tokenStore.createBrowserSession(record.tokenId, config.sessionTtlSeconds)
            }
            call.appendBrowserSessionCookie(
                value = sessionId,
                maxAgeSeconds = config.sessionTtlSeconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                secure = effectiveOrigin.isSecure,
            )
            call.respond(
                HttpStatusCode.OK,
                CloudSessionAuthInfo(
                    authenticated = true,
                    businessProtocol = protocolVersion,
                    tokenLabel = record.label,
                    backendInstanceId = activeHub.channel.backendInstanceId.value,
                ),
            )
        }

        post("/auth/logout") {
            val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
            if (!call.allowAuthFacadeRequest(database, tokenStore, agentCliRegistry, effectiveOrigin)) return@post
            val sessionId = call.sessions.get<CloudSessionCookie>()?.sessionId?.trim()
            if (!sessionId.isNullOrEmpty()) {
                withContext(database.ioDispatcher) { auth.revokeBrowserSession(sessionId) }
                onBrowserSessionRevoked(sessionId)
            }
            call.appendBrowserSessionCookie(value = "", maxAgeSeconds = 0, secure = effectiveOrigin.isSecure)
            call.respond(HttpStatusCode.NoContent)
        }
    }

    installCloudDeviceApproval(config, trustedProxies, database, tokenStore, agentCliRegistry, auth)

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
    installCloudWebAssetsRoutes(webAssets)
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
