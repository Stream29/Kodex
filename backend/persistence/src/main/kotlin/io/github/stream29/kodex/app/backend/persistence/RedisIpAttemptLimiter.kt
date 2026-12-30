package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import kotlinx.coroutines.withTimeoutOrNull
import java.security.MessageDigest
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

public const val CommandAdmissionRedisRoot: String = "kodex:frontend-command-admission:v1"

private val countIpAttempt = RedisLuaScript(
    """
    if redis.call('SET', KEYS[1], '1', 'EX', ARGV[1], 'NX') then return 1 end
    if redis.call('PTTL', KEYS[1]) == -1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end
    return redis.call('INCR', KEYS[1])
    """.trimIndent()
)

/** The first attempt opens the window. Neither success nor excess traffic shifts its expiry. */
public class RedisIpAttemptLimiter(
    private val redis: SharedRedisClient,
    namespace: String,
    bucket: String,
    private val maxAttempts: Int,
    window: Duration,
) : IpAttemptLimiter {
    private val prefix = "$CommandAdmissionRedisRoot:$namespace:ip:$bucket"
    private val windowSeconds = window.inWholeSeconds.also { require(it > 0) }.toString()

    override suspend fun tryAcquire(ip: String): Boolean {
        val address = ip.trim().ifEmpty { "unknown" }.encodeToByteArray()
        val key = "$prefix:${MessageDigest.getInstance("SHA-256").digest(address).toHexString()}"
        val count = withTimeoutOrNull(2.seconds) {
            redis.connectStrings().evalLuaScript<String, String, Long>(
                countIpAttempt, ScriptOutputType.INTEGER, arrayOf(key), arrayOf(windowSeconds),
            )
        }
        check(count != null && count > 0) { "Redis did not confirm IP admission." }
        return count <= maxAttempts
    }
}
