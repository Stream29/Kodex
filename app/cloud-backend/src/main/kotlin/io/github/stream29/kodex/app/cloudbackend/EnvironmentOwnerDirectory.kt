package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
internal data class EnvironmentOwner(
    val generation: ConnectionGeneration,
    val replicaId: String,
    val kodexHome: String,
)

/** A lease is routable from the instant it exists. No pre-Welcome state is stored in Redis. */
internal class EnvironmentOwnerDirectory(
    private val redis: SharedRedisClient,
    namespace: String,
    private val leaseMillis: Long,
) {
    private val prefix = "${namespace.trimEnd(':')}:env"
    val changes = "$prefix:changes"
    fun key(id: EnvironmentId): String = "$prefix:owner:${id.value}"
    fun takeover(id: EnvironmentId): String = "$prefix:takeover:${id.value}"

    suspend fun current(id: EnvironmentId): EnvironmentOwner? =
        redis.connectStrings().async().get(key(id)).awaitRedisCancellable()?.let { Json.decodeFromString<EnvironmentOwner>(it) }

    suspend fun snapshot(ids: List<EnvironmentId>): Map<EnvironmentId, EnvironmentOwner> {
        if (ids.isEmpty()) return emptyMap()
        val entries = redis.connectStrings().async().mget(*ids.map(::key).toTypedArray()).awaitRedisCancellable()
        return buildMap {
            entries.forEachIndexed { index, entry ->
                if (entry.hasValue()) put(ids[index], Json.decodeFromString<EnvironmentOwner>(entry.value))
            }
        }
    }

    suspend fun signal(channel: String) {
        redis.connectStrings().async().publish(channel, "1").awaitRedisCancellable()
    }

    suspend fun claim(id: EnvironmentId, owner: EnvironmentOwner): Boolean = mutate(acquireLease, id, owner)
    suspend fun renew(id: EnvironmentId, owner: EnvironmentOwner): Boolean = mutate(renewLease, id, owner)
    suspend fun release(id: EnvironmentId, owner: EnvironmentOwner): Boolean = mutate(releaseLease, id, owner)

    private suspend fun mutate(script: RedisLuaScript, id: EnvironmentId, owner: EnvironmentOwner): Boolean =
        redis.connectStrings().evalLuaScript<String, String, Long>(
            script, ScriptOutputType.INTEGER, arrayOf(key(id)),
            arrayOf(Json.encodeToString(owner), leaseMillis.toString(), changes, takeover(id)),
        ) == 1L
}

private val acquireLease = RedisLuaScript(
    """
    if not redis.call('SET', KEYS[1], ARGV[1], 'NX', 'PX', ARGV[2]) then return 0 end
    redis.call('PUBLISH', ARGV[3], '1')
    return 1
    """.trimIndent(),
)

private val renewLease = RedisLuaScript(
    """
    if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
    return redis.call('PEXPIRE', KEYS[1], ARGV[2])
    """.trimIndent(),
)

private val releaseLease = RedisLuaScript(
    """
    if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
    redis.call('DEL', KEYS[1])
    redis.call('PUBLISH', ARGV[3], '1')
    redis.call('PUBLISH', ARGV[4], '1')
    return 1
    """.trimIndent(),
)
