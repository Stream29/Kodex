package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal const val CommandAdmissionRedisRoot = "kodex:frontend-command-admission:v1"

private val noncePattern = Regex("(0|[1-9][0-9]{0,18})\\.[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}")

private val reserveNonce = RedisLuaScript(
    """
    local t = redis.call('TIME')
    local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
    local issued = tonumber(ARGV[1])
    local latest = issued + 120000
    if now > latest or issued > now + 15000 then return 0 end
    -- The last admissible millisecond is inclusive. Expire no earlier than its successor.
    if redis.call('SET', KEYS[1], '1', 'NX', 'PXAT', string.format('%.0f', latest + 1)) then return 1 end
    return 0
    """.trimIndent()
)

internal class CloudCommandAdmission(
    private val redis: SharedRedisClient,
    private val namespace: String,
    // Fixture may prevent the HTTP waiter from learning a real Lua result. Never passed wire data.
    private val awaitReceipt: suspend (Long?) -> Long? = { it },
) : BusinessCommandAdmission {
    override suspend fun requireFirst(header: List<String>?) {
        val nonce = header?.singleOrNull() ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Expected exactly one command nonce header.")
        val issued = noncePattern.matchEntire(nonce)?.groupValues?.get(1)?.toLongOrNull()
            ?: rejectBusiness(BusinessErrorCode.INVALID_REQUEST, "Command nonce must contain an issue time and a v4 UUID.")
        val result = try {
            withTimeoutOrNull(2.seconds) {
                val receipt = redis.connectStrings().evalLuaScript<String, String, Long>(
                    reserveNonce, ScriptOutputType.INTEGER, arrayOf(commandAdmissionKey(namespace, nonce)), arrayOf(issued.toString()),
                )
                awaitReceipt(receipt)
            }
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            // Unknown even if Redis ran the script. No retry here and no local fallback.
            throw BusinessRejected(BusinessErrorCode.UNAVAILABLE, BusinessEffect.Unknown,
                message = "Redis did not confirm command admission.", cause = failure)
        }
        when (result) {
            1L -> Unit
            0L -> throw BusinessRejected(BusinessErrorCode.COMMAND_ATTEMPT_UNCONFIRMED, BusinessEffect.Unknown,
                message = "Redis rejected the command nonce as duplicate or outside the admission window.")
            else -> throw BusinessRejected(BusinessErrorCode.UNAVAILABLE, BusinessEffect.Unknown,
                message = "Command admission returned no valid Redis receipt within 2s.")
        }
    }
}

internal fun commandAdmissionKey(namespace: String, nonce: String): String =
    "$CommandAdmissionRedisRoot:$namespace:${sha256Hex(nonce)}"

private val countIpAttempt = RedisLuaScript(
    """
    local count = redis.call('INCR', KEYS[1])
    if count == 1 then redis.call('EXPIRE', KEYS[1], ARGV[1]) end
    return count
    """.trimIndent()
)

/** The first attempt opens the window. Neither success nor excess traffic shifts its expiry. */
internal class CloudIpAttemptLimiter(
    private val redis: SharedRedisClient,
    namespace: String,
    bucket: String,
    private val maxAttempts: Int,
    window: Duration,
) {
    private val prefix = "$CommandAdmissionRedisRoot:$namespace:ip:$bucket"
    private val windowSeconds = window.inWholeSeconds.also { require(it > 0) }.toString()

    suspend fun tryAcquire(ip: String): Boolean {
        val key = "$prefix:${sha256Hex(ip.trim().ifEmpty { "unknown" })}"
        val count = withTimeoutOrNull(2.seconds) {
            redis.connectStrings().evalLuaScript<String, String, Long>(
                countIpAttempt, ScriptOutputType.INTEGER, arrayOf(key), arrayOf(windowSeconds),
            )
        }
        check(count != null && count > 0) { "Redis did not confirm IP admission." }
        return count <= maxAttempts
    }
}
