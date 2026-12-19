package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.environment.host.CommandRoute
import io.github.stream29.kodex.environment.host.EnvironmentCommandStore
import io.github.stream29.kodex.environment.host.EnvironmentOwner
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.SetArgs
import kotlinx.serialization.json.Json

public class RedisEnvironmentCommandStore(
    private val redis: SharedRedisClient,
    private val owners: RedisEnvironmentOwnerDirectory,
    private val namespace: String,
) : EnvironmentCommandStore {
    override fun route(id: EnvironmentId, owner: EnvironmentOwner, ttl: Long): CommandRoute = Route(id, owner, ttl)

    private inner class Route(
        private val id: EnvironmentId,
        owner: EnvironmentOwner,
        private val ttl: Long,
    ) : CommandRoute {
        override val stream = "${namespace.trimEnd(':')}:env:cmd:${id.value}:${owner.generation.value}"
        private val encodedOwner = Json.encodeToString(owner)

        private suspend fun run(script: RedisLuaScript, key: String, vararg args: String): String? =
            redis.connectStrings().evalLuaScript<String, String, String>(
                script, ScriptOutputType.VALUE, arrayOf(owners.key(id), stream, key),
                arrayOf(encodedOwner, ttl.toString(), *args),
            )

        override suspend fun enqueue(key: String, kind: String, payload: String): Boolean {
            val connection = redis.connectStrings()
            check(connection.async().set(key, "new", SetArgs.Builder.nx().px(ttl)).awaitRedisCancellable() == "OK")
            return run(submitCommand, key, kind, payload) != null
        }

        override suspend fun missing(keys: Array<String>): List<String> =
            redis.connectStrings().evalLuaScript<String, String, List<String>>(
                missingRequests, ScriptOutputType.MULTI, keys, emptyArray(),
            ).orEmpty()

        override suspend fun peek(): List<String>? = redis.connectStrings().evalLuaScript<String, String, List<String>>(
            peekCommand, ScriptOutputType.MULTI, arrayOf(stream), emptyArray(),
        )

        override suspend fun reply(key: String) = run(readReply, key)
        override suspend fun release(key: String) { run(releaseCall, key) }
        override suspend fun claim(key: String, entryId: String) = run(claimCommand, key, entryId)
        override suspend fun admit(key: String) = run(admitCommand, key) != null
        override suspend fun finish(key: String, reply: String) { run(finishCall, key, reply) }
    }
}

private val missingRequests = RedisLuaScript(
    """
    local missing = {}
    for _, key in ipairs(KEYS) do
        if redis.call('EXISTS', key) == 0 then table.insert(missing, key) end
    end
    return missing
    """.trimIndent(),
)

private val peekCommand = RedisLuaScript(
    """
    local entry = redis.call('XRANGE', KEYS[1], '-', '+', 'COUNT', 1)[1]
    if not entry then return {} end
    local fields = {}
    for i = 1, #entry[2], 2 do fields[entry[2][i]] = entry[2][i+1] end
    return {entry[1], fields.key, fields.kind, tostring(#fields.payload)}
    """.trimIndent(),
)

// KEYS: exact owner lease, generation-specific stream, request key. ARGV starts with owner and TTL.
private val submitCommand = RedisLuaScript(
    """
    if redis.call('GET', KEYS[1]) ~= ARGV[1] or redis.call('GET', KEYS[3]) ~= 'new' then return nil end
    local id = redis.call('XADD', KEYS[2], '*', 'key', KEYS[3], 'kind', ARGV[3], 'payload', ARGV[4])
    redis.call('SET', KEYS[3], id, 'KEEPTTL')
    redis.call('PEXPIRE', KEYS[2], ARGV[2])
    redis.call('PUBLISH', KEYS[2], '1')
    return id
    """.trimIndent(),
)

private val claimCommand = RedisLuaScript(
    """
    if redis.call('GET', KEYS[1]) ~= ARGV[1] then return nil end
    local entry = redis.call('XRANGE', KEYS[2], ARGV[3], ARGV[3])[1]
    if not entry then return nil end
    redis.call('XDEL', KEYS[2], ARGV[3])
    if redis.call('GET', KEYS[3]) ~= ARGV[3] then return nil end
    redis.call('SET', KEYS[3], 'claimed', 'KEEPTTL')
    for i = 1, #entry[2], 2 do
        if entry[2][i] == 'payload' then return entry[2][i+1] end
    end
    return nil
    """.trimIndent(),
)

private val admitCommand = RedisLuaScript(
    """
    if redis.call('GET', KEYS[1]) ~= ARGV[1] then return nil end
    local state = redis.call('GET', KEYS[3])
    if state ~= 'claimed' and state ~= 'running' then return nil end
    return redis.call('SET', KEYS[3], 'running', 'PX', ARGV[2])
    """.trimIndent(),
)

private val readReply = RedisLuaScript(
    """
    local state = redis.call('GET', KEYS[3])
    if not state or string.sub(state, 1, 1) == '{' then return state end
    if redis.call('GET', KEYS[1]) ~= ARGV[1] then
        if state == 'running' then return nil end
        return 'offline'
    end
    if state == 'running' then redis.call('PEXPIRE', KEYS[3], ARGV[2]) end
    return 'pending'
    """.trimIndent(),
)

private val finishCall = RedisLuaScript(
    """
    local state = redis.call('GET', KEYS[3])
    if state ~= 'claimed' and state ~= 'running' then return nil end
    redis.call('SET', KEYS[3], ARGV[3], 'PX', ARGV[2])
    redis.call('PUBLISH', KEYS[3], '1')
    return 'ok'
    """.trimIndent(),
)

private val releaseCall = RedisLuaScript(
    """
    local state = redis.call('GET', KEYS[3])
    redis.call('DEL', KEYS[3])
    if not state or state == 'new' or string.sub(state, 1, 1) == '{' then return nil end
    if state ~= 'claimed' and state ~= 'running' then
        redis.call('XDEL', KEYS[2], state)
    elseif redis.call('GET', KEYS[1]) == ARGV[1] then
        redis.call('PUBLISH', KEYS[2] .. ':cancel', '1')
    end
    return 'ok'
    """.trimIndent(),
)
