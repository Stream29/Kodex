package io.github.stream29.kodex.auth

import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.IssuedDeviceToken
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.ResourceScope
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.resolveDeviceAuthOwner
import java.security.SecureRandom
import java.util.Locale
import kotlinx.serialization.Serializable

private const val UserCodeAlphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
public const val DevicePollIntervalSeconds: Int = 5
public const val DeviceLifetimeSeconds: Int = 300
private val DeviceCodeRandom = SecureRandom()
private val DeviceCodePattern = Regex("[A-Za-z0-9_-]{43}")

/** The claim must reproduce the approved scope, never fall back to personal after demotion. */
public fun DeviceTokenTarget.approvedOwner(active: UserContext?, scope: ResourceScope?): ResourceOwner? {
    if (active == null || (role == TokenRole.EnvironmentAgent) != (environmentId != null)) return null
    return resolveDeviceAuthOwner(role, active, scope)
}

public class DeviceAuthStarted(public val deviceCode: String, public val userCode: String, public val intervalSeconds: Int)

/** Only supplied for a new environment. Existing environment IDs must never be reassigned by enrollment. */
@Serializable
public data class DeviceRegistration(public val osPlatform: OsPlatform, public val hostname: String) {
    init { require(hostname.isNotBlank() && '\u0000' !in hostname) }
}

@Serializable
public data class DeviceAuthRequest(public val target: DeviceTokenTarget, public val registration: DeviceRegistration? = null) {
    init { require(registration == null || target.role == TokenRole.EnvironmentAgent) }
}

public sealed interface DeviceAuthPoll {
    public data object Pending : DeviceAuthPoll
    public data object Expired : DeviceAuthPoll
    public data object Denied : DeviceAuthPoll
    public data class SlowDown(public val retryAfterSeconds: Int) : DeviceAuthPoll
    public class Claimed(public val issued: IssuedDeviceToken) : DeviceAuthPoll
}

public interface DeviceAuthStore {
    public suspend fun start(request: DeviceAuthRequest, source: String, generate: () -> DeviceAuthStarted): DeviceAuthStarted?
    public suspend fun pendingTarget(userCode: String): DeviceTokenTarget?
    public suspend fun decide(caller: UserContext, userCode: String, approved: Boolean, scope: ResourceScope?): Boolean
    public suspend fun poll(
        hash: String, claim: (AuthTransaction, DeviceAuthRequest, ResourceScope) -> IssuedDeviceToken?,
    ): DeviceAuthPoll
}

public suspend fun AuthService.start(
    target: DeviceTokenTarget, source: String, registration: DeviceRegistration? = null,
): DeviceAuthStarted? =
    devices.start(DeviceAuthRequest(target, registration), source) {
        val code = CharArray(8) { UserCodeAlphabet[DeviceCodeRandom.nextInt(UserCodeAlphabet.length)] }
        DeviceAuthStarted(randomUrlSafeToken(32), groupUserCode(code.concatToString()), DevicePollIntervalSeconds)
    }

public suspend fun AuthService.pendingTarget(userCode: String): DeviceTokenTarget? = devices.pendingTarget(userCode)
public suspend fun AuthService.decide(
    caller: UserContext, userCode: String, approved: Boolean, scope: ResourceScope? = null,
): Boolean = devices.decide(caller, userCode, approved, scope)

public suspend fun AuthService.poll(deviceCode: String): DeviceAuthPoll {
    if (!DeviceCodePattern.matches(deviceCode)) return DeviceAuthPoll.Expired
    return devices.poll(sha256Hex(deviceCode)) { tx, request, scope ->
        tokens.issueToken(tx, request.target, scope, registration = request.registration)
    }
}

public fun nextDevicePollInterval(previous: Int, early: Boolean): Int =
    (previous + if (early) DevicePollIntervalSeconds else 0).coerceAtMost(DeviceLifetimeSeconds)

public fun canonicalDeviceUserCode(input: String): String? {
    if (input.length > 32) return null
    val formatted = input.trim().uppercase(Locale.ROOT)
    val code = if (formatted.length == 9 && formatted[4] == '-') {
        formatted.removeRange(4, 5)
    } else {
        formatted
    }
    if (code.length != 8 || !code.all { it in UserCodeAlphabet }) return null
    return groupUserCode(code)
}

private fun groupUserCode(code: String): String = "${code.substring(0, 4)}-${code.substring(4)}"
