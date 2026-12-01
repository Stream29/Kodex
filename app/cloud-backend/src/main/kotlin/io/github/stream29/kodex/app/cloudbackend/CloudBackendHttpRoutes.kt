package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.auth.authenticate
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val httpRoutesLogger = KotlinLogging.logger {}

internal suspend fun runReadinessChecks(
    timeout: Duration = 2.seconds,
    checkPostgres: suspend () -> Boolean,
    checkRedis: suspend () -> Boolean,
    checkRabbitMq: suspend () -> Boolean,
): Triple<Boolean, Boolean, Boolean> = coroutineScope {
    val results = listOf(checkPostgres, checkRedis, checkRabbitMq).map { check ->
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
    activeHub: EnvironmentConnectionHub,
    oauthCallbackHub: CloudOAuthCallbackHub,
    deviceAuthGateway: OpenAiDeviceAuthGateway,
    checkRedisReady: suspend () -> Boolean,
    checkRabbitMqReady: suspend () -> Boolean,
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
            val (pgOk, redisOk, rabbitOk) = runReadinessChecks(
                checkPostgres = {
                    database.suspendTransaction { exec("SELECT 1") { it.next() } == true }
                },
                checkRedis = checkRedisReady,
                checkRabbitMq = checkRabbitMqReady,
            )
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
            val principal = call.resolveOptionalSessionPrincipal(database, tokenStore)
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
                withContext(database.ioDispatcher) { tokenStore.revokeBrowserSession(sessionId) }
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
                    httpRoutesLogger.warn { "OpenAI device auth start failed: ${failure.message}" }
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
                    httpRoutesLogger.warn { "OpenAI device auth poll failed." }
                    OpenAiDeviceAuthPollResponse(status = "failed", error = failure.message ?: "Device auth poll failed.")
                }
                call.respond(HttpStatusCode.OK, poll)
            }

            get("/environments") {
                val descriptors = withContext(database.ioDispatcher) { activeHub.refreshEnvironments() }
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
}

internal fun Routing.installCloudStaticWebRoutes(config: CloudBackendServerConfig) {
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

internal class KtorOpenAiDeviceAuthGateway(
    private val config: CloudOAuthOpenAiConfig,
    private val httpClient: HttpClient,
) : OpenAiDeviceAuthGateway {
    override suspend fun startDeviceAuth(): OpenAiDeviceAuthStartResponse {
        val body = buildJsonObject {
            put("client_id", config.clientId)
        }.toString()
        val response = httpClient.post(config.deviceAuthStartUrl) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        val text = response.bodyAsText()
        if (response.status.value !in 200..299) {
            throw IllegalStateException("OpenAI device authorization start failed (HTTP ${response.status.value}).")
        }
        val root = Json.parseToJsonElement(text) as? JsonObject
            ?: throw IllegalStateException("Invalid OpenAI device authorization start response.")
        val deviceAuthId = (root["device_auth_id"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Missing device_auth_id in OpenAI device authorization response.")
        val userCode = (root["user_code"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: (root["usercode"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Missing user_code in OpenAI device authorization response.")
        val verificationUri = (root["verification_uri"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: config.verificationUri
        val intervalSeconds = (root["interval"] as? JsonPrimitive)?.let { prim ->
            prim.intOrNull ?: prim.contentOrNull?.toIntOrNull()
        }?.coerceAtLeast(1) ?: 5
        return OpenAiDeviceAuthStartResponse(
            deviceAuthId = deviceAuthId,
            userCode = userCode,
            verificationUri = verificationUri,
            intervalSeconds = intervalSeconds,
        )
    }

    override suspend fun pollDeviceAuth(
        deviceAuthId: String,
        userCode: String?,
    ): OpenAiDeviceAuthPollResponse {
        val body = buildJsonObject {
            put("device_auth_id", deviceAuthId)
            if (!userCode.isNullOrBlank()) {
                put("user_code", userCode)
            }
        }.toString()
        val response = httpClient.post(config.deviceAuthPollUrl) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        val status = response.status.value
        val text = response.bodyAsText()
        if (status == 403 || status == 404) {
            return OpenAiDeviceAuthPollResponse(status = "pending")
        }
        val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull()
        if (status in 200..299) {
            val hasAuthorizationCode = (root?.get("authorization_code") as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true
            val hasAccessToken = (root?.get("access_token") as? JsonPrimitive)?.contentOrNull?.isNotBlank() == true
            val explicitStatus = (root?.get("status") as? JsonPrimitive)?.contentOrNull
            return when {
                hasAuthorizationCode || hasAccessToken || explicitStatus == "completed" ->
                    OpenAiDeviceAuthPollResponse(status = "completed")
                explicitStatus == "pending" ->
                    OpenAiDeviceAuthPollResponse(status = "pending")
                else ->
                    OpenAiDeviceAuthPollResponse(status = "failed", error = "Unexpected device auth poll response.")
            }
        }
        val errorCode = (root?.get("error") as? JsonPrimitive)?.contentOrNull
        if (errorCode == "authorization_pending" || errorCode == "slow_down") {
            return OpenAiDeviceAuthPollResponse(status = "pending")
        }
        return OpenAiDeviceAuthPollResponse(
            status = "failed",
            error = "Device authorization poll failed (HTTP $status).",
        )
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
