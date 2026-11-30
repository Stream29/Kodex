package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.rpc.client.RpcWireSerializers
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.local.BackendConnectionState
import io.github.stream29.kodex.rpc.local.FrontendRpcConnection
import io.github.stream29.kodex.rpc.websocket.WebSocketRpcTransport
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondSource
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Source
import kotlinx.rpc.krpc.rpcServerConfig
import kotlinx.rpc.krpc.serialization.json.json
import kotlinx.rpc.krpc.server.KrpcServer
import kotlinx.rpc.registerService
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.seconds

internal const val DesktopSessionCookieName: String = "kodex_desktop_session"
private val SecretHexPattern = Regex("[0-9a-f]{64}")
private val AssetSegmentPattern = Regex("[A-Za-z0-9_@.-]+")

private data class ActiveLoopbackSession(
    val socket: DefaultWebSocketServerSession,
    val transport: WebSocketRpcTransport,
)

internal fun frontendAssetPath(path: String): Boolean =
    path.isNotEmpty() &&
        !path.startsWith('/') &&
        '\u0000' !in path &&
        '\\' !in path &&
        path.split('/').all { AssetSegmentPattern.matches(it) && it != "." && it != ".." }

internal fun constantTimeEquals(a: String, b: String): Boolean {
    val aBytes = a.encodeToByteArray()
    val bBytes = b.encodeToByteArray()
    val maxLen = maxOf(aBytes.size, bBytes.size)
    var diff = aBytes.size xor bBytes.size
    for (i in 0 until maxLen) {
        val ab = if (i < aBytes.size) aBytes[i].toInt() else 0
        val bb = if (i < bBytes.size) bBytes[i].toInt() else 0
        diff = diff or (ab xor bb)
    }
    return diff == 0
}

private fun sanitizeHostFailureReason(reason: String?): String =
    reason?.trim()?.takeIf { it.isNotEmpty() } ?: "Main-process cloud backend connection failed."

private fun truncateCloseReason(reason: String): String {
    val bytes = reason.encodeToByteArray()
    if (bytes.size <= 120) return reason
    var end = reason.length
    while (end > 0 && reason.substring(0, end).encodeToByteArray().size > 120) {
        end--
    }
    return reason.substring(0, end)
}

