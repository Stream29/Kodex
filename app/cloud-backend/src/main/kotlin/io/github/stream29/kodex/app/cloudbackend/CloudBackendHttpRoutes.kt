package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.lettuce.core.api.StatefulRedisConnection
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.http.content.CompressedFileType
import io.ktor.server.http.content.staticFiles
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.queryString
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Routing
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.sessions.get
import io.ktor.server.sessions.sessions
import io.ktor.util.toMap
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** The shared client owns the connection and reconnect lifecycle. Keep the PING failure for /readyz. */
internal class CloudRedisReadiness(private val client: SharedRedisClient) {
    private val lock = Mutex()
    @Volatile private var connection: StatefulRedisConnection<String, String>? = null

    suspend fun check(): Boolean {
        val conn = connection?.takeIf { it.isOpen } ?: lock.withLock {
            connection?.takeIf { it.isOpen } ?: client.connectStrings().also { connection = it }
        }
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

internal fun Routing.installCloudHttpRoutes(
    config: CloudBackendServerConfig,
    trustedProxies: TrustedProxyAllowlist,
    database: PostgresDatabase,
    tokenStore: PostgresDeviceTokenStore,
    agentCliRegistry: AgentCliCredentialRegistry,
    adminStore: CloudAdminStore,
    passwordAuth: CloudPasswordAuth,
    passkeyAuth: CloudPasskeyAuth,
    deviceAuth: CloudDeviceAuth,
    activeHub: EnvironmentConnectionHub,
    oauthCallbackHub: CloudOAuthCallbackHub,
    onBrowserSessionRevoked: suspend (sessionId: String) -> Unit,
    checkRedisReady: suspend () -> Boolean,
    checkTurnWakeupWorkerReady: suspend () -> Boolean,
) {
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
            val failures = linkedMapOf<String, String>()
            val (pgOk, redisOk, wakeupWorkerOk) = runReadinessChecks(
                checkPostgres = {
                    database.suspendTransaction { exec("SELECT 1") { it.next() } == true }
                },
                checkRedis = checkRedisReady,
                checkTurnWakeupWorker = checkTurnWakeupWorkerReady,
                onFailure = { component, diagnostic -> failures[component] = diagnostic },
            )
            val ready = pgOk && redisOk && wakeupWorkerOk
            val status = if (ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
            call.respond(
                status,
                ReadyzResponse(
                    status = if (ready) "ready" else "not_ready",
                    businessProtocol = BackendBusinessProtocol,
                    postgres = pgOk,
                    redis = redisOk,
                    turnWakeupWorker = wakeupWorkerOk,
                    failures = failures,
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
            val principal = call.resolveOptionalSessionPrincipal(database, tokenStore, agentCliRegistry)
            if (principal != null && principal.role != TokenRole.FrontendClient) {
                call.respond(
                    HttpStatusCode.Forbidden,
                    CloudErrorResponse("Token role ${principal.role} is forbidden on /api/v1/auth/session."),
                )
                return@get
            }
            val admin = withContext(database.ioDispatcher) { adminStore.status() }
            val payload = CloudSessionAuthInfo(
                authenticated = principal != null,
                businessProtocol = BackendBusinessProtocol,
                tokenLabel = principal?.label,
                backendInstanceId = activeHub.backendInstanceId.value.takeIf { principal != null },
                setupRequired = admin.username == null,
                passkeyAvailable = admin.passkeyAvailable &&
                    PasskeyRelyingParty.from(resolveEffectiveOrigin(call, config, trustedProxies)) != null,
                username = admin.username,
            )
            call.respond(HttpStatusCode.OK, payload)
        }

        installCloudPasswordRoutes(
            config, trustedProxies, database, tokenStore, agentCliRegistry, passwordAuth, activeHub.backendInstanceId,
        )
        installCloudPasskeyRoutes(
            config, trustedProxies, database, tokenStore, agentCliRegistry, passkeyAuth, activeHub.backendInstanceId,
        )
        installCloudDeviceAuthApi(config, trustedProxies, database, tokenStore, agentCliRegistry, deviceAuth)

        post("/auth/login") {
            val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
            if (!call.allowAuthFacadeRequest(database, tokenStore, agentCliRegistry, effectiveOrigin)) return@post
            val token = call.receive<LoginRequest?>()?.token?.trim()
            if (token.isNullOrEmpty()) {
                call.respond(HttpStatusCode.BadRequest, CloudErrorResponse("Device token is required."))
                return@post
            }
            if (agentCliRegistry.verify(token) != null) {
                call.respond(
                    HttpStatusCode.Forbidden,
                    CloudErrorResponse("Token role ${TokenRole.AgentCli} is not permitted for browser login."),
                )
                return@post
            }
            val record = withContext(database.ioDispatcher) { tokenStore.verifyDeviceToken(token) }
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
                    businessProtocol = BackendBusinessProtocol,
                    tokenLabel = record.label,
                    backendInstanceId = activeHub.backendInstanceId.value,
                ),
            )
        }

        post("/auth/logout") {
            val effectiveOrigin = resolveEffectiveOrigin(call, config, trustedProxies)
            if (!call.allowAuthFacadeRequest(database, tokenStore, agentCliRegistry, effectiveOrigin)) return@post
            val sessionId = call.sessions.get<CloudSessionCookie>()?.sessionId?.trim()
            if (!sessionId.isNullOrEmpty()) {
                withContext(database.ioDispatcher) { tokenStore.revokeBrowserSession(sessionId) }
                onBrowserSessionRevoked(sessionId)
            }
            call.appendBrowserSessionCookie(value = "", maxAgeSeconds = 0, secure = effectiveOrigin.isSecure)
            call.respond(HttpStatusCode.NoContent)
        }
    }

    installCloudDeviceApproval(config, trustedProxies, database, tokenStore, agentCliRegistry, deviceAuth)

    for ((callbackPath, target) in listOf(
        CloudMcpOAuthCallbackPath to CloudOAuthCallbackTarget.Mcp,
    )) {
        route(callbackPath) {
            install(NoStoreHeadersPlugin)
            get {
                call.response.header("Referrer-Policy", "no-referrer")
                val rawQuery = call.request.queryString()
                val queryMap = call.request.queryParameters.toMap()
                val accepted = oauthCallbackHub.handleCallback(
                    target = target,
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
}

internal fun Routing.installCloudStaticWebRoutes(config: CloudBackendServerConfig) {
    // Never fall back unmatched /api or /api/* routes or methods to SPA index.html.
    route("/api/{...}") {
        install(NoStoreHeadersPlugin)
        handle {
            call.respond(HttpStatusCode.NotFound)
        }
    }
    if (config.staticDir != null) {
        val rootDir = File(config.staticDir)
        require(rootDir.isDirectory) { "Static web directory does not exist: ${config.staticDir}" }
        staticFiles("/", rootDir) {
            enableAutoHeadResponse()
            preCompressed(CompressedFileType.BROTLI, CompressedFileType.GZIP)
            lastModified { null }
            contentType { file -> cloudStaticAssetContentType(file.name) }
        }
    } else {
        staticResources("/", "static/web") {
            enableAutoHeadResponse()
            preCompressed(CompressedFileType.BROTLI, CompressedFileType.GZIP)
            lastModified { null }
            contentType { url -> cloudStaticAssetContentType(url.path) }
        }
    }
}

private fun cloudStaticAssetContentType(path: String): ContentType? =
    when (path.removeSuffix(".br").removeSuffix(".gz").substringAfterLast('.').lowercase()) {
        "wasm" -> ApplicationWasm
        "ttf" -> ContentType.Font.Ttf
        else -> null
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
