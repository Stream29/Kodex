package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal class AdminSetupRequest(
    @SerialName("bootstrap_code") val bootstrapCode: String,
    val username: String,
    val password: String,
)

@Serializable
internal class PasswordLoginRequest(
    val username: String,
    val password: String,
)

@Serializable
internal class CliPasswordLoginRequest(
    val username: String,
    val password: String,
    val role: String,
    val label: String,
    @SerialName("environment_id") val environmentId: String? = null,
)

@Serializable
internal data class DeviceTokenTarget(val role: TokenRole, val label: String, val environmentId: EnvironmentId?) {
    companion object {
        fun parse(role: String, label: String, environmentId: String?): DeviceTokenTarget? {
            val cleanLabel = label.trim()
            if (cleanLabel.length !in 1..128 || cleanLabel.any(Char::isISOControl)) return null
            return when (role) {
                "frontend" -> if (environmentId == null) DeviceTokenTarget(TokenRole.FrontendClient, cleanLabel, null) else null
                "agent" -> {
                    val id = environmentId?.trim() ?: return null
                    if (id.length !in 1..128 || id.any(Char::isISOControl)) return null
                    DeviceTokenTarget(TokenRole.EnvironmentAgent, cleanLabel, EnvironmentId(id))
                }
                else -> null
            }
        }
    }
}

/** An explicit bearer never falls back to cookie/public access, including on public login endpoints. */
internal suspend fun ApplicationCall.allowAuthFacadeRequest(
    database: PostgresDatabase,
    tokenStore: PostgresDeviceTokenStore,
    agentCliRegistry: AgentCliCredentialRegistry,
    origin: EffectiveRequestOrigin,
    requireOrigin: Boolean = false,
    requireOperator: Boolean = false,
): Boolean {
    if (requireOperator || request.headers[HttpHeaders.Authorization] != null) {
        val principal = resolveOptionalSessionPrincipal(database, tokenStore, agentCliRegistry)
        if (principal == null) {
            respondNoStore(HttpStatusCode.Unauthorized, CloudErrorResponse("Authentication required."))
            return false
        }
        if (principal.role != TokenRole.FrontendClient) {
            respondNoStore(HttpStatusCode.Forbidden, CloudErrorResponse("Only the frontend operator may use this endpoint."))
            return false
        }
    }
    val supplied = request.headers.getAll(HttpHeaders.Origin)
    if ((requireOrigin && supplied == null) ||
        (supplied != null && supplied.singleOrNull()?.let { originsMatch(it, origin.origin) } != true)
    ) {
        respondNoStore(HttpStatusCode.Forbidden, CloudErrorResponse("Cross-origin request rejected."))
        return false
    }
    return true
}

internal suspend fun ApplicationCall.finishAdminBrowserLogin(
    protocolVersion: String,
    sessionId: String,
    backendId: BackendInstanceId,
    ttlSeconds: Long,
    origin: EffectiveRequestOrigin,
) {
    appendBrowserSessionCookie(sessionId, ttlSeconds.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), origin.isSecure)
    respondNoStore(
        HttpStatusCode.OK,
        CloudSessionAuthInfo(authenticated = true, businessProtocol = protocolVersion, backendInstanceId = backendId.value),
    )
}

internal fun Route.installCloudPasswordRoutes(
    protocolVersion: String,
    config: CloudBackendServerConfig,
    proxies: TrustedProxyAllowlist,
    database: PostgresDatabase,
    tokenStore: PostgresDeviceTokenStore,
    registry: AgentCliCredentialRegistry,
    passwordAuth: CloudPasswordAuth,
    backendId: BackendInstanceId,
) {
    post("/auth/setup") {
        val origin = resolveEffectiveOrigin(call, config, proxies)
        if (!call.allowAuthFacadeRequest(database, tokenStore, registry, origin)) return@post
        val input = call.receive<AdminSetupRequest>()
        val password = input.password.toCharArray()
        try {
            if (!validAdminUsername(input.username) || !AdminPasswordHash.isValidNewPassword(password)) {
                call.respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse("Use a username without spaces and a password of 12–1024 characters."))
                return@post
            }
            val outcome = withContext(database.ioDispatcher) {
                passwordAuth.setup(clientIpRateLimitKey(call, proxies), input.bootstrapCode, input.username, password)
            }
            if (outcome == CloudPasswordAuth.Outcome.Allowed) {
                call.respondNoStore(HttpStatusCode.Created, CloudSessionAuthInfo(false, protocolVersion))
            } else {
                call.respondPasswordRejection(outcome)
            }
        } finally {
            password.fill('\u0000')
        }
    }

    post("/auth/login/password") {
        val origin = resolveEffectiveOrigin(call, config, proxies)
        if (!call.allowAuthFacadeRequest(database, tokenStore, registry, origin)) return@post
        val input = call.receive<PasswordLoginRequest>()
        val password = input.password.toCharArray()
        try {
            var sessionId: String? = null
            val outcome = withContext(database.ioDispatcher) {
                passwordAuth.authenticate(clientIpRateLimitKey(call, proxies), input.username, password) {
                    sessionId = tokenStore.insertBrowserSession(this, null, BrowserAuthMethod.Password, config.sessionTtlSeconds)
                }
            }
            if (outcome == CloudPasswordAuth.Outcome.Allowed) {
                call.finishAdminBrowserLogin(protocolVersion, checkNotNull(sessionId), backendId, config.sessionTtlSeconds, origin)
            } else {
                call.respondPasswordRejection(outcome)
            }
        } finally {
            password.fill('\u0000')
        }
    }

    post("/auth/cli/login/password") {
        val origin = resolveEffectiveOrigin(call, config, proxies)
        if (!call.allowAuthFacadeRequest(database, tokenStore, registry, origin)) return@post
        val input = call.receive<CliPasswordLoginRequest>()
        val target = DeviceTokenTarget.parse(input.role, input.label, input.environmentId)
        if (target == null) {
            call.respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse("Use a device label and role frontend, or role agent with environment_id."))
            return@post
        }
        val password = input.password.toCharArray()
        try {
            var issued: IssuedDeviceToken? = null
            val outcome = withContext(database.ioDispatcher) {
                passwordAuth.authenticate(clientIpRateLimitKey(call, proxies), input.username, password) {
                    issued = tokenStore.insertToken(this, target.label, target.role, target.environmentId)
                }
            }
            if (outcome == CloudPasswordAuth.Outcome.Allowed) {
                call.respondNoStore(HttpStatusCode.Created, checkNotNull(issued))
            } else {
                call.respondPasswordRejection(outcome)
            }
        } finally {
            password.fill('\u0000')
        }
    }
}

private suspend fun ApplicationCall.respondPasswordRejection(outcome: CloudPasswordAuth.Outcome) {
    when (outcome) {
        CloudPasswordAuth.Outcome.Invalid ->
            respondNoStore(HttpStatusCode.Unauthorized, CloudErrorResponse("Invalid credentials."))
        CloudPasswordAuth.Outcome.Limited -> {
            response.header(HttpHeaders.RetryAfter, "300")
            respondNoStore(HttpStatusCode.TooManyRequests, CloudErrorResponse("Too many attempts. Try again later."))
        }
        CloudPasswordAuth.Outcome.AlreadyConfigured ->
            respondNoStore(HttpStatusCode.Conflict, CloudErrorResponse("Browser setup is not available."))
        CloudPasswordAuth.Outcome.Allowed -> error("Unexpected successful password authentication outcome.")
    }
}