public actual suspend fun <R> withCloudDesktopFrontendHost(
    connection: FrontendRpcConnection,
    workingDirectory: String,
    backendLabel: String,
    openResource: (String) -> Source?,
    newSecret: () -> String,
    block: suspend CoroutineScope.(privateLaunchUrl: String) -> R,
): R = coroutineScope {
    require(workingDirectory.isNotBlank() && '\u0000' !in workingDirectory) {
        "Desktop frontend host requires a valid working directory."
    }
    val safeLabel = backendLabel.trim().takeIf { it.isNotEmpty() && '\u0000' !in it }
    val ticket = newSecret()
    val sessionSecret = newSecret()
    require(SecretHexPattern.matches(ticket) && SecretHexPattern.matches(sessionSecret)) {
        "Desktop host secrets must be 64-character lowercase hex strings."
    }
    require(ticket != sessionSecret) { "Desktop host launch ticket and session secret must differ." }
    check(openResource("index.html")?.use { true } == true) { "Embedded website unavailable." }

    val ticketMutex = Mutex()
    var ticketConsumed = false

    val sessionsMutex = Mutex()
    val activeSessions = mutableSetOf<ActiveLoopbackSession>()
    var stopping = false

    suspend fun closeActiveSessions(failureReason: String?) {
        val snapshot = sessionsMutex.withLock {
            val copy = activeSessions.toList()
            activeSessions.clear()
            copy
        }
        if (snapshot.isEmpty()) return
        coroutineScope {
            snapshot.map { session ->
                async {
                    withContext(NonCancellable) {
                        if (failureReason != null) {
                            withTimeoutOrNull(1.seconds) {
                                runCatching {
                                    session.socket.send(
                                        Frame.Close(
                                            CloseReason(
                                                CloseReason.Codes.VIOLATED_POLICY,
                                                truncateCloseReason(failureReason),
                                            ),
                                        ),
                                    )
                                    session.socket.flush()
                                }
                            }
                        }
                        session.transport.shutdown()
                    }
                }
            }.awaitAll()
        }
    }

    val globalProxy = CloudBridgingGlobalRpc(connection)
    val runtimeProxy = CloudBridgingAgentRuntimeRpc(connection)
    var resolvedPort = 0
    fun ApplicationCall.effectivePort(): Int = resolvedPort.takeIf { it > 0 } ?: request.local.localPort

    val engine = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
        install(WebSockets) {
            maxFrameSize = 16L * 1024L * 1024L
        }

        intercept(ApplicationCallPipeline.Plugins) {
            if (call.request.path() != "/rpc/v1") return@intercept
            val port = call.effectivePort()
            call.desktopSecurityHeaders(port)
            if (!call.acceptsLoopbackRequest(port, originRequired = true)) {
                call.respondDesktopJson(
                    HttpStatusCode.Forbidden,
                    buildJsonObject { put("error", "Cross-origin WebSocket upgrade rejected.") }.toString(),
                )
                finish()
                return@intercept
            }
            if (!call.hasValidDesktopSession(sessionSecret)) {
                call.respondDesktopJson(
                    HttpStatusCode.Unauthorized,
                    buildJsonObject { put("error", "Desktop host session required.") }.toString(),
                )
                finish()
                return@intercept
            }
            val queryProtocol = call.request.queryParameters["protocol"]
            val headerProtocol = call.request.headers.getAll("X-Kodex-Protocol")?.singleOrNull()
            val protocolValid = queryProtocol == BackendBusinessProtocol &&
                (headerProtocol == null || headerProtocol == BackendBusinessProtocol)
            if (!protocolValid) {
                call.respondDesktopJson(
                    HttpStatusCode.UpgradeRequired,
                    buildJsonObject {
                        put("error", "Incompatible business protocol. Expected $BackendBusinessProtocol.")
                    }.toString(),
                )
                finish()
                return@intercept
            }
            if (connection.state.value == BackendConnectionState.Failed) {
                val reason = sanitizeHostFailureReason(connection.failureReason.value)
                call.respondDesktopJson(
                    HttpStatusCode.Forbidden,
                    buildJsonObject { put("error", reason) }.toString(),
                )
                finish()
                return@intercept
            }
        }

        routing {
            get("/launch") {
                val port = call.effectivePort()
                call.desktopSecurityHeaders(port)
                if (!call.acceptsLoopbackRequest(port, originRequired = false)) {
                    call.respondDesktopJson(
                        HttpStatusCode.Forbidden,
                        buildJsonObject { put("error", "Loopback request rejected.") }.toString(),
                    )
                    return@get
                }
                val candidate = call.request.queryParameters["ticket"]
                val admitted = ticketMutex.withLock {
                    if (!ticketConsumed && candidate != null && constantTimeEquals(candidate, ticket)) {
                        ticketConsumed = true
                        true
                    } else {
                        false
                    }
                }
                if (!admitted) {
                    call.respondDesktopJson(
                        HttpStatusCode.Forbidden,
                        buildJsonObject { put("error", "Invalid or already used launch ticket.") }.toString(),
                    )
                    return@get
                }
                call.response.cookies.append(
                    Cookie(
                        name = DesktopSessionCookieName,
                        value = sessionSecret,
                        path = "/",
                        httpOnly = true,
                        extensions = mapOf("SameSite" to "Strict"),
                    ),
                )
                call.respondRedirect("/", permanent = false)
            }

            get("/api/v1/auth/session") {
                val port = call.effectivePort()
                call.desktopSecurityHeaders(port)
                if (!call.acceptsLoopbackRequest(port, originRequired = false)) {
                    call.respondDesktopJson(
                        HttpStatusCode.Forbidden,
                        buildJsonObject { put("error", "Loopback request rejected.") }.toString(),
                    )
                    return@get
                }
                if (!call.hasValidDesktopSession(sessionSecret)) {
                    call.respondDesktopJson(
                        HttpStatusCode.Unauthorized,
                        buildJsonObject { put("error", "Desktop host session required.") }.toString(),
                    )
                    return@get
                }
                if (connection.state.value == BackendConnectionState.Failed) {
                    val reason = sanitizeHostFailureReason(connection.failureReason.value)
                    call.respondDesktopJson(
                        HttpStatusCode.Forbidden,
                        buildJsonObject { put("error", reason) }.toString(),
                    )
                    return@get
                }
                call.respondDesktopJson(
                    HttpStatusCode.OK,
                    buildJsonObject {
                        put("authenticated", true)
                        put("business_protocol", BackendBusinessProtocol)
                        put("working_directory", workingDirectory)
                        if (safeLabel != null) put("token_label", safeLabel)
                        put("hostManagedAuth", true)
                    }.toString(),
                )
            }

            post("/api/v1/auth/login") {
                call.desktopSecurityHeaders(call.effectivePort())
                call.respondDesktopJson(
                    HttpStatusCode.Forbidden,
                    buildJsonObject { put("error", "Authentication is managed by the Kodex desktop host.") }.toString(),
                )
            }

            post("/api/v1/auth/logout") {
                call.desktopSecurityHeaders(call.effectivePort())
                call.respondDesktopJson(
                    HttpStatusCode.Forbidden,
                    buildJsonObject { put("error", "Authentication is managed by the Kodex desktop host.") }.toString(),
                )
            }

            webSocket("/rpc/v1") {
                val transport = WebSocketRpcTransport(this, coroutineContext)
                val active = ActiveLoopbackSession(socket = this, transport = transport)
                try {
                    val admitted = sessionsMutex.withLock {
                        if (stopping || connection.state.value == BackendConnectionState.Failed) {
                            false
                        } else {
                            activeSessions.add(active)
                            true
                        }
                    }
                    if (!admitted) {
                        if (connection.state.value == BackendConnectionState.Failed) {
                            val reason = sanitizeHostFailureReason(connection.failureReason.value)
                            withTimeoutOrNull(1.seconds) {
                                runCatching {
                                    send(
                                        Frame.Close(
                                            CloseReason(
                                                CloseReason.Codes.VIOLATED_POLICY,
                                                truncateCloseReason(reason),
                                            ),
                                        ),
                                    )
                                    flush()
                                }
                            }
                        }
                        return@webSocket
                    }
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
                    rpcServer.registerService<GlobalRpc> { globalProxy }
                    rpcServer.registerService<AgentRuntimeRpc> { runtimeProxy }
                    transport.awaitClosed()
                } finally {
                    withContext(NonCancellable) {
                        sessionsMutex.withLock { activeSessions.remove(active) }
                        transport.shutdown()
                    }
                }
            }

            get("/") {
                call.serveEmbeddedAsset(call.effectivePort(), "index.html", openResource)
            }

            get("/{path...}") {
                val port = call.effectivePort()
                val rawPath = call.request.path()
                if (".." in rawPath || '\\' in rawPath || '\u0000' in rawPath) {
                    call.desktopSecurityHeaders(port)
                    call.respondText("Not found.", status = HttpStatusCode.NotFound)
                    return@get
                }
                val assetPath = call.parameters.getAll("path")?.joinToString("/").orEmpty().ifEmpty { "index.html" }
                call.serveEmbeddedAsset(port, assetPath, openResource)
            }
        }
    }

    val failureWatcher = launch(Dispatchers.Default) {
        connection.state.first { it == BackendConnectionState.Failed }
        val reason = sanitizeHostFailureReason(connection.failureReason.value)
        closeActiveSessions(reason)
    }

    var primary: Throwable? = null
    try {
        engine.startSuspend()
        val port = engine.engine.resolvedConnectors().single().port
        resolvedPort = port
        block("http://127.0.0.1:$port/launch?ticket=$ticket")
    } catch (failure: Throwable) {
        primary = failure
        throw failure
    } finally {
        withContext(NonCancellable) {
            suspend fun cleanup(action: suspend () -> Unit) {
                try {
                    action()
                } catch (failure: Throwable) {
                    if (primary == null) primary = failure else if (primary !== failure) primary.addSuppressed(failure)
                }
            }
            sessionsMutex.withLock { stopping = true }
            cleanup { failureWatcher.cancelAndJoin() }
            cleanup { closeActiveSessions(failureReason = null) }
            cleanup { engine.stopSuspend() }
        }
        if (primary != null && currentCoroutineContext().isActive) throw requireNotNull(primary)
    }
}

