package io.github.stream29.kodex.auth

import io.github.stream29.kodex.backend.http.DeviceTokenTarget
import io.github.stream29.kodex.backend.http.IssuedDeviceToken
import java.security.SecureRandom
import java.util.Locale

private const val UserCodeAlphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
public const val DevicePollIntervalSeconds: Int = 5
public const val DeviceLifetimeSeconds: Int = 300
private val DeviceCodeRandom = SecureRandom()
private val DeviceCodePattern = Regex("[A-Za-z0-9_-]{43}")

public class DeviceAuthStarted(public val deviceCode: String, public val userCode: String, public val intervalSeconds: Int)

public sealed interface DeviceAuthPoll {
    public data object Pending : DeviceAuthPoll
    public data object Expired : DeviceAuthPoll
    public data object Denied : DeviceAuthPoll
    public data class SlowDown(public val retryAfterSeconds: Int) : DeviceAuthPoll
    public class Claimed(public val issued: IssuedDeviceToken) : DeviceAuthPoll
}

public interface DeviceAuthStore {
    public suspend fun start(target: DeviceTokenTarget, source: String, generate: () -> DeviceAuthStarted): DeviceAuthStarted?
    public suspend fun pendingTarget(userCode: String): DeviceTokenTarget?
    public suspend fun decide(userCode: String, approved: Boolean): Boolean
    public suspend fun poll(hash: String, claim: (AuthTransaction, DeviceTokenTarget) -> IssuedDeviceToken): DeviceAuthPoll
}

public suspend fun AuthService.start(target: DeviceTokenTarget, source: String): DeviceAuthStarted? =
    devices.start(target, source) {
        val code = CharArray(8) { UserCodeAlphabet[DeviceCodeRandom.nextInt(UserCodeAlphabet.length)] }
        DeviceAuthStarted(randomUrlSafeToken(32), groupUserCode(code.concatToString()), DevicePollIntervalSeconds)
    }

public suspend fun AuthService.pendingTarget(userCode: String): DeviceTokenTarget? = devices.pendingTarget(userCode)
public suspend fun AuthService.decide(userCode: String, approved: Boolean): Boolean = devices.decide(userCode, approved)

public suspend fun AuthService.poll(deviceCode: String): DeviceAuthPoll {
    if (!DeviceCodePattern.matches(deviceCode)) return DeviceAuthPoll.Expired
    return devices.poll(sha256Hex(deviceCode)) { tx, target -> tokens.issueToken(tx, target) }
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
