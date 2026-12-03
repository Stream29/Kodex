package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
internal data class PasskeyLabelRequest(val label: String)

internal fun Route.installCloudPasskeyRoutes(
    config: CloudBackendServerConfig,
    proxies: TrustedProxyAllowlist,
    database: PostgresDatabase,
    tokenStore: PostgresDeviceTokenStore,
    registry: AgentCliCredentialRegistry,
    auth: CloudPasskeyAuth,
    backendId: BackendInstanceId,
) {
    val optionsLimiter = PasswordAttemptLimiter(maxAttempts = 60)

    suspend fun ApplicationCall.relyingParty(requireOperator: Boolean): PasskeyRelyingParty? {
        val origin = resolveEffectiveOrigin(this, config, proxies)
        if (!allowAuthFacadeRequest(
                database, tokenStore, registry, origin, requireOrigin = true, requireOperator = requireOperator,
            )
        ) return null
        val rp = PasskeyRelyingParty.from(origin)
        if (rp == null) respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse("Passkeys require a secure browser origin with a domain name."))
        return rp
    }

    suspend fun ApplicationCall.optionsAllowed(): Boolean {
        if (optionsLimiter.tryAcquire(clientIpRateLimitKey(this, proxies))) return true
        respondNoStore(HttpStatusCode.TooManyRequests, CloudErrorResponse("Too many passkey requests. Try again later."))
        return false
    }

    suspend fun ApplicationCall.registrationOwner(): String? {
        val identity = resolveOptionalSessionPrincipal(database, tokenStore, registry)
        val owner = identity?.sessionId?.let { "session:${sha256Hex(it)}" } ?: identity?.tokenId?.let { "token:$it" }
        if (owner == null) respondNoStore(HttpStatusCode.Unauthorized, CloudErrorResponse("Authentication required."))
        return owner
    }

    post("/auth/passkey/login/options") {
        val rp = call.relyingParty(requireOperator = false) ?: return@post
        if (!call.optionsAllowed()) return@post
        val options = auth.loginOptions(rp)
        if (options == null) {
            call.respondNoStore(HttpStatusCode.TooManyRequests, CloudErrorResponse("Too many active passkey requests."))
        } else {
            call.respondNoStore(HttpStatusCode.OK, options)
        }
    }
    post("/auth/passkey/login/verify") {
        val rp = call.relyingParty(requireOperator = false) ?: return@post
        val input = call.receive<PasskeyVerifyRequest>()
        val sessionId = withContext(database.ioDispatcher) { auth.login(rp, input, config.sessionTtlSeconds) }
        if (sessionId == null) {
            call.respondNoStore(HttpStatusCode.Unauthorized, CloudErrorResponse("Passkey authentication failed."))
        } else {
            call.finishAdminBrowserLogin(sessionId, backendId, config.sessionTtlSeconds, resolveEffectiveOrigin(call, config, proxies))
        }
    }
    post("/auth/passkey/register/options") {
        val rp = call.relyingParty(requireOperator = true) ?: return@post
        if (!call.optionsAllowed()) return@post
        val owner = call.registrationOwner() ?: return@post
        val label = call.receive<PasskeyLabelRequest>().label.trim()
        if (label.length !in 1..128 || label.any(Char::isISOControl)) {
            call.respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse("Use a passkey label of 1–128 characters."))
            return@post
        }
        val options = withContext(database.ioDispatcher) { auth.registerOptions(rp, owner, label) }
        if (options == null) {
            call.respondNoStore(HttpStatusCode.Conflict, CloudErrorResponse("Passkey registration is not available."))
        } else {
            call.respondNoStore(HttpStatusCode.OK, options)
        }
    }
    post("/auth/passkey/register/verify") {
        val rp = call.relyingParty(requireOperator = true) ?: return@post
        val owner = call.registrationOwner() ?: return@post
        val input = call.receive<PasskeyVerifyRequest>()
        val result = withContext(database.ioDispatcher) { auth.register(rp, owner, input) }
        if (result == null) {
            call.respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse("Passkey registration failed."))
        } else {
            call.respondNoStore(HttpStatusCode.Created, result)
        }
    }
    get("/auth/passkeys") {
        val origin = resolveEffectiveOrigin(call, config, proxies)
        if (!call.allowAuthFacadeRequest(database, tokenStore, registry, origin, requireOperator = true)) return@get
        call.respondNoStore(HttpStatusCode.OK, withContext(database.ioDispatcher) { auth.store.list() })
    }
    delete("/auth/passkeys/{id}") {
        val origin = resolveEffectiveOrigin(call, config, proxies)
        if (!call.allowAuthFacadeRequest(database, tokenStore, registry, origin, requireOperator = true)) return@delete
        val id = call.parameters["id"].orEmpty()
        val deleted = withContext(database.ioDispatcher) { auth.store.delete(id) }
        call.respond(if (deleted) HttpStatusCode.NoContent else HttpStatusCode.NotFound)
    }
}
