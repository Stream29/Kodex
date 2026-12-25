package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.app.backend.persistence.credentialOperation

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.backend.persistence.PostgresAuthTokenStore
import io.github.stream29.kodex.auth.AuthService
import io.github.stream29.kodex.auth.AuthenticatedPrincipal
import io.github.stream29.kodex.auth.EffectiveRequestOrigin
import io.github.stream29.kodex.auth.PasskeyRejected
import io.github.stream29.kodex.auth.PasskeyRelyingParty
import io.github.stream29.kodex.auth.PasskeyVerifyRequest
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.app.backend.persistence.RedisIpAttemptLimiter
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receive
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable

@Serializable
internal data class PasskeyLabelRequest(val label: String)

private val passkeyLogger = KotlinLogging.logger {}

private suspend inline fun <T : Any> ApplicationCall.passkeyVerification(
    rejectionStatus: HttpStatusCode,
    verify: () -> T?,
): T? = try {
    verify() ?: throw PasskeyRejected("Passkey or administrator record is unavailable or changed during verification.")
} catch (failure: PasskeyRejected) {
    passkeyLogger.warn(failure.forDiagnosticLog()) { "Passkey request rejected." }
    val message = if (rejectionStatus == HttpStatusCode.Unauthorized) "Passkey verification failed." else failure.businessDiagnostic()
    respondNoStore(rejectionStatus, CloudErrorResponse(message))
    null
}

private data class PasskeyRequestContext(
    val origin: EffectiveRequestOrigin,
    val rp: PasskeyRelyingParty,
)

private data class PasskeyOperatorContext(
    val origin: EffectiveRequestOrigin,
    val rp: PasskeyRelyingParty,
    val principal: AuthenticatedPrincipal,
)

private fun AuthenticatedPrincipal.registrationOwner(): String =
    sessionId?.let { "session:${sha256Hex(it)}" }
        ?: tokenId?.let { "token:$it" }
        ?: error("Verified frontend operator is missing sessionId and tokenId.")

internal fun Route.installCloudPasskeyRoutes(
    protocolVersion: String,
    config: CloudBackendServerConfig,
    proxies: TrustedProxyAllowlist,
    database: PostgresDatabase,
    tokenStore: PostgresAuthTokenStore,
    registry: AgentCliCredentialRegistry,
    auth: AuthService,
    backendId: BackendInstanceId,
    redis: SharedRedisClient,
) {
    val optionsLimiter = RedisIpAttemptLimiter(redis, config.commandAdmissionNamespace, "passkey-options", 60, 5.minutes)
    val verifyLimiter = RedisIpAttemptLimiter(redis, config.commandAdmissionNamespace, "passkey-login-verify", 60, 5.minutes)

    suspend fun ApplicationCall.resolveRelyingParty(origin: EffectiveRequestOrigin): PasskeyRelyingParty? {
        val rp = PasskeyRelyingParty.from(origin)
        if (rp == null) respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse("Passkeys require a secure browser origin with a domain name."))
        return rp
    }

    suspend fun ApplicationCall.publicPasskeyContext(): PasskeyRequestContext? {
        val origin = resolveEffectiveOrigin(this, config, proxies)
        if (!allowAuthFacadeRequest(
                database, tokenStore, registry, origin, requireOrigin = true, requireOperator = false,
            )
        ) return null
        val rp = resolveRelyingParty(origin) ?: return null
        return PasskeyRequestContext(origin, rp)
    }

    suspend fun ApplicationCall.operatorPasskeyContext(): PasskeyOperatorContext? {
        val origin = resolveEffectiveOrigin(this, config, proxies)
        val principal = authorizeAuthFacadeOperator(
            database, tokenStore, registry, origin, requireOrigin = true,
        ) ?: return null
        val rp = resolveRelyingParty(origin) ?: return null
        return PasskeyOperatorContext(origin, rp, principal)
    }

    suspend fun ApplicationCall.optionsAllowed(): Boolean {
        if (optionsLimiter.tryAcquire(clientIpRateLimitKey(this, proxies))) return true
        respondNoStore(HttpStatusCode.TooManyRequests, CloudErrorResponse("Too many passkey requests. Try again later."))
        return false
    }

    post("/auth/passkey/login/options") {
        val context = call.publicPasskeyContext() ?: return@post
        if (!call.optionsAllowed()) return@post
        val options = withContext(database.ioDispatcher) { credentialOperation("Preparing passkey login") { auth.loginOptions(context.rp) } }
        if (options == null) {
            call.respondNoStore(HttpStatusCode.TooManyRequests, CloudErrorResponse("Too many active passkey requests."))
        } else {
            call.respondNoStore(HttpStatusCode.OK, options)
        }
    }
    post("/auth/passkey/login/verify") {
        if (!call.allowIpAttempt(verifyLimiter, proxies)) return@post
        val context = call.publicPasskeyContext() ?: return@post
        val input = call.receive<PasskeyVerifyRequest>()
        val sessionId = call.passkeyVerification(HttpStatusCode.Unauthorized) {
            withContext(database.ioDispatcher) {
                credentialOperation("Authenticating browser passkey") { auth.login(context.rp, input, config.sessionTtlSeconds) }
            }
        } ?: return@post
        call.finishAdminBrowserLogin(
            protocolVersion, sessionId, backendId, config.sessionTtlSeconds, context.origin,
        )
    }
    post("/auth/passkey/register/options") {
        val context = call.operatorPasskeyContext() ?: return@post
        if (!call.optionsAllowed()) return@post
        val owner = context.principal.registrationOwner()
        val label = call.receive<PasskeyLabelRequest>().label.trim()
        if (label.length !in 1..128 || label.any(Char::isISOControl)) {
            call.respondNoStore(HttpStatusCode.BadRequest, CloudErrorResponse("Use a passkey label of 1–128 characters."))
            return@post
        }
        val options = withContext(database.ioDispatcher) {
            credentialOperation("Preparing passkey registration") { auth.registerOptions(context.rp, owner, label) }
        }
        if (options == null) {
            call.respondNoStore(HttpStatusCode.Conflict, CloudErrorResponse("Passkey registration is not available."))
        } else {
            call.respondNoStore(HttpStatusCode.OK, options)
        }
    }
    post("/auth/passkey/register/verify") {
        val context = call.operatorPasskeyContext() ?: return@post
        val owner = context.principal.registrationOwner()
        val input = call.receive<PasskeyVerifyRequest>()
        val result = call.passkeyVerification(HttpStatusCode.BadRequest) {
            withContext(database.ioDispatcher) { credentialOperation("Registering browser passkey") { auth.register(context.rp, owner, input) } }
        } ?: return@post
        call.respondNoStore(HttpStatusCode.Created, result)
    }
}
