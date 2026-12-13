package io.github.stream29.kodex.app.cloudbackend.cli.streaming

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.SetArgs
import io.lettuce.core.api.StatefulRedisConnection
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Ephemeral ownership only; the answer and cancellation still live in the durable AskUser snapshot. */
internal class CliAskWaitOwnership(private val redis: SharedRedisClient?, private val namespace: String) : AutoCloseable {
    private val local = ConcurrentHashMap<String, String>()
    private val connectionLock = Mutex()
    @Volatile private var connection: StatefulRedisConnection<String, String>? = null

    private suspend fun connect(): StatefulRedisConnection<String, String> =
        connection ?: connectionLock.withLock {
            connection ?: checkNotNull(redis).connectStrings().also { connection = it }
        }

    suspend fun attach(agentId: AgentId, expectedRevertClock: RevertClock, askId: AskId, retention: Duration): Segment {
        val key = "kodex:cli-ask-wait:$namespace:${agentId.value}:${expectedRevertClock.value}:${askId.value}"
        val token = UUID.randomUUID().toString()
        if (redis == null) {
            local[key] = token
        } else {
            withTimeout(5.seconds) {
                connect().async().set(key, token, SetArgs.Builder.px(retention.inWholeMilliseconds))
                    .awaitRedisCancellable()
            }
        }
        return Segment(key, token)
    }

    internal inner class Segment(private val key: String, private val token: String) {
        suspend fun releaseIfCurrent(): Boolean =
            if (redis == null) local.remove(key, token) else withTimeout(5.seconds) {
                connect().evalLuaScript<String, String, Long>(
                    releaseOwner, ScriptOutputType.INTEGER, arrayOf(key), arrayOf(token),
                ) == 1L
            }
    }

    override fun close() {
        connection?.closeAsync()
    }

    private companion object {
        val releaseOwner = RedisLuaScript(
            "if redis.call('GET', KEYS[1]) == ARGV[1] then return redis.call('DEL', KEYS[1]) end return 0",
        )
    }
}
