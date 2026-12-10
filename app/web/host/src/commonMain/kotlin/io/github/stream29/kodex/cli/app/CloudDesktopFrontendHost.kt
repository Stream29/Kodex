package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.env.protocol.HttpUpgradeRejection
import io.github.stream29.kodex.env.protocol.BackendPreflightProtocolMismatch
import io.github.stream29.kodex.env.protocol.classifyHttpUpgradeStatus
import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.utils.ktorclientext.createPlatformHttpClient
import io.github.stream29.kodex.utils.localstorage.ClientLocalStore
import io.github.stream29.kodex.utils.localstorage.openClientLocalStore
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header as clientHeader
import io.ktor.client.request.request as clientRequest
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.request.uri
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingHandler
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val DesktopSessionCookieName: String = "kodex_desktop_session"
private const val MaxSessionBodyBytes: Int = 65_536
internal val SecretHexPattern = Regex("[0-9a-f]{64}")
private val AssetSegmentPattern = Regex("[A-Za-z0-9_@.-]+")

private data class RelayTerminalRejection(
    val status: HttpStatusCode,
    val message: String,
)

private class RelayBackend(backendUrl: String, token: String, backendLabel: String?) {
    val endpoint = parseNormalizedBackendEndpoint(backendUrl)
    val token: String = token.trim().also {
        require(it.isNotEmpty() && it.none { ch -> ch <= ' ' }) {
            "Desktop frontend host requires a valid backend token."
        }
    }
    val label: String? = backendLabel?.trim()?.takeIf { it.isNotEmpty() && '\u0000' !in it }
    val sessionUrl = "${endpoint.httpBaseUrl}/api/v1/auth/session"
}

private class VerifiedRelayBackend(val backend: RelayBackend, val businessProtocol: String)

internal fun frontendAssetPath(path: String): Boolean =
    path.isNotEmpty() &&
        !path.startsWith('/') &&
        ".." !in path &&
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

private fun desktopErrorJson(message: String): String =
    buildJsonObject {
        put("error", message)
        put("hostManagedAuth", true)
    }.toString()

private fun sanitizeUpstreamRejection(rejection: HttpUpgradeRejection): RelayTerminalRejection = when (rejection) {
    HttpUpgradeRejection.Unauthorized -> RelayTerminalRejection(
        HttpStatusCode.Unauthorized,
        "Cloud backend rejected host authentication (HTTP 401).",
    )
    HttpUpgradeRejection.Forbidden -> RelayTerminalRejection(
        HttpStatusCode.Forbidden,
        "Cloud backend refused host access (HTTP 403).",
    )
    HttpUpgradeRejection.UpgradeRequired -> RelayTerminalRejection(
        HttpStatusCode.UpgradeRequired,
        "Cloud backend protocol mismatch (HTTP 426). Expected protocol $BackendBusinessProtocol.",
    )
}

private fun parseUpstreamSessionObject(body: String): JsonObject {
    check(body.encodeToByteArray().size <= MaxSessionBodyBytes) { "Upstream session response is too large." }
    return (runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject)
        ?: error("Upstream session response is not a valid JSON object.")
}

