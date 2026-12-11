package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.env.protocol.parseNormalizedBackendEndpoint
import io.github.stream29.kodex.env.protocol.validateRemoteBackendUrl
import io.github.stream29.kodex.utils.externalurl.OpenExternalUrlResult
import io.github.stream29.kodex.utils.externalurl.openExternalUrl
import io.ktor.http.ContentType
import io.ktor.http.Cookie
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal const val DesktopConnectPath = "/_kodex/connect"
internal const val DesktopConnectRelayPath = "$DesktopConnectPath/relay"
private const val CsrfHeader = "X-Kodex-Connect-CSRF"
private const val MaxConnectBodyBytes = 24 * 1024L
private val PublicUserCode = Regex("[A-Z2-9]{4}-[A-Z2-9]{4}")

internal class DesktopConnectOptions(val defaultBackendUrl: String?, val login: DesktopConnectLogin)

private sealed interface ConnectState {
    data object Idle : ConnectState
    data object SigningIn : ConnectState
    class Approval(val code: String, val uri: String, val browserFailure: String? = null) : ConnectState
    class Failed(val message: String) : ConnectState
    data object Ready : ConnectState
    data object Finished : ConnectState
}

internal class DesktopConnect(
    private val options: DesktopConnectOptions,
    private val scope: CoroutineScope,
    ticket: String,
    private val cookieSecret: String,
    private val csrfSecret: String,
    private val relayLaunchPath: String,
    private val activateRelay: suspend (backendUrl: String, token: String) -> Unit,
) {
    val launchPath = "$DesktopConnectLaunchRoute?ticket=$ticket"
    private val launchTicket = MutableStateFlow<String?>(ticket)
    private val state = MutableStateFlow<ConnectState>(ConnectState.Idle)

    fun installRoutes(route: Route, port: ApplicationCall.() -> Int) = with(route) {
        getDesktopLaunch(DesktopConnectLaunchRoute) {
            call.connectSecurityHeaders()
            val actualPort = call.port()
            val candidate = call.request.queryParameters.getAll("ticket")?.singleOrNull()
            val pending = launchTicket.value
            if (!call.acceptsConnectRequest(actualPort) || candidate == null || pending == null ||
                !constantTimeEquals(candidate, pending) || !launchTicket.compareAndSet(pending, null)
            ) {
                call.respondText("Invalid or already used sign-in launch ticket.", status = HttpStatusCode.Forbidden)
                return@getDesktopLaunch
            }
            call.setCookie(actualPort, cookieSecret)
            call.respondRedirect(DesktopConnectPath)
        }
        get(DesktopConnectPath) {
            if (!call.authorize(call.port())) return@get
            val backend = options.defaultBackendUrl?.let {
                try {
                    validatedConnectBackend(it)
                } catch (failure: IllegalArgumentException) {
                    logDesktopDiagnostic("Could not prefill Desktop backend URL: ${failure.desktopDiagnostic()}")
                    null
                }
            }
            call.respondText(desktopConnectPage(backend.orEmpty(), csrfSecret), ContentType.Text.Html)
        }
        get("$DesktopConnectPath/script.js") {
            if (!call.authorize(call.port())) return@get
            call.respondText(DesktopConnectScript, ContentType.Application.JavaScript)
        }
        post("$DesktopConnectPath/status") {
            if (!call.authorize(call.port(), post = true)) return@post
            val status = buildJsonObject {
                when (val current = state.value) {
                    ConnectState.Idle -> put("phase", "idle")
                    ConnectState.SigningIn -> put("phase", "working")
                    is ConnectState.Approval -> {
                        put("phase", "approval")
                        put("userCode", current.code)
                        put("verificationUri", current.uri)
                        current.browserFailure?.let { put("message", it) }
                    }
                    is ConnectState.Failed -> {
                        put("phase", "failed")
                        put("message", current.message)
                    }
                    ConnectState.Ready -> {
                        put("phase", "ready")
                        put("launchPath", relayLaunchPath)
                    }
                    ConnectState.Finished -> put("phase", "finished")
                }
            }
            call.respondText(status.toString(), ContentType.Application.Json)
        }
        post("$DesktopConnectPath/start") {
            if (!call.authorize(call.port(), post = true)) return@post
            val input: JsonObject
            val url: String
            val method: String
            try {
                input = call.readConnectInput()
                url = validatedConnectBackend(requireNotNull(input.string("backendUrl")) { "Missing backendUrl string." })
                method = requireNotNull(input.string("method")) { "Missing sign-in method string." }
                require(method == "password" || method == "approval") { "Expected password or approval sign-in method." }
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                call.respondText(
                    "Could not read sign-in request. ${failure.desktopDiagnostic()}",
                    status = HttpStatusCode.BadRequest,
                )
                return@post
            }
            val username = if (method == "password") input.string("username")?.trim() else null
            val password = if (method == "password") input.string("password") else null
            if (method == "password" && (username.isNullOrEmpty() || username.length > 128 ||
                    username.any(Char::isISOControl) || password.isNullOrEmpty() || password.length > 1024)
            ) {
                call.respondText("Enter the administrator username and password.", status = HttpStatusCode.BadRequest)
                return@post
            }
            val current = state.value
            if ((current != ConnectState.Idle && current !is ConnectState.Failed) ||
                !state.compareAndSet(current, ConnectState.SigningIn)
            ) {
                call.respondText("Sign-in is already in progress.", status = HttpStatusCode.Conflict)
                return@post
            }
            scope.launch { signIn(url, username, password) }
            call.respondText("Signing in.", status = HttpStatusCode.Accepted)
        }
    }

    private suspend fun signIn(url: String, username: String?, password: String?) {
        val token = try {
            withTimeoutOrNull(6.minutes) {
                if (username != null && password != null) {
                    options.login.withPassword(url, username, password)
                } else {
                    awaitApproval(url)
                }
            } ?: error("Sign-in timed out.")
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
            state.value = ConnectState.Failed(
                "${if (username != null) "Password sign-in" else "Browser approval"} failed at $url. " +
                    failure.desktopDiagnostic(listOfNotNull(password, cookieSecret, csrfSecret)),
            )
            return
        }
        state.value = ConnectState.SigningIn
        try {
            currentCoroutineContext().ensureActive()
            activateRelay(url, token)
            state.value = ConnectState.Ready
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
            state.value = ConnectState.Failed(
                "Could not verify the backend session or save the credentials at $url. " +
                    failure.desktopDiagnostic(listOfNotNull(token, password, cookieSecret, csrfSecret)),
            )
        }
    }

    private suspend fun awaitApproval(backendUrl: String): String {
        val approval = options.login.requestApproval(backendUrl)
        require(PublicUserCode.matches(approval.userCode)) { "Invalid device approval code." }
        // Never render or open a URL supplied by the backend without binding its origin, path and
        // only query value to the explicit target. The poll capability lives only in awaitToken.
        val uri = "$backendUrl/auth/device?user_code=${approval.userCode}"
        require(approval.verificationUri == uri) { "Invalid device approval destination." }
        state.value = ConnectState.Approval(approval.userCode, uri)
        // A failed system launcher does not end the attempt: the operator can copy the public URL.
        try {
            withTimeout(8.seconds) {
                val open = options.login.openApprovalBrowser
                if (open != null) open(uri) else when (val result = openExternalUrl(uri)) {
                    OpenExternalUrlResult.Started -> Unit
                    is OpenExternalUrlResult.Failed -> error(result.message)
                }
            }
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            state.value = ConnectState.Approval(
                approval.userCode, uri,
                "Could not open the approval browser. ${failure.desktopDiagnostic(listOf(cookieSecret, csrfSecret))}",
            )
        }
        return approval.awaitToken()
    }

    fun consumeHandoff(call: ApplicationCall, port: Int): Boolean =
        call.acceptsConnectRequest(port) && call.hasConnectCookie(port) &&
            state.compareAndSet(ConnectState.Ready, ConnectState.Finished)

    fun expireCookie(call: ApplicationCall, port: Int) = call.setCookie(port, "", maxAge = 0)

    private fun cookieName(port: Int) = "kodex_desktop_connect_$port"

    private fun ApplicationCall.setCookie(port: Int, value: String, maxAge: Int? = null) {
        response.cookies.append(
            Cookie(cookieName(port), value, maxAge = maxAge, path = DesktopConnectPath, httpOnly = true,
                extensions = mapOf("SameSite" to "Strict")),
        )
    }

    private fun ApplicationCall.hasConnectCookie(port: Int): Boolean =
        launchTicket.value == null && request.cookies[cookieName(port)]?.let { constantTimeEquals(it, cookieSecret) } == true

    private suspend fun ApplicationCall.authorize(port: Int, post: Boolean = false): Boolean {
        connectSecurityHeaders()
        if (acceptsConnectRequest(port, originRequired = post) && hasConnectCookie(port) &&
            state.value != ConnectState.Finished &&
            (!post || request.headers.getAll(CsrfHeader)?.singleOrNull()?.let { constantTimeEquals(it, csrfSecret) } == true)
        ) {
            return true
        }
        respondText("Sign-in request rejected.", status = HttpStatusCode.Forbidden)
        return false
    }
}

