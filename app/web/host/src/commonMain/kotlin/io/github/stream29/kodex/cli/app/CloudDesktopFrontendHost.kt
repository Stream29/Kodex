package io.github.stream29.kodex.cli.app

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
import io.ktor.client.request.prepareRequest
import io.ktor.client.statement.bodyAsChannel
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val DesktopSessionCookieName: String = "kodex_desktop_session"
private const val MaxSessionBodyBytes: Int = 65_536
internal val SecretHexPattern = Regex("[0-9a-f]{64}")
private val AssetSegmentPattern = Regex("[A-Za-z0-9_@.-]+")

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

private val SessionDiagnosticFields = listOf("error", "message", "detail", "details", "description", "cause", "requestId", "request_id")

private fun JsonObject.sessionDiagnostic(secrets: List<String>, rejected: Boolean): String =
    (if (rejected) this else JsonObject(filterKeys { it in SessionDiagnosticFields }))
        .redactDesktopCredentials(secrets).entries.mapNotNull { (key, value) ->
        val rendered = value.desktopDiagnosticText()
        rendered.takeIf(String::isNotBlank)?.let { "$key: $it" }
    }.joinToString("; ")

private class SessionProbe(
    val status: Int,
    val requestId: String?,
    val root: JsonObject?,
    val bodyDiagnostic: String,
) {
    val context: String get() = "HTTP $status" + (requestId?.let { ", requestId: $it" } ?: "")

    fun rejection(protocolVersion: String): String {
        val headline = when (classifyHttpUpgradeStatus(status)) {
            HttpUpgradeRejection.Unauthorized -> "Cloud backend rejected host authentication"
            HttpUpgradeRejection.Forbidden -> "Cloud backend refused host access"
            HttpUpgradeRejection.UpgradeRequired -> "Cloud backend protocol mismatch; expected $protocolVersion"
            null -> "Cloud backend rejected the session probe"
        }
        return "$headline ($context)" + if (bodyDiagnostic.isEmpty()) "." else ": $bodyDiagnostic"
    }
}