private fun validatePreflightSession(root: JsonObject): String {
    val authenticated = (root["authenticated"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    if (authenticated == false) throw DesktopFrontendAuthenticationRequiredException(
        "Cloud backend rejected host authentication.",
    )
    check(authenticated == true) { "Cloud backend rejected host authentication." }
    val protocol = (root["business_protocol"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
    if (protocol != BackendBusinessProtocol) {
        throw BackendPreflightProtocolMismatch(
            "Cloud backend business protocol (${protocol ?: "missing"}) is incompatible with this client ($BackendBusinessProtocol).",
        )
    }
    return protocol
}

private suspend fun preflightRelayBackend(http: HttpClient, backend: RelayBackend): VerifiedRelayBackend {
    val response = withContext(Dispatchers.Default) {
        try {
            http.clientRequest(backend.sessionUrl) {
                method = HttpMethod.Get
                clientHeader(HttpHeaders.Authorization, "Bearer ${backend.token}")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            throw IllegalStateException("Could not reach cloud backend at ${backend.endpoint.httpBaseUrl}.", failure)
        }
    }
    classifyHttpUpgradeStatus(response.status.value)?.let { rejection ->
        val message = sanitizeUpstreamRejection(rejection).message
        if (rejection == HttpUpgradeRejection.Unauthorized) throw DesktopFrontendAuthenticationRequiredException(message)
        if (rejection == HttpUpgradeRejection.UpgradeRequired) throw BackendPreflightProtocolMismatch(message)
        throw IllegalStateException(message)
    }
    check(response.status.value in 200..299) {
        "Cloud backend preflight failed (HTTP ${response.status.value})."
    }
    return VerifiedRelayBackend(backend, validatePreflightSession(parseUpstreamSessionObject(response.bodyAsText())))
}

private fun mergeHostManagedSessionJson(
    root: JsonObject,
    fallbackLabel: String?,
    publicBackendUrl: String,
): String = buildJsonObject {
    for (key in listOf("authenticated", "business_protocol", "backend_instance_id", "token_label")) {
        root[key]?.let { put(key, it) }
    }
    val existingLabel = (root["token_label"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (existingLabel.isNullOrBlank() && fallbackLabel != null) {
        put("token_label", fallbackLabel)
    }
    put("hostManagedAuth", true)
    put("backend_url", publicBackendUrl)
}.toString()

public actual suspend fun <R> withCloudDesktopFrontendHost(
    backendUrl: String,
    token: String,
    backendLabel: String,
    newSecret: () -> String,
    localStore: ClientLocalStore?,
    block: suspend CoroutineScope.(privateLaunchUrl: String) -> R,
): R = withDesktopRelay(RelayBackend(backendUrl, token, backendLabel), null, newSecret, localStore, block)

public actual suspend fun <R> withCloudDesktopConnectHost(
    defaultBackendUrl: String?,
    login: DesktopConnectLogin,
    newSecret: () -> String,
    block: suspend CoroutineScope.(privateLaunchUrl: String) -> R,
): R = withDesktopRelay(null, DesktopConnectOptions(defaultBackendUrl, login), newSecret, null, block)

private suspend fun <R> withDesktopRelay(
    configuredBackend: RelayBackend?,
    connectOptions: DesktopConnectOptions?,
    newSecret: () -> String,
    injectedLocalStore: ClientLocalStore?,
    block: suspend CoroutineScope.(privateLaunchUrl: String) -> R,
): R = coroutineScope {
    val ticket = newSecret()
    val sessionSecret = newSecret()
    require(SecretHexPattern.matches(ticket) && SecretHexPattern.matches(sessionSecret)) {
        "Desktop host secrets must be 64-character lowercase hex strings."
    }
    require(ticket != sessionSecret) { "Desktop host launch ticket and session secret must differ." }
    val relayLaunchRoute = if (connectOptions == null) DesktopRelayLaunchRoute else DesktopConnectRelayPath
    val relayLaunchPath = "$relayLaunchRoute?ticket=$ticket"
    val relayBackend = MutableStateFlow<VerifiedRelayBackend?>(null)
    val connectSecrets = connectOptions?.let {
        List(3) { newSecret() }.also { secrets ->
            require(secrets.all(SecretHexPattern::matches) && (secrets + ticket + sessionSecret).toSet().size == 5) {
                "Desktop connect secrets must be distinct 64-character lowercase hex strings."
            }
        }
    }

    // Short-lived HTTP client for session probes.
    val probeHttp = createPlatformHttpClient {
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            requestTimeoutMillis = 15_000
        }
    }
    val businessHttp = newDesktopUpstreamHttpClient()
    val staticHttp = newDesktopStaticHttpClient()
    val staticProxy = DesktopStaticProxy(this, staticHttp, ::desktopWebCacheRoot)

    val connectJob = connectOptions?.let { Job(coroutineContext.job) }
    val connect = if (connectOptions != null) {
        val (connectTicket, cookieSecret, csrfSecret) = requireNotNull(connectSecrets)
        DesktopConnect(
            options = connectOptions,
            scope = CoroutineScope(coroutineContext + requireNotNull(connectJob) + Dispatchers.Default),
            ticket = connectTicket,
            cookieSecret = cookieSecret,
            csrfSecret = csrfSecret,
            relayLaunchPath = relayLaunchPath,
            activateRelay = { endpoint, token ->
                val backend = RelayBackend(endpoint, token, parseNormalizedBackendEndpoint(endpoint).authority)
                val verified = preflightRelayBackend(probeHttp, backend)
                connectOptions.login.save(backend.endpoint.httpBaseUrl, backend.token)
                relayBackend.value = verified
            },
        )
    } else {
        null
    }

    val ticketMutex = Mutex()
    var ticketConsumed = false
    val localStore = injectedLocalStore ?: openClientLocalStore()

    var resolvedPort = 0
    fun ApplicationCall.effectivePort(): Int = resolvedPort.takeIf { it > 0 } ?: request.local.localPort

    val engine = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
        routing {
            connect?.installRoutes(this) { effectivePort() }
            route("$DesktopLocalStatePath/{localState...}") {
                handle {
                    val port = call.effectivePort()
                    call.desktopSecurityHeaders(port)
                    val mutating = call.request.local.method != HttpMethod.Get
                    val fetchSite = call.request.headers.getAll("Sec-Fetch-Site")
                    if (!call.acceptsLoopbackRequest(port, originRequired = mutating) ||
                        (fetchSite != null && fetchSite.singleOrNull() != "same-origin") ||
                        (call.request.headers[HttpHeaders.Origin] == null && fetchSite == null)
                    ) {
                        call.respondDesktopJson(HttpStatusCode.Forbidden, desktopErrorJson("Loopback request rejected."))
                        return@handle
                    }
                    val backend = relayBackend.value?.backend
                    if (backend == null || !call.hasValidDesktopSession(sessionSecret)) {
                        call.respondDesktopJson(HttpStatusCode.Unauthorized, desktopErrorJson("Desktop host session required."))
                        return@handle
                    }
                    call.serveDesktopLocalState(localStore, backend.endpoint.httpBaseUrl)
                }
            }
            installDesktopBusinessRoutes(
                businessHttp, ::newDesktopUpstreamHttpClient,
                secureResponse = { desktopSecurityHeaders(effectivePort()) },
            ) {
                val port = effectivePort()
                val post = request.local.method == HttpMethod.Post
                if (!acceptsLoopbackRequest(port, originRequired = post) ||
                    (!post && request.headers[HttpHeaders.Origin] == null &&
                        request.headers.getAll("Sec-Fetch-Site")?.singleOrNull() != "same-origin")
                ) {
                    respondDesktopJson(HttpStatusCode.Forbidden, desktopErrorJson("Loopback request rejected."))
                    null
                } else {
                    val backend = relayBackend.value
                    if (backend == null || !hasValidDesktopSession(sessionSecret)) {
                        respondDesktopJson(HttpStatusCode.Unauthorized, desktopErrorJson("Desktop host session required."))
                        null
                    } else {
                        DesktopBusinessUpstream(
                            backend.backend.endpoint.httpBaseUrl, backend.backend.token, backend.businessProtocol,
                        )
                    }
                }
            }

            val relayLaunch: RoutingHandler = launch@{
                val port = call.effectivePort()
                call.desktopSecurityHeaders(port)
                if (!call.acceptsLoopbackRequest(port, originRequired = false)) {
                    call.respondDesktopJson(
                        HttpStatusCode.Forbidden,
                        desktopErrorJson("Loopback request rejected."),
                    )
                    return@launch
                }
                val candidate = call.request.queryParameters.getAll("ticket")?.singleOrNull()
                val admitted = ticketMutex.withLock {
                    if (!ticketConsumed && relayBackend.value != null &&
                        candidate != null && constantTimeEquals(candidate, ticket) &&
                        (connect == null || connect.consumeHandoff(call, port))
                    ) {
                        ticketConsumed = true
                        true
                    } else {
                        false
                    }
                }
                if (!admitted) {
                    call.respondDesktopJson(
                        HttpStatusCode.Forbidden,
                        desktopErrorJson("Invalid or already used launch ticket."),
                    )
                    return@launch
                }
                connect?.expireCookie(call, port)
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
            if (connect == null) getDesktopLaunch(relayLaunchRoute, relayLaunch) else get(relayLaunchRoute, relayLaunch)

            get("/api/v1/auth/session") {
                val port = call.effectivePort()
                call.desktopSecurityHeaders(port)
                if (call.request.uri.substringBefore('?') != "/api/v1/auth/session") {
                    call.respondText("Not found.", status = HttpStatusCode.NotFound)
                    return@get
                }
                if (!call.acceptsLoopbackRequest(port, originRequired = false)) {
                    call.respondDesktopJson(
                        HttpStatusCode.Forbidden,
                        desktopErrorJson("Loopback request rejected."),
                    )
                    return@get
                }
                val backend = relayBackend.value?.backend
                if (backend == null || !call.hasValidDesktopSession(sessionSecret)) {
                    call.respondDesktopJson(
                        HttpStatusCode.Unauthorized,
                        desktopErrorJson("Desktop host session required."),
                    )
                    return@get
                }
                val upstreamResponse = try {
                    withContext(Dispatchers.Default) {
                        probeHttp.clientRequest(backend.sessionUrl) {
                            method = HttpMethod.Get
                            clientHeader(HttpHeaders.Authorization, "Bearer ${backend.token}")
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    call.respondDesktopJson(
                        HttpStatusCode.BadGateway,
                        desktopErrorJson("Cloud backend is temporarily unreachable."),
                    )
                    return@get
                }
                val statusCode = upstreamResponse.status.value
                val rejection = classifyHttpUpgradeStatus(statusCode)
                if (rejection != null) {
                    val sanitized = sanitizeUpstreamRejection(rejection)
                    call.respondDesktopJson(sanitized.status, desktopErrorJson(sanitized.message))
                    return@get
                }
                if (statusCode in 500..599) {
                    call.respondDesktopJson(
                        HttpStatusCode.ServiceUnavailable,
                        desktopErrorJson("Cloud backend is temporarily unavailable (HTTP $statusCode)."),
                    )
                    return@get
                }
                if (statusCode !in 200..299) {
                    call.respondDesktopJson(
                        HttpStatusCode.BadGateway,
                        desktopErrorJson("Cloud backend returned unexpected status (HTTP $statusCode)."),
                    )
                    return@get
                }
                val root = try {
                    parseUpstreamSessionObject(upstreamResponse.bodyAsText())
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    call.respondDesktopJson(
                        HttpStatusCode.BadGateway,
                        desktopErrorJson("Cloud backend returned an invalid session payload."),
                    )
                    return@get
                }
                val authenticated = (root["authenticated"] as? JsonPrimitive)
                    ?.takeUnless { it.isString }?.booleanOrNull == true
                if (!authenticated) {
                    call.respondDesktopJson(
                        HttpStatusCode.Unauthorized,
                        desktopErrorJson("Cloud backend rejected host authentication."),
                    )
                    return@get
                }
                call.respondDesktopJson(
                    HttpStatusCode.OK,
                    mergeHostManagedSessionJson(root, backend.label, backend.endpoint.httpBaseUrl),
                )
            }

            for (path in listOf("/api/v1/auth/login", "/api/v1/auth/logout")) {
                route(path) {
                    handle {
                        call.desktopSecurityHeaders(call.effectivePort())
                        call.respondDesktopJson(
                            HttpStatusCode.Forbidden,
                            desktopErrorJson("Authentication is managed by the Kodex desktop host."),
                        )
                    }
                }
            }

            route("/rpc/v1") {
                handle {
                    call.desktopSecurityHeaders(call.effectivePort())
                    call.respondDesktopJson(
                        HttpStatusCode.UpgradeRequired,
                        desktopErrorJson(
                            "Desktop frontend business protocol upgraded; /rpc/v1 is retired ($BackendBusinessProtocol).",
                        ),
                    )
                }
            }

            val serveAsset: RoutingHandler = asset@{
                val port = call.effectivePort()
                call.desktopSecurityHeaders(port, cacheControl = "no-cache")
                if (!call.acceptsLoopbackRequest(port, originRequired = false)) {
                    call.respondDesktopJson(HttpStatusCode.Forbidden, desktopErrorJson("Loopback request rejected."))
                    return@asset
                }
                val rawPath = call.request.uri.substringBefore('?')
                val assetPath = if (rawPath == "/") "index.html" else rawPath.removePrefix("/")
                if (!rawPath.startsWith('/') || !frontendAssetPath(assetPath) ||
                    assetPath.substringBefore('/').equals("api", ignoreCase = true)
                ) {
                    call.respondText("Not found.", status = HttpStatusCode.NotFound)
                    return@asset
                }
                val backend = relayBackend.value?.backend
                if (backend == null || !call.hasValidDesktopSession(sessionSecret)) {
                    call.respondDesktopJson(HttpStatusCode.Forbidden, desktopErrorJson("Desktop host session required."))
                    return@asset
                }
                staticProxy.serve(call, backend.endpoint.httpBaseUrl, assetPath)
            }
            get("/", serveAsset).install(HttpRequestLifecycle) { cancelCallOnClose = true }
            get("/{path...}", serveAsset).install(HttpRequestLifecycle) { cancelCallOnClose = true }
        }
    }

    var primary: Throwable? = null
    try {
        // With configured credentials, preflight before listening or opening the window.
        if (configuredBackend != null) relayBackend.value = preflightRelayBackend(probeHttp, configuredBackend)
        engine.startSuspend()
        val port = engine.engine.resolvedConnectors().single().port
        resolvedPort = port
        block("http://127.0.0.1:$port${connect?.launchPath ?: relayLaunchPath}")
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
            cleanup { connectJob?.cancelAndJoin() }
            cleanup { engine.stopSuspend() }
            cleanup { if (injectedLocalStore == null) localStore.close() }
            cleanup { staticProxy.closeAndJoin() }
            cleanup { businessHttp.close() }
            cleanup { staticHttp.close() }
            cleanup { probeHttp.close() }
        }
        if (primary != null && currentCoroutineContext().isActive) throw requireNotNull(primary)
    }
}

internal fun ApplicationCall.acceptsLoopbackRequest(port: Int, originRequired: Boolean): Boolean {
    val expectedHost = "127.0.0.1:$port"
    if (request.headers.getAll(HttpHeaders.Host)?.singleOrNull() != expectedHost) return false
    val origins = request.headers.getAll(HttpHeaders.Origin)
    if (origins == null && originRequired) return false
    if (origins != null && origins.singleOrNull() != "http://$expectedHost") return false
    return request.headers.getAll("Sec-Fetch-Site")?.let {
        it.size == 1 && it.single() in setOf("same-origin", "same-site", "none")
    } ?: true
}

private fun ApplicationCall.hasValidDesktopSession(sessionSecret: String): Boolean {
    val cookie = request.cookies[DesktopSessionCookieName] ?: return false
    return constantTimeEquals(cookie, sessionSecret)
}

private fun ApplicationCall.desktopSecurityHeaders(port: Int, cacheControl: String = "no-store") {
    response.header(HttpHeaders.CacheControl, cacheControl)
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
