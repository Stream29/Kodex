package io.github.stream29.kodex.app.cloudbackend

import java.security.SecureRandom
import java.util.Locale

private const val UserCodeAlphabet = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"
private const val PollIntervalSeconds = 5
private const val NanosPerSecond = 1_000_000_000L
private const val DeviceCodeLifetimeNanos = 300 * NanosPerSecond
private val DeviceCodeRandom = SecureRandom()
private val DeviceCodePattern = Regex("[A-Za-z0-9_-]{43}")

/** Single-process grants. Only successful polling claims an approval and authorizes minting a token. */
internal class CloudDeviceAuth(
    private val nanoTime: () -> Long = System::nanoTime,
    private val maxActive: Int = 1024,
    private val maxActivePerSource: Int = 16,
) {
    class Started(val deviceCode: String, val userCode: String, val intervalSeconds: Int)

    sealed interface Poll {
        data object Pending : Poll
        data object Expired : Poll
        data object Denied : Poll
        data class SlowDown(val retryAfterSeconds: Int) : Poll
        data class Claimed(val target: DeviceTokenTarget) : Poll
    }

    private enum class Decision { Pending, Approved, Denied }

    private class Grant(
        val userCode: String,
        val deviceCodeHash: String,
        val source: String,
        val target: DeviceTokenTarget,
        val expiresAt: Long,
        var nextPollAt: Long,
        var intervalSeconds: Int = PollIntervalSeconds,
        var decision: Decision = Decision.Pending,
    )

    private val byDeviceCodeHash = mutableMapOf<String, Grant>()
    private val byUserCode = mutableMapOf<String, Grant>()

    @Synchronized
    fun start(target: DeviceTokenTarget, source: String): Started? {
        val now = nanoTime()
        byUserCode.values.filter { now - it.expiresAt >= 0 }.forEach(::remove)
        if (byUserCode.size >= maxActive || byUserCode.values.count { it.source == source } >= maxActivePerSource) {
            return null
        }

        var userCode: String
        do {
            val code = CharArray(8) { UserCodeAlphabet[DeviceCodeRandom.nextInt(UserCodeAlphabet.length)] }
            userCode = groupUserCode(code.concatToString())
        } while (userCode in byUserCode)

        var deviceCode: String
        var hash: String
        do {
            // Draw a separate 256-bit secret; the short browser code cannot derive it.
            deviceCode = randomUrlSafeToken(32)
            hash = sha256Hex(deviceCode)
        } while (hash in byDeviceCodeHash)

        val grant = Grant(userCode, hash, source, target, now + DeviceCodeLifetimeNanos, now + PollIntervalSeconds * NanosPerSecond)
        byUserCode[userCode] = grant
        byDeviceCodeHash[hash] = grant
        return Started(deviceCode, userCode, PollIntervalSeconds)
    }

    @Synchronized
    fun pendingTarget(userCode: String): DeviceTokenTarget? =
        byUserCode[userCode]?.let { live(it, nanoTime()) }?.takeIf { it.decision == Decision.Pending }?.target

    @Synchronized
    fun decide(userCode: String, approved: Boolean): Boolean {
        val grant = byUserCode[userCode]?.let { live(it, nanoTime()) } ?: return false
        if (grant.decision != Decision.Pending) return false
        grant.decision = if (approved) Decision.Approved else Decision.Denied
        return true
    }

    @Synchronized
    fun poll(deviceCode: String): Poll {
        if (!DeviceCodePattern.matches(deviceCode)) return Poll.Expired
        val now = nanoTime()
        val grant = byDeviceCodeHash[sha256Hex(deviceCode)]?.let { live(it, now) } ?: return Poll.Expired
        if (now - grant.nextPollAt < 0) {
            // Like RFC 8628, an early poll raises the interval for this and all later polls.
            grant.intervalSeconds = (grant.intervalSeconds + PollIntervalSeconds).coerceAtMost(300)
            grant.nextPollAt = now + grant.intervalSeconds * NanosPerSecond
            return Poll.SlowDown(grant.intervalSeconds)
        }
        grant.nextPollAt = now + grant.intervalSeconds * NanosPerSecond
        return when (grant.decision) {
            Decision.Pending -> Poll.Pending
            Decision.Denied -> {
                remove(grant)
                Poll.Denied
            }
            Decision.Approved -> {
                // Consume before any PostgreSQL work, without holding this lock during I/O.
                remove(grant)
                Poll.Claimed(grant.target)
            }
        }
    }

    private fun live(grant: Grant, now: Long): Grant? {
        if (now - grant.expiresAt < 0) return grant
        remove(grant)
        return null
    }

    private fun remove(grant: Grant) {
        byUserCode.remove(grant.userCode)
        byDeviceCodeHash.remove(grant.deviceCodeHash)
    }
}

internal fun canonicalDeviceUserCode(input: String): String? {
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
