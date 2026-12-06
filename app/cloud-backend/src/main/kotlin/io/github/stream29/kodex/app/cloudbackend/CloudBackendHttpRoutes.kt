package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.env.protocol.TokenRole
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.http.content.CompressedFileType
import io.ktor.server.http.content.staticFiles
import io.ktor.server.http.content.staticResources
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.queryString
import io.ktor.server.request.receiveNullable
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal suspend fun runReadinessChecks(
    timeout: Duration = 2.seconds,
    checkPostgres: suspend () -> Boolean,
    checkRedis: suspend () -> Boolean,
    checkTurnWakeupWorker: suspend () -> Boolean,
): Triple<Boolean, Boolean, Boolean> = coroutineScope {
    val results = listOf(checkPostgres, checkRedis, checkTurnWakeupWorker).map { check ->
        async {
            withTimeoutOrNull(timeout) {
                runCatching { check() }.getOrDefault(false)
            } ?: false
        }
    }.awaitAll()
    Triple(results[0], results[1], results[2])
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
            val (pgOk, redisOk, wakeupWorkerOk) = runReadinessChecks(
                checkPostgres = {
                    database.suspendTransaction { exec("SELECT 1") { it.next() } == true }
                },
                checkRedis = checkRedisReady,
                checkTurnWakeupWorker = checkTurnWakeupWorkerReady,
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
            val token = call.receiveNullable<LoginRequest>()?.token?.trim()
            if (token.isNullOrEmpty()) {
                call.respond(HttpStatusCode.BadRequest, CloudErrorResponse("Device token is required."))
                return@post
            }
            val cliRole = when {
                activeHub.acpCliRegistry.verify(token) != null -> TokenRole.AcpCli
                agentCliRegistry.verify(token) != null -> TokenRole.AgentCli
                else -> null
            }
            if (cliRole != null) {
                call.respond(
                    HttpStatusCode.Forbidden,
                    CloudErrorResponse("Token role $cliRole is not permitted for browser login."),
                )
                return@post
            }
            if (token.startsWith(AcpCliTokenPrefix)) {
                call.respond(HttpStatusCode.Unauthorized, CloudErrorResponse("Invalid or revoked device token."))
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
            contentType { file ->
                val baseName = file.name.removeSuffix(".br").removeSuffix(".gz")
                if (baseName.endsWith(".wasm", ignoreCase = true)) ApplicationWasm else null
            }
        }
    } else {
        staticResources("/", "static/web") {
            enableAutoHeadResponse()
            preCompressed(CompressedFileType.BROTLI, CompressedFileType.GZIP)
            lastModified { null }
            contentType { url ->
                val basePath = url.path.removeSuffix(".br").removeSuffix(".gz")
                if (basePath.endsWith(".wasm", ignoreCase = true)) ApplicationWasm else null
            }
        }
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
