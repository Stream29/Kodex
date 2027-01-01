package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.app.backend.persistence.credentialOperation
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.auth.DeviceRegistration
import io.github.stream29.kodex.auth.approvedOwner
import io.github.stream29.kodex.auth.canonicalDeviceUserCode
import io.github.stream29.kodex.auth.decide
import io.github.stream29.kodex.auth.pendingTarget
import io.github.stream29.kodex.auth.poll
import io.github.stream29.kodex.auth.start
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessRejected
import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.backend.http.requireClaimedToken
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.rpc.contract.http.AuthRoutes
import io.github.stream29.kodex.rpc.models.StartDeviceAuthResponse
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.install
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.util.escapeHTML

private const val DeviceApprovalPath = "/auth/device"

internal fun CloudAuthFacade.installCloudDeviceAuthApi() {
    endpoint(AuthRoutes.startDeviceAuth) { input ->
        val target = DeviceTokenTarget.parse(input.role, input.label, input.environmentId)
            ?: rejectBusiness(BusinessErrorCode.INVALID_ACCESS_TARGET)
        val platform = input.osPlatform
        val hostname = input.hostname
        val registration = when {
            target.role == TokenRole.FrontendClient && input.scope == ResourceScope.Tenant ->
                rejectBusiness(BusinessErrorCode.INVALID_ACCESS_TARGET)
            platform == null && hostname == null -> null
            target.role == TokenRole.EnvironmentAgent && platform != null && !hostname.isNullOrBlank() && '\u0000' !in hostname ->
                DeviceRegistration(platform, hostname)
            else -> rejectBusiness(BusinessErrorCode.INVALID_ACCESS_TARGET)
        }
        val started = credentialOperation("Starting device authorization") { auth.start(target, ip, registration) }
            ?: rejectBusiness(BusinessErrorCode.BUSY)
        val hint = if (input.scope == ResourceScope.Tenant) "&scope=tenant" else ""
        val uri = "${origin.effectivePublicBaseUrl.trimEnd('/')}$DeviceApprovalPath?user_code=${started.userCode}$hint"
        StartDeviceAuthResponse(started.deviceCode, started.userCode, uri, started.intervalSeconds)
    }
    endpoint(AuthRoutes.pollDeviceAuth) { input ->
        credentialOperation("Polling device authorization") { auth.poll(input.deviceCode) }.requireClaimedToken()
    }
    endpoint(AuthRoutes.pendingDeviceAuth) { input ->
        canonicalDeviceUserCode(input.userCode)?.let { auth.pendingTarget(it) }
    }
    endpoint(AuthRoutes.decideDeviceAuth) { input ->
        val code = canonicalDeviceUserCode(input.userCode) ?: rejectBusiness(BusinessErrorCode.INVALID_ACCESS_TARGET)
        auth.decidePending(user, code, input.approved, input.scope)
    }
}

private suspend fun AuthService.decidePending(
    user: UserContext, code: String, approved: Boolean, scope: ResourceScope?,
): Boolean {
    if (approved && scope == ResourceScope.Tenant) {
        val target = pendingTarget(code) ?: return false
        if (target.approvedOwner(user, scope) == null) rejectBusiness(BusinessErrorCode.FORBIDDEN_SCOPE)
    }
    // The store rechecks the target and current role under lock, both here and at claim time.
    return decide(user, code, approved, scope)
}

