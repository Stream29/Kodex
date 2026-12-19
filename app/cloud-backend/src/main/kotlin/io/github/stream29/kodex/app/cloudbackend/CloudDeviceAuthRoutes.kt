package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.app.backend.persistence.credentialOperation

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.auth.DeviceAuthPoll
import io.github.stream29.kodex.auth.EffectiveRequestOrigin
import io.github.stream29.kodex.auth.canonicalDeviceUserCode
import io.github.stream29.kodex.auth.decide
import io.github.stream29.kodex.auth.pendingTarget
import io.github.stream29.kodex.auth.poll
import io.github.stream29.kodex.auth.start
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.IssuedDeviceToken
import io.github.stream29.kodex.env.protocol.TokenRole
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.receive
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private const val DeviceApprovalPath = "/auth/device"

@Serializable
private class StartDeviceAuthRequest(
    val role: String,
    val label: String,
    @SerialName("environment_id") val environmentId: String? = null,
)

@Serializable
internal class StartDeviceAuthResponse(
    @SerialName("device_code") val deviceCode: String,
    @SerialName("user_code") val userCode: String,
    @SerialName("verification_uri") val verificationUri: String,
    @SerialName("interval_seconds") val intervalSeconds: Int,
)

@Serializable
private class PollDeviceAuthRequest(@SerialName("device_code") val deviceCode: String)

/** Install under `/api/v1` with the backend's WireJson negotiation and API body limit. */
internal fun Route.installCloudDeviceAuthApi(
    config: CloudBackendServerConfig,
    proxies: TrustedProxyAllowlist,
    database: PostgresDatabase,
    tokenStore: PostgresAuthTokenStore,
    registry: AgentCliCredentialRegistry,
    deviceAuth: AuthService,
) {
    post("$DeviceApprovalPath/start") {
        val origin = resolveEffectiveOrigin(call, config, proxies)
        if (!call.allowAuthFacadeRequest(database, tokenStore, registry, origin)) return@post
        val request = call.receive<StartDeviceAuthRequest>()
        val target = DeviceTokenTarget.parse(request.role, request.label, request.environmentId)
        if (target == null) {
            call.respondNoStore(
                HttpStatusCode.BadRequest,
                CloudErrorResponse("Use a device label and role frontend, or role agent with environment_id."),
            )
            return@post
        }
        val started = credentialOperation("Starting device authorization") {
            deviceAuth.start(target, clientIpRateLimitKey(call, proxies))
        }
        if (started == null) {
            call.respondNoStore(HttpStatusCode.TooManyRequests, CloudErrorResponse("Too many active device requests."))
            return@post
        }
        val verificationUri = "${origin.effectivePublicBaseUrl.trimEnd('/')}$DeviceApprovalPath?user_code=${started.userCode}"
        call.respondNoStore(
            HttpStatusCode.OK,
            StartDeviceAuthResponse(started.deviceCode, started.userCode, verificationUri, started.intervalSeconds),
        )
    }

    // HTTP 400 with pending/expired/denied; HTTP 429 with slow_down and Retry-After (seconds).
    // Successful HTTP 200 returns IssuedDeviceToken once; replay and unknown codes return expired.
    post("$DeviceApprovalPath/poll") {
        val origin = resolveEffectiveOrigin(call, config, proxies)
        if (!call.allowAuthFacadeRequest(database, tokenStore, registry, origin)) return@post
        val request = call.receive<PollDeviceAuthRequest>()
        when (val result = credentialOperation("Polling device authorization") { deviceAuth.poll(request.deviceCode) }) {
            DeviceAuthPoll.Pending -> call.respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse("pending"))
            DeviceAuthPoll.Expired -> call.respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse("expired"))
            DeviceAuthPoll.Denied -> call.respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse("denied"))
            is DeviceAuthPoll.SlowDown -> {
                call.response.header(HttpHeaders.RetryAfter, result.retryAfterSeconds.toString())
                call.respondNoStore(HttpStatusCode.TooManyRequests, CloudErrorResponse("slow_down"))
            }
            is DeviceAuthPoll.Claimed -> call.respondNoStore(HttpStatusCode.OK, result.issued)
        }
    }
}