private fun ApplicationCall.acceptsConnectRequest(port: Int, originRequired: Boolean = false): Boolean {
    if (!acceptsLoopbackRequest(port, originRequired)) return false
    val fetchSites = request.headers.getAll("Sec-Fetch-Site") ?: return true
    return fetchSites.singleOrNull() in listOf("same-origin", "none")
}

private fun ApplicationCall.connectSecurityHeaders() {
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Referrer-Policy", "no-referrer")
    response.header("X-Frame-Options", "DENY")
    response.header("Cross-Origin-Resource-Policy", "same-origin")
    response.header(
        "Content-Security-Policy",
        "default-src 'none'; script-src 'self'; style-src 'unsafe-inline'; connect-src 'self'; " +
            "base-uri 'none'; frame-ancestors 'none'; form-action 'none'",
    )
}

private suspend fun ApplicationCall.readConnectInput(): JsonObject {
    require(request.contentType().withoutParameters() == ContentType.Application.Json) { "Expected application/json." }
    return withTimeout(5.seconds) {
        val bytes = receiveChannel().readBuffer(MaxConnectBodyBytes + 1).readByteArray()
        require(bytes.size <= MaxConnectBodyBytes) { "Sign-in request exceeds $MaxConnectBodyBytes bytes." }
        DesktopDiagnosticJson.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
            ?: error("Sign-in request must be a JSON object.")
    }
}

private fun JsonObject.string(name: String): String? =
    (get(name) as? JsonPrimitive)?.takeIf { it.isString }?.content

private fun validatedConnectBackend(input: String): String {
    val raw = input.trim()
    require(raw.length in 1..2048) { "Backend URL must contain 1–2048 characters." }
    require(raw.startsWith("http://", ignoreCase = true) || raw.startsWith("https://", ignoreCase = true)) {
        "Backend URL must use HTTPS (HTTP is allowed only on loopback)."
    }
    val endpoint = parseNormalizedBackendEndpoint(raw, stripAgentConnectSuffix = true)
    validateRemoteBackendUrl(endpoint.httpBaseUrl, allowInsecureLoopback = true)
    return endpoint.httpBaseUrl
}