private suspend fun ApplicationCall.serveEmbeddedAsset(
    port: Int,
    path: String,
    openResource: (String) -> Source?,
) {
    desktopSecurityHeaders(port)
    if (!acceptsLoopbackRequest(port, originRequired = false)) {
        respondDesktopJson(
            HttpStatusCode.Forbidden,
            buildJsonObject { put("error", "Loopback request rejected.") }.toString(),
        )
        return
    }
    if (!frontendAssetPath(path)) {
        respondText("Not found.", status = HttpStatusCode.NotFound)
        return
    }
    val resource = openResource(path)
    if (resource == null) {
        respondText("Not found.", status = HttpStatusCode.NotFound)
        return
    }
    resource.use { respondSource(it, frontendAssetType(path)) }
}

private fun ApplicationCall.acceptsLoopbackRequest(port: Int, originRequired: Boolean): Boolean {
    val expectedHost = "127.0.0.1:$port"
    if (request.headers.getAll(HttpHeaders.Host)?.singleOrNull() != expectedHost) return false
    val origins = request.headers.getAll(HttpHeaders.Origin)
    if (origins == null && originRequired) return false
    if (origins != null && origins.singleOrNull() != "http://$expectedHost") return false
    return request.headers["Sec-Fetch-Site"] != "cross-site"
}