/** Install at the routing root, outside `/api/v1`. */
internal fun Route.installCloudDeviceApproval(
    config: CloudBackendServerConfig,
    proxies: TrustedProxyAllowlist,
    database: PostgresDatabase,
    tokenStore: PostgresAuthTokenStore,
    registry: AgentCliCredentialRegistry,
    deviceAuth: AuthService,
) {
    route(DeviceApprovalPath) {
        install(RequestBodyLimit) { bodyLimit { 2048L } }
        get {
            call.setDeviceApprovalHeaders()
            val origin = resolveEffectiveOrigin(call, config, proxies)
            if (!call.allowAuthFacadeRequest(database, tokenStore, registry, origin)) return@get
            val basePath = origin.deviceApprovalBasePath()
            val codes = call.request.queryParameters.getAll("user_code")
            if (codes == null) {
                call.respondDeviceApprovalPage(
                    HttpStatusCode.OK,
                    """
                    <form method="get" action="${escapeDeviceApprovalHtml("$basePath$DeviceApprovalPath")}">
                      <label>Enter the code shown on your Kodex client ${deviceUserCodeInput("user_code")}</label>
                      <button type="submit">Continue</button>
                    </form>
                    """.trimIndent(),
                )
                return@get
            }
            val code = codes.singleOrNull()?.let(::canonicalDeviceUserCode)
            if (code == null) {
                call.respondDeviceApprovalPage(HttpStatusCode.BadRequest, "<p>Invalid device code.</p>")
                return@get
            }
            // The facade has already verified any explicit authorization header and its exact role.
            // With no explicit bearer, look for the browser session; never expose details before login.
            if (call.request.headers[HttpHeaders.Authorization] == null) {
                val browser = call.resolveOptionalSessionPrincipal(database, tokenStore, registry)
                if (browser == null) {
                    call.respondRedirect("$basePath/?device=$code")
                    return@get
                }
                if (browser.role != TokenRole.FrontendClient) {
                    call.respondNoStore(HttpStatusCode.Forbidden, CloudErrorResponse("Only the frontend operator may use this endpoint."))
                    return@get
                }
            }
            val target = credentialOperation("Reading device authorization") { deviceAuth.pendingTarget(code) }
            if (target == null) {
                call.respondDeviceApprovalPage(HttpStatusCode.Gone, "<p>This request is no longer pending.</p>")
                return@get
            }
            val role = if (target.role == TokenRole.FrontendClient) "frontend" else "agent"
            val environment = target.environmentId?.value?.let(::escapeDeviceApprovalHtml) ?: "None"
            call.respondDeviceApprovalPage(
                HttpStatusCode.OK,
                """
                <dl>
                  <dt>Device label</dt><dd><bdi>${escapeDeviceApprovalHtml(target.label)}</bdi></dd>
                  <dt>Role</dt><dd>$role</dd>
                  <dt>Environment ID</dt><dd><bdi>$environment</bdi></dd>
                </dl>
                <p>Approve only a request you started on your own Kodex client. Do not use a code someone sent you.</p>
                <form method="post" action="${escapeDeviceApprovalHtml("$basePath$DeviceApprovalPath")}">
                  <input type="hidden" name="user_code" value="$code">
                  <label>Enter the code shown on your Kodex client ${deviceUserCodeInput("confirmation_code")}</label>
                  <button type="submit" name="decision" value="approve">Approve</button>
                  <button type="submit" name="decision" value="deny">Deny</button>
                </form>
                """.trimIndent(),
            )
        }

        post {
            call.setDeviceApprovalHeaders()
            val origin = resolveEffectiveOrigin(call, config, proxies)
            if (!call.allowAuthFacadeRequest(database, tokenStore, registry, origin, requireOrigin = true, requireOperator = true)) {
                return@post
            }
            val form = call.receiveParameters()
            val code = form.getAll("user_code")?.singleOrNull()?.let(::canonicalDeviceUserCode)
            val confirmation = form.getAll("confirmation_code")?.singleOrNull()?.let(::canonicalDeviceUserCode)
            val approved = when (form.getAll("decision")?.singleOrNull()) {
                "approve" -> true
                "deny" -> false
                else -> null
            }
            if (code == null || confirmation != code || approved == null) {
                call.respondDeviceApprovalPage(HttpStatusCode.BadRequest, "<p>Enter the matching code shown on your Kodex client.</p>")
            } else if (!credentialOperation("Deciding device authorization") { deviceAuth.decide(code, approved) }) {
                call.respondDeviceApprovalPage(HttpStatusCode.Gone, "<p>This request is no longer pending.</p>")
            } else {
                val result = if (approved) "Device approved." else "Device denied."
                call.respondDeviceApprovalPage(HttpStatusCode.OK, "<p>$result You can close this page and return to Kodex.</p>")
            }
        }
    }
}

private fun EffectiveRequestOrigin.deviceApprovalBasePath(): String =
    effectivePublicBaseUrl.removePrefix(origin).trimEnd('/').takeUnless { it.startsWith("//") }.orEmpty()

private fun ApplicationCall.setDeviceApprovalHeaders() {
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header("Content-Security-Policy", "default-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'")
    // Keep the code out of the Referer without causing a navigation POST to send Origin: null.
    response.header("Referrer-Policy", "strict-origin")
}

private fun deviceUserCodeInput(name: String): String =
    """<input name="$name" required maxlength="32" dir="ltr" autocapitalize="characters" autocomplete="off" spellcheck="false">"""

private suspend fun ApplicationCall.respondDeviceApprovalPage(status: HttpStatusCode, body: String) {
    respondText(
        """
        <!doctype html>
        <html lang="en">
        <head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>Kodex device authorization</title></head>
        <body><main><h1>Kodex device authorization</h1>
        $body
        </main></body>
        </html>
        """.trimIndent(),
        ContentType.Text.Html,
        status,
    )
}

private fun escapeDeviceApprovalHtml(text: String): String = buildString {
    for (char in text) {
        append(
            when (char) {
                '&' -> "&amp;"
                '<' -> "&lt;"
                '>' -> "&gt;"
                '"' -> "&quot;"
                '\'' -> "&#39;"
                else -> char.toString()
            },
        )
    }
}
