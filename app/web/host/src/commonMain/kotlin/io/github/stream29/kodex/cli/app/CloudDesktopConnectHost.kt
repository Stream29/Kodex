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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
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
import kotlin.uuid.Uuid

internal const val DesktopConnectPath = "/_kodex/connect"
internal const val DesktopConnectRelayPath = "$DesktopConnectPath/relay"
private const val CsrfHeader = "X-Kodex-Connect-CSRF"
private const val MaxConnectBodyBytes = 24 * 1024L
private val PublicUserCode = Regex("[A-Z2-9]{4}-[A-Z2-9]{4}")

internal class DesktopConnectOptions(val defaultBackendUrl: String?, val login: DesktopConnectLogin)

private sealed interface ConnectState {
    data object Idle : ConnectState
    class Pending(val id: String, val job: Job, val approval: ConnectApproval? = null) : ConnectState
    class Activating(val id: String) : ConnectState
    class Cancelling(val id: String) : ConnectState
    class Failed(val message: String) : ConnectState
    data object Ready : ConnectState
    data object Finished : ConnectState
    class Cancelled(val id: String) : ConnectState
}

private class ConnectApproval(val code: String, val uri: String, val browserFailure: String? = null)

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
                val current = state.value
                when (current) {
                    ConnectState.Idle -> put("phase", "idle")
                    is ConnectState.Activating -> {
                        put("phase", "working")
                        put("attemptId", current.id)
                    }
                    is ConnectState.Cancelling -> {
                        put("phase", "cancelling")
                        put("attemptId", current.id)
                    }
                    is ConnectState.Pending -> {
                        val approval = current.approval
                        put("phase", if (approval == null) "working" else "approval")
                        put("attemptId", current.id)
                        if (approval != null) {
                            put("userCode", approval.code)
                            put("verificationUri", approval.uri)
                            approval.browserFailure?.let { put("message", it) }
                        }
                        put("cancellable", true)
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
                    is ConnectState.Cancelled -> put("phase", "cancelled")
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
            if (current != ConnectState.Idle && current !is ConnectState.Failed && current !is ConnectState.Cancelled) {
                call.respondText("Sign-in is already in progress.", status = HttpStatusCode.Conflict)
                return@post
            }
            val id = Uuid.random().toString()
            val job = scope.launch(start = CoroutineStart.LAZY) { signIn(id, url, username, password) }
            if (!state.compareAndSet(current, ConnectState.Pending(id, job))) {
                job.cancel()
                call.respondText("Sign-in state changed before a new attempt could start.", status = HttpStatusCode.Conflict)
                return@post
            }
            job.start()
            call.respondText(
                buildJsonObject { put("attemptId", id) }.toString(),
                ContentType.Application.Json,
                HttpStatusCode.Accepted,
            )
        }
        post("$DesktopConnectPath/cancel") {
            if (!call.authorize(call.port(), post = true)) return@post
            val id = try {
                requireNotNull(call.readConnectInput().string("attemptId")) { "Missing sign-in attempt ID." }
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                call.respondText(
                    "Could not read cancellation request. ${failure.desktopDiagnostic()}",
                    status = HttpStatusCode.BadRequest,
                )
                return@post
            }
            val cancelling = ConnectState.Cancelling(id)
            val current = state.value
            if (current is ConnectState.Cancelling && current.id == id) {
                call.respondText("Canceling sign-in.", status = HttpStatusCode.Accepted)
                return@post
            }
            if (current is ConnectState.Cancelled && current.id == id) {
                call.respondText("Sign-in was already canceled.", status = HttpStatusCode.OK)
                return@post
            }
            val pending = updatePending(id) { cancelling }
            if (pending == null) {
                call.respondText("Sign-in state changed before cancellation.", status = HttpStatusCode.Conflict)
                return@post
            }
            pending.job.cancel()
            // Finish cleanup even if the browser loses the cancellation receipt.
            scope.launch {
                pending.job.join()
                state.compareAndSet(cancelling, ConnectState.Cancelled(id))
            }
            call.respondText("Canceling sign-in.", status = HttpStatusCode.Accepted)
        }
    }

    private fun updatePending(id: String, next: (ConnectState.Pending) -> ConnectState): ConnectState.Pending? {
        while (true) {
            val current = state.value as? ConnectState.Pending ?: return null
            if (current.id != id) return null
            if (state.compareAndSet(current, next(current))) return current
        }
    }

    private suspend fun signIn(id: String, url: String, username: String?, password: String?) {
        val token = try {
            withTimeoutOrNull(6.minutes) {
                if (username != null && password != null) {
                    options.login.withPassword(url, username, password)
                } else {
                    awaitApproval(id, url)
                }
            } ?: error("Sign-in timed out.")
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
            val message = "${if (username != null) "Password sign-in" else "Browser approval"} failed at $url. " +
                failure.desktopDiagnostic(listOfNotNull(password, cookieSecret, csrfSecret))
            updatePending(id) { ConnectState.Failed(message) }
            return
        }
        // Activation can persist credentials. Once admitted, only the host lifetime can cancel it.
        val activating = ConnectState.Activating(id)
        if (updatePending(id) { activating } == null) return
        try {
            currentCoroutineContext().ensureActive()
            activateRelay(url, token)
            currentCoroutineContext().ensureActive()
            state.compareAndSet(activating, ConnectState.Ready)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            if (failure is CancellationException && failure !is TimeoutCancellationException) throw failure
            state.compareAndSet(activating, ConnectState.Failed(
                "Could not verify the backend session or save the credentials at $url. " +
                    failure.desktopDiagnostic(listOfNotNull(token, password, cookieSecret, csrfSecret)),
            ))
        }
    }

    private suspend fun awaitApproval(id: String, backendUrl: String): String {
        val approval = options.login.requestApproval(backendUrl)
        require(PublicUserCode.matches(approval.userCode)) { "Invalid device approval code." }
        // Never render or open a URL supplied by the backend without binding its origin, path and
        // only query value to the explicit target. The poll capability lives only in awaitToken.
        val uri = "$backendUrl/auth/device?user_code=${approval.userCode}"
        require(approval.verificationUri == uri) { "Invalid device approval destination." }
        if (updatePending(id) { ConnectState.Pending(it.id, it.job, ConnectApproval(approval.userCode, uri)) } == null) {
            throw CancellationException("Sign-in attempt was cancelled.")
        }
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
            val warning = ConnectApproval(
                approval.userCode, uri,
                "Could not open the approval browser. ${failure.desktopDiagnostic(listOf(cookieSecret, csrfSecret))}",
            )
            updatePending(id) { ConnectState.Pending(it.id, it.job, warning) }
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
