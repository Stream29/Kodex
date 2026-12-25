package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.app.backend.persistence.RedisIpAttemptLimiter
import io.github.stream29.kodex.app.backend.persistence.credentialOperation
import io.github.stream29.kodex.auth.PasskeyRejected
import io.github.stream29.kodex.auth.PasskeyRelyingParty
import io.github.stream29.kodex.auth.PasskeyVerifyRequest
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.rejectBusiness
import io.github.stream29.kodex.rpc.contract.http.AuthRoutes
import io.github.stream29.kodex.rpc.models.AccessPasskey
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject

internal fun CloudAuthFacade.installCloudPasskeyRoutes(redis: SharedRedisClient) {
    val options = RedisIpAttemptLimiter(redis, config.commandAdmissionNamespace, "passkey-options", 60, 5.minutes)
    val verify = RedisIpAttemptLimiter(redis, config.commandAdmissionNamespace, "passkey-login-verify", 60, 5.minutes)

    suspend fun <T : Any> CloudAuthFacade.Request.passkey(
        rejection: BusinessErrorCode, action: (PasskeyRelyingParty) -> T?,
    ): T {
        val rp = PasskeyRelyingParty.from(origin) ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        return try {
            withContext(database.ioDispatcher) { credentialOperation("WebAuthn") { action(rp) } }
        } catch (_: PasskeyRejected) {
            null
        } ?: rejectBusiness(rejection)
    }

    endpoint(AuthRoutes.passkeyLoginOptions, requireOrigin = true) {
        if (!options.tryAcquire(ip)) rejectBusiness(BusinessErrorCode.RATE_LIMITED)
        WireJson.encodeToJsonElement(passkey(BusinessErrorCode.RATE_LIMITED, auth::loginOptions)).jsonObject
    }
    endpoint(AuthRoutes.verifyPasskeyLogin, requireOrigin = true) { input ->
        if (!verify.tryAcquire(ip)) rejectBusiness(BusinessErrorCode.RATE_LIMITED)
        val request = PasskeyVerifyRequest(input.challenge, input.credential)
        finishLogin(passkey(BusinessErrorCode.UNAUTHENTICATED) { auth.login(it, request, config.sessionTtlSeconds) })
    }
    endpoint(AuthRoutes.passkeyRegistrationOptions, requireOrigin = true) { input ->
        if (!options.tryAcquire(ip)) rejectBusiness(BusinessErrorCode.RATE_LIMITED)
        val label = input.label.trim()
        if (label.length !in 1..128 || label.any(Char::isISOControl)) rejectBusiness(BusinessErrorCode.INVALID_REQUEST)
        val registration = passkey(BusinessErrorCode.INVALID_REQUEST) { auth.registerOptions(it, user, label) }
        WireJson.encodeToJsonElement(registration).jsonObject
    }
    endpoint(AuthRoutes.verifyPasskeyRegistration, requireOrigin = true) { input ->
        val request = PasskeyVerifyRequest(input.challenge, input.credential)
        val key = passkey(BusinessErrorCode.INVALID_REQUEST) { auth.register(it, user, request) }
        AccessPasskey(key.id, key.label, key.createdAt, key.lastUsedAt)
    }
}