private val JsonObject.sessionAuthenticated: Boolean?
    get() = (get("authenticated") as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

private suspend fun probeRelayBackend(
    http: HttpClient,
    backend: RelayBackend,
    secrets: List<String> = listOf(backend.token),
): SessionProbe = withContext(Dispatchers.Default) {
    var observed: SessionProbe? = null
    try {
        http.prepareRequest(backend.sessionUrl) {
            method = HttpMethod.Get
            clientHeader(HttpHeaders.Authorization, "Bearer ${backend.token}")
        }.execute { response ->
            val status = response.status.value
            val id = response.headers.getAll(HttpHeaders.XRequestId)?.singleOrNull()
                ?.takeIf { it.isNotBlank() }?.redactDesktopCredentials(secrets)
            val contentType = response.headers[HttpHeaders.ContentType]?.substringBefore(';')?.trim()
            observed = SessionProbe(status, id, null, "")
            val success = status in 200..299
            val bytes = try {
                response.bodyAsChannel().readBounded(MaxSessionBodyBytes)
                    ?: error("Upstream session response exceeds $MaxSessionBodyBytes bytes.")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                return@execute SessionProbe(status, id, null, "Could not read response body: ${failure.desktopDiagnostic(secrets)}")
            }
            if (bytes.isEmpty() && !success) return@execute requireNotNull(observed)
            try {
                val text = bytes.decodeToString(throwOnInvalidSequence = true)
                if (!success && (contentType == null || contentType.equals("text/plain", ignoreCase = true)) &&
                    text.trimStart().firstOrNull() !in listOf('{', '[', '<')
                ) {
                    return@execute SessionProbe(status, id, null, text.redactDesktopCredentials(secrets))
                }
                val root = DesktopDiagnosticJson.parseToJsonElement(text) as? JsonObject
                    ?: error("Expected a JSON object for the upstream session response.")
                val diagnostic = root.sessionDiagnostic(secrets, rejected = !success || root.sessionAuthenticated == false)
                val bodyDiagnostic = if (success && root.sessionAuthenticated == null) {
                    "Expected a boolean 'authenticated' field in the session response." +
                        if (diagnostic.isEmpty()) "" else " $diagnostic"
                } else diagnostic
                SessionProbe(status, id, root, bodyDiagnostic)
            } catch (failure: Exception) {
                SessionProbe(status, id, null, "Could not decode session response: ${failure.desktopDiagnostic(secrets)}")
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        val detail = failure.desktopDiagnostic(secrets)
        val reply = observed ?: error("Session request to ${backend.sessionUrl.redactDesktopCredentials(secrets)} failed: $detail")
        SessionProbe(reply.status, reply.requestId, null, "Session exchange failed: $detail")
    }
}

private suspend fun preflightRelayBackend(http: HttpClient, backend: RelayBackend, protocolVersion: String) {
    val probe = probeRelayBackend(http, backend)
    classifyHttpUpgradeStatus(probe.status)?.let { rejection ->
        val message = probe.rejection(protocolVersion)
        if (rejection == HttpUpgradeRejection.Unauthorized) throw DesktopFrontendAuthenticationRequiredException(message)
        if (rejection == HttpUpgradeRejection.UpgradeRequired) throw BackendPreflightProtocolMismatch(message)
        throw IllegalStateException(message)
    }
    check(probe.status in 200..299) { probe.rejection(protocolVersion) }
    val root = checkNotNull(probe.root) { "Cloud backend preflight (${probe.context}): ${probe.bodyDiagnostic}" }
    if (root.sessionAuthenticated == false) {
        throw DesktopFrontendAuthenticationRequiredException(
            "Cloud backend rejected host authentication (${probe.context}). ${probe.bodyDiagnostic}".trimEnd(),
        )
    }
    check(root.sessionAuthenticated == true) { "Cloud backend preflight (${probe.context}): ${probe.bodyDiagnostic}" }
    val protocol = (root["business_protocol"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
    if (protocol != protocolVersion) {
        val observed = protocol?.redactDesktopCredentials(listOf(backend.token)) ?: "missing"
        throw BackendPreflightProtocolMismatch(
            "Cloud backend business protocol ($observed) is incompatible with this client ($protocolVersion) (${probe.context}).",
        )
    }
}

private fun mergeHostManagedSessionJson(
    root: JsonObject,
    fallbackLabel: String?,
    publicBackendUrl: String,
    secrets: List<String>,
): String = buildJsonObject {
    for (key in listOf("authenticated", "business_protocol", "backend_instance_id", "token_label")) {
        val value = root[key] as? JsonPrimitive ?: continue
        when {
            value.isString -> put(key, value.content.redactDesktopCredentials(secrets))
            key == "authenticated" || value == JsonNull -> put(key, value)
        }
    }
    val existingLabel = (root["token_label"] as? JsonPrimitive)?.takeIf { it.isString }?.content
    if (existingLabel.isNullOrBlank() && fallbackLabel != null) {
        put("token_label", fallbackLabel.redactDesktopCredentials(secrets))
    }
    put("hostManagedAuth", true)
    put("backend_url", publicBackendUrl)
}.toString()

public actual suspend fun <R> withCloudDesktopFrontendHost(
    protocolVersion: String,
    backendUrl: String,
    token: String,
    backendLabel: String,
    newSecret: () -> String,
    localStore: ClientLocalStore?,
    block: suspend CoroutineScope.(privateLaunchUrl: String) -> R,
): R = withDesktopRelay(protocolVersion, RelayBackend(backendUrl, token, backendLabel), null, newSecret, localStore, block)

public actual suspend fun <R> withCloudDesktopConnectHost(
    protocolVersion: String,
    defaultBackendUrl: String?,
    login: DesktopConnectLogin,
    newSecret: () -> String,
    block: suspend CoroutineScope.(privateLaunchUrl: String) -> R,
): R = withDesktopRelay(protocolVersion, null, DesktopConnectOptions(defaultBackendUrl, login), newSecret, null, block)

private suspend fun <R> withDesktopRelay(
    protocolVersion: String,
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
    val relayBackend = MutableStateFlow<RelayBackend?>(null)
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
        expectSuccess = false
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
                try {
                    preflightRelayBackend(probeHttp, backend, protocolVersion)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    throw IllegalStateException("Backend session preflight failed.", failure)
                }
                try {
                    connectOptions.login.save(backend.endpoint.httpBaseUrl, backend.token)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    throw IllegalStateException("Could not save desktop credentials.", failure)
                }
                relayBackend.value = backend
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
        installDesktopCliBlock { desktopSecurityHeaders(effectivePort()) }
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
                    val backend = relayBackend.value
                    if (backend == null || !call.hasValidDesktopSession(sessionSecret)) {
                        call.respondDesktopJson(HttpStatusCode.Unauthorized, desktopErrorJson("Desktop host session required."))
                        return@handle
                    }
                    call.serveDesktopLocalState(localStore, backend.endpoint.httpBaseUrl, listOf(sessionSecret, backend.token))
                }
            }
            installDesktopBusinessRoutes(
                protocolVersion, businessHttp, ::newDesktopUpstreamHttpClient,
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
                        DesktopBusinessUpstream(backend.endpoint.httpBaseUrl, backend.token, sessionSecret)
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
                val backend = relayBackend.value
                if (backend == null || !call.hasValidDesktopSession(sessionSecret)) {
                    call.respondDesktopJson(
                        HttpStatusCode.Unauthorized,
                        desktopErrorJson("Desktop host session required."),
                    )
                    return@get
                }
                val secrets = listOf(backend.token, sessionSecret, ticket)
                val probe = try {
                    probeRelayBackend(probeHttp, backend, secrets)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    call.respondDesktopJson(
                        HttpStatusCode.BadGateway,
                        desktopErrorJson(failure.desktopDiagnostic(secrets)),
                    )
                    return@get
                }
                probe.requestId?.takeIf { it.all { ch -> ch in '!'..'~' } && '<' !in it }?.let {
                    call.response.header(HttpHeaders.XRequestId, it)
                }
                val statusCode = probe.status
                val rejection = classifyHttpUpgradeStatus(statusCode)
                if (statusCode !in 200..299) {
                    val status = when {
                        rejection != null -> HttpStatusCode.fromValue(statusCode)
                        statusCode in 500..599 -> HttpStatusCode.ServiceUnavailable
                        else -> HttpStatusCode.BadGateway
                    }
                    call.respondDesktopJson(
                        status,
                        desktopErrorJson(probe.rejection(protocolVersion)),
                    )
                    return@get
                }
                val root = probe.root
                if (root == null || root.sessionAuthenticated == null) {
                    call.respondDesktopJson(
                        HttpStatusCode.BadGateway,
                        desktopErrorJson("Cloud backend session probe (${probe.context}): ${probe.bodyDiagnostic}"),
                    )
                    return@get
                }
                if (root.sessionAuthenticated == false) {
                    call.respondDesktopJson(
                        HttpStatusCode.Unauthorized,
                        desktopErrorJson("Cloud backend rejected host authentication (${probe.context}). ${probe.bodyDiagnostic}".trimEnd()),
                    )
                    return@get
                }
                call.respondDesktopJson(
                    HttpStatusCode.OK,
                    mergeHostManagedSessionJson(root, backend.label, backend.endpoint.httpBaseUrl, secrets),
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
                            "Desktop frontend business protocol upgraded; /rpc/v1 is retired ($protocolVersion).",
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
                val backend = relayBackend.value
                if (backend == null || !call.hasValidDesktopSession(sessionSecret)) {
                    call.respondDesktopJson(HttpStatusCode.Forbidden, desktopErrorJson("Desktop host session required."))
                    return@asset
                }
                staticProxy.serve(call, backend.endpoint.httpBaseUrl, assetPath, listOf(backend.token, sessionSecret, ticket))
            }
            get("/", serveAsset).install(HttpRequestLifecycle) { cancelCallOnClose = true }
            get("/{path...}", serveAsset).install(HttpRequestLifecycle) { cancelCallOnClose = true }
        }
    }

    var primary: Throwable? = null
    try {
        // With configured credentials, preflight before listening or opening the window.
        if (configuredBackend != null) {
            preflightRelayBackend(probeHttp, configuredBackend, protocolVersion)
            relayBackend.value = configuredBackend
        }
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
            "worker-src 'self' blob:; frame-src 'self' data: blob:; object-src 'none'; " +
            "base-uri 'none'; frame-ancestors 'none'; form-action 'none'",
    )
}

private suspend fun ApplicationCall.respondDesktopJson(status: HttpStatusCode, body: String) {
    respondText(text = body, contentType = ContentType.Application.Json, status = status)
}