internal fun Route.installCloudDeviceApproval(facade: CloudAuthFacade) {
    suspend fun RoutingCall.approval(post: Boolean, action: suspend CloudAuthFacade.Request.() -> Unit) {
        response.header(HttpHeaders.CacheControl, "no-store")
        response.header("Content-Security-Policy", "default-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors 'none'")
        response.header("Referrer-Policy", "strict-origin")
        try {
            translateAuthRejection { facade.request(this, requireOrigin = post, resolveSession = true).action() }
        } catch (_: StorageHandoff) {
            respondDeviceApprovalPage(HttpStatusCode.UpgradeRequired, "<p>Upgrade required.</p>")
        } catch (failure: BusinessRejected) {
            respondDeviceApprovalPage(HttpStatusCode.fromValue(failure.code.status), "<p>Device authorization rejected.</p>")
        }
    }
    route(DeviceApprovalPath) {
        install(RequestBodyLimit) { bodyLimit { 2048L } }
        get {
            call.approval(post = false) {
                val base = origin.effectivePublicBaseUrl.removePrefix(origin.origin).trimEnd('/')
                    .takeUnless { it.startsWith("//") }.orEmpty()
                val path = "$base$DeviceApprovalPath".escapeHTML()
                val codes = call.request.queryParameters.getAll("user_code")
                if (codes == null) {
                    return@approval call.respondDeviceApprovalPage(HttpStatusCode.OK, """
                        <form method="get" action="$path">
                          <label>Enter the code shown on your Kodex client ${deviceUserCodeInput("user_code")}</label>
                          <button type="submit">Continue</button>
                        </form>
                    """.trimIndent())
                }
                val code = codes.singleOrNull()?.let(::canonicalDeviceUserCode)
                    ?: return@approval call.respondDeviceApprovalPage(HttpStatusCode.BadRequest, "<p>Invalid device code.</p>")
                if (principal == null) return@approval call.respondRedirect("$base/?device=$code")
                val target = facade.auth.pendingTarget(code)
                    ?: return@approval call.respondDeviceApprovalPage(HttpStatusCode.Gone, "<p>This request is no longer pending.</p>")
                val account = session(user, principal.label)
                val displayName = checkNotNull(account.displayName)
                val username = checkNotNull(account.username)
                val tenantName = checkNotNull(account.tenantName)
                val role = if (target.role == TokenRole.FrontendClient) "frontend" else "agent"
                val ownership = if (target.approvedOwner(user, ResourceScope.Tenant) != null) {
                    val hint = if (call.request.queryParameters["scope"] == "tenant") "The client requested tenant scope." else ""
                    """<label>$hint Environment owner <select name="scope">
                        <option value="user">Personal</option><option value="tenant">Tenant</option></select></label>"""
                } else ""
                call.respondDeviceApprovalPage(HttpStatusCode.OK, """
                    <dl>
                      <dt>Account</dt><dd><bdi>${displayName.escapeHTML()}</bdi> (<bdi>${username.escapeHTML()}</bdi>)</dd>
                      <dt>Tenant</dt><dd><bdi>${tenantName.escapeHTML()}</bdi></dd>
                      <dt>Device label</dt><dd><bdi>${target.label.escapeHTML()}</bdi></dd>
                      <dt>Role</dt><dd>$role</dd>
                      <dt>Environment ID</dt><dd><bdi>${target.environmentId?.value?.escapeHTML() ?: "None"}</bdi></dd>
                    </dl>
                    <p>Approve only a request you started on your own Kodex client. Do not use a code someone sent you.</p>
                    <form method="post" action="$path">
                      <input type="hidden" name="user_code" value="$code">
                      $ownership
                      <label>Enter the code shown on your Kodex client ${deviceUserCodeInput("confirmation_code")}</label>
                      <button type="submit" name="decision" value="approve">Approve</button>
                      <button type="submit" name="decision" value="deny">Deny</button>
                    </form>
                """.trimIndent())
            }
        }
        post {
            call.approval(post = true) {
                val caller = user
                val form = call.receiveParameters()
                val code = form.getAll("user_code")?.singleOrNull()?.let(::canonicalDeviceUserCode)
                val confirmation = form.getAll("confirmation_code")?.singleOrNull()?.let(::canonicalDeviceUserCode)
                val approved = when (form.getAll("decision")?.singleOrNull()) {
                    "approve" -> true
                    "deny" -> false
                    else -> rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
                }
                val scope = when (form.getAll("scope")) {
                    null, listOf("user") -> ResourceScope.User
                    listOf("tenant") -> ResourceScope.Tenant
                    else -> rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
                }
                if (code == null || confirmation != code) {
                    call.respondDeviceApprovalPage(HttpStatusCode.BadRequest, "<p>Enter the matching code shown on your Kodex client.</p>")
                } else if (!facade.auth.decidePending(caller, code, approved, scope)) {
                    call.respondDeviceApprovalPage(HttpStatusCode.Gone, "<p>This request is no longer pending.</p>")
                } else {
                    val result = if (approved) "Device approved." else "Device denied."
                    call.respondDeviceApprovalPage(HttpStatusCode.OK, "<p>$result You can close this page and return to Kodex.</p>")
                }
            }
        }
    }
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