private fun ApplicationCall.hasValidDesktopSession(sessionSecret: String): Boolean {
    val cookie = request.cookies[DesktopSessionCookieName] ?: return false
    return constantTimeEquals(cookie, sessionSecret)
}

private fun ApplicationCall.desktopSecurityHeaders(port: Int) {
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Referrer-Policy", "no-referrer")
    response.header("X-Frame-Options", "DENY")
    response.header(
        "Content-Security-Policy",
        "default-src 'self' 'wasm-unsafe-eval'; connect-src 'self' ws://127.0.0.1:$port; " +
            "style-src 'self' 'unsafe-inline'; img-src 'self' data: blob:; font-src 'self' data:; " +
            "worker-src 'self' blob:; object-src 'none'; base-uri 'none'; frame-ancestors 'none'; form-action 'none'",
    )
}

private suspend fun ApplicationCall.respondDesktopJson(status: HttpStatusCode, body: String) {
    respondText(text = body, contentType = ContentType.Application.Json, status = status)
}

private fun frontendAssetType(path: String): ContentType = when (path.substringAfterLast('.').lowercase()) {
    "html" -> ContentType.Text.Html
    "js", "mjs" -> ContentType.Application.JavaScript
    "wasm" -> ContentType("application", "wasm")
    "css" -> ContentType.Text.CSS
    "json" -> ContentType.Application.Json
    "svg" -> ContentType.Image.SVG
    "png" -> ContentType.Image.PNG
    "ico" -> ContentType("image", "x-icon")
    "ttf" -> ContentType("font", "ttf")
    "woff" -> ContentType("font", "woff")
    "woff2" -> ContentType("font", "woff2")
    "txt", "md" -> ContentType.Text.Plain
    else -> ContentType.Application.OctetStream
}
