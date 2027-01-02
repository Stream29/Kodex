package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.environment.host.EnvironmentOwner
import io.github.stream29.kodex.environment.host.EnvironmentOwnerDirectory
import io.github.stream29.kodex.environment.host.HandshakeLockAbortedPrefix
import io.github.stream29.kodex.environment.host.HandshakeLockActivePrefix
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import java.util.Base64
import kotlinx.serialization.json.Json

/** Identifiers may contain Redis separators; encode the complete tagged owner as one component. */
internal fun ResourceOwner.environmentPartition(): String =
    Base64.getUrlEncoder().withoutPadding().encodeToString(Json.encodeToString(this).encodeToByteArray())

/** A lease is routable from the instant it exists. No pre-Welcome state is stored in Redis. */
public class RedisEnvironmentOwnerDirectory(
    private val bus: io.github.stream29.kodex.utils.redis.RedisPubSubBus,
    private val redis: SharedRedisClient,
    namespace: String,
    private val leaseMillis: Long,
) : EnvironmentOwnerDirectory {
    override suspend fun <T> withSubscription(
        channel: String, capacity: Int, block: suspend (kotlinx.coroutines.channels.ReceiveChannel<*>) -> T,
    ): T = bus.withSubscription(channel, capacity, block = block)

    private val prefix = "${namespace.trimEnd(':')}:env:v30"
    override val changes: String = "$prefix:changes"
    internal fun key(id: EnvironmentId): String = "$prefix:owner:${id.value}"
    internal fun handshakeLockKey(id: EnvironmentId): String = "$prefix:handshake-lock:${id.value}"
    override fun takeover(id: EnvironmentId): String = "$prefix:takeover:${id.value}"

    override suspend fun current(id: EnvironmentId): EnvironmentOwner? =
        redis.connectStrings().async().get(key(id)).awaitRedisCancellable()?.let { Json.decodeFromString<EnvironmentOwner>(it) }

    override suspend fun snapshot(ids: List<EnvironmentId>): Map<EnvironmentId, EnvironmentOwner> {
        if (ids.isEmpty()) return emptyMap()
        val entries = redis.connectStrings().async().mget(*ids.map(::key).toTypedArray()).awaitRedisCancellable()
        return buildMap {
            entries.forEachIndexed { index, entry ->
                if (entry.hasValue()) put(ids[index], Json.decodeFromString<EnvironmentOwner>(entry.value))
            }
        }
    }

    override suspend fun signal(channel: String) {
        redis.connectStrings().async().publish(channel, "1").awaitRedisCancellable()
    }

    override suspend fun claim(id: EnvironmentId, owner: EnvironmentOwner): Boolean = mutate(acquireLease, id, owner)

    override suspend fun claimWithHandshakeLock(
        id: EnvironmentId,
        owner: EnvironmentOwner,
        lockToken: String,
    ): Boolean {
        require(lockToken.isNotBlank()) { "Handshake lock token must not be blank." }
        return redis.connectStrings().evalLuaScript<String, String, Long>(
            acquireLeaseWithHandshakeLock,
            ScriptOutputType.INTEGER,
            arrayOf(key(id), handshakeLockKey(id)),
            arrayOf(
                Json.encodeToString(owner),
                leaseMillis.toString(),
                changes,
                takeover(id),
                "$HandshakeLockActivePrefix$lockToken",
            ),
        ) == 1L
    }

    override suspend fun renew(id: EnvironmentId, owner: EnvironmentOwner): Boolean = mutate(renewLease, id, owner)
    override suspend fun release(id: EnvironmentId, owner: EnvironmentOwner): Boolean = mutate(releaseLease, id, owner)

    override suspend fun tryAcquireHandshakeLock(id: EnvironmentId, token: String, ttlMillis: Long): Boolean {
        require(token.isNotBlank()) { "Handshake lock token must not be blank." }
        require(ttlMillis > 0L) { "Handshake lock ttlMillis must be positive: $ttlMillis" }
        return redis.connectStrings().evalLuaScript<String, String, Long>(
            acquireHandshakeLock,
            ScriptOutputType.INTEGER,
            arrayOf(handshakeLockKey(id)),
            arrayOf("$HandshakeLockActivePrefix$token", ttlMillis.toString()),
        ) == 1L
    }

    override suspend fun isHandshakeLockHeld(id: EnvironmentId, token: String): Boolean {
        require(token.isNotBlank()) { "Handshake lock token must not be blank." }
        return redis.connectStrings().evalLuaScript<String, String, Long>(
            checkHandshakeLock,
            ScriptOutputType.INTEGER,
            arrayOf(handshakeLockKey(id)),
            arrayOf("$HandshakeLockActivePrefix$token", "$HandshakeLockAbortedPrefix$token"),
        ) == 1L
    }

    override suspend fun renewHandshakeLock(id: EnvironmentId, token: String, ttlMillis: Long): Boolean {
        require(token.isNotBlank()) { "Handshake lock token must not be blank." }
        require(ttlMillis > 0L) { "Handshake lock ttlMillis must be positive: $ttlMillis" }
        return redis.connectStrings().evalLuaScript<String, String, Long>(
            renewHandshakeLockScript,
            ScriptOutputType.INTEGER,
            arrayOf(handshakeLockKey(id)),
            arrayOf("$HandshakeLockActivePrefix$token", ttlMillis.toString()),
        ) == 1L
    }

    override suspend fun abortHandshakeLock(id: EnvironmentId, token: String, ttlMillis: Long): Boolean {
        require(token.isNotBlank()) { "Handshake lock token must not be blank." }
        require(ttlMillis > 0L) { "Handshake lock ttlMillis must be positive: $ttlMillis" }
        return redis.connectStrings().evalLuaScript<String, String, Long>(
            abortHandshakeLockScript,
            ScriptOutputType.INTEGER,
            arrayOf(handshakeLockKey(id)),
            arrayOf("$HandshakeLockActivePrefix$token", "$HandshakeLockAbortedPrefix$token", ttlMillis.toString()),
        ) == 1L
    }

    override suspend fun renewHandshakeLockForRollback(id: EnvironmentId, token: String, ttlMillis: Long): Boolean {
        require(token.isNotBlank()) { "Handshake lock token must not be blank." }
        require(ttlMillis > 0L) { "Handshake lock ttlMillis must be positive: $ttlMillis" }
        return redis.connectStrings().evalLuaScript<String, String, Long>(
            renewHandshakeLockForRollbackScript,
            ScriptOutputType.INTEGER,
            arrayOf(handshakeLockKey(id)),
            arrayOf("$HandshakeLockActivePrefix$token", "$HandshakeLockAbortedPrefix$token", ttlMillis.toString()),
        ) == 1L
    }

    override suspend fun hasAnyHandshakeLock(id: EnvironmentId): Boolean {
        val existsCount: Long? = redis.connectStrings().async().exists(handshakeLockKey(id)).awaitRedisCancellable()
        return (existsCount ?: 0L) > 0L
    }

    override suspend fun releaseHandshakeLock(id: EnvironmentId, token: String): Boolean {
        require(token.isNotBlank()) { "Handshake lock token must not be blank." }
        return redis.connectStrings().evalLuaScript<String, String, Long>(
            releaseHandshakeLockScript,
            ScriptOutputType.INTEGER,
            arrayOf(handshakeLockKey(id)),
            arrayOf("$HandshakeLockActivePrefix$token", "$HandshakeLockAbortedPrefix$token"),
        ) == 1L
    }

    private suspend fun mutate(script: RedisLuaScript, id: EnvironmentId, owner: EnvironmentOwner): Boolean =
        redis.connectStrings().evalLuaScript<String, String, Long>(
            script, ScriptOutputType.INTEGER, arrayOf(key(id)),
            arrayOf(Json.encodeToString(owner), leaseMillis.toString(), changes, takeover(id)),
        ) == 1L
}

private val acquireLease = RedisLuaScript(
    """
    -- Lua numbers lose adjacent generations above 2^53. Compare canonical decimal strings.
    local function parseGen(raw)
        local gen = string.match(raw, '^{"generation":([1-9][0-9]*),')
        if not gen or #gen > 19 or (#gen == 19 and gen > '9223372036854775807') then return nil end
        return gen
    end
    local newGen = parseGen(ARGV[1])
    if not newGen then return 0 end
    local existing = redis.call('GET', KEYS[1])
    if existing == ARGV[1] then
        redis.call('PEXPIRE', KEYS[1], ARGV[2])
    else
        if existing then
            local oldGen = parseGen(existing)
            if not oldGen or #newGen < #oldGen or (#newGen == #oldGen and newGen <= oldGen) then return 0 end
        end
        redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
    end
    redis.call('PUBLISH', ARGV[3], '1')
    if existing and existing ~= ARGV[1] then redis.call('PUBLISH', ARGV[4], '1') end
    return 1
    """.trimIndent(),
)

private val acquireLeaseWithHandshakeLock = RedisLuaScript(
    """
    -- Atomic write fence (P1-5 C): verify handshake lock token BEFORE any owner read/write or publish.
    if redis.call('GET', KEYS[2]) ~= ARGV[5] then return 0 end
    -- Lua numbers lose adjacent generations above 2^53. Compare canonical decimal strings.
    local function parseGen(raw)
        local gen = string.match(raw, '^{"generation":([1-9][0-9]*),')
        if not gen or #gen > 19 or (#gen == 19 and gen > '9223372036854775807') then return nil end
        return gen
    end
    local newGen = parseGen(ARGV[1])
    if not newGen then return 0 end
    local existing = redis.call('GET', KEYS[1])
    if existing == ARGV[1] then
        redis.call('PEXPIRE', KEYS[1], ARGV[2])
    else
        if existing then
            local oldGen = parseGen(existing)
            if not oldGen or #newGen < #oldGen or (#newGen == #oldGen and newGen <= oldGen) then return 0 end
        end
        redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[2])
    end
    redis.call('PUBLISH', ARGV[3], '1')
    if existing and existing ~= ARGV[1] then redis.call('PUBLISH', ARGV[4], '1') end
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

private val acquireHandshakeLock = RedisLuaScript(
    """
    if redis.call('SET', KEYS[1], ARGV[1], 'NX', 'PX', ARGV[2]) then return 1 else return 0 end
    """.trimIndent(),
)

private val checkHandshakeLock = RedisLuaScript(
    """
    local current = redis.call('GET', KEYS[1])
    if current == ARGV[1] or current == ARGV[2] then return 1 else return 0 end
    """.trimIndent(),
)

private val renewHandshakeLockScript = RedisLuaScript(
    """
    -- Active-only renewal: rejects `aborted:<token>`, expired, or stolen locks.
    if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
    return redis.call('PEXPIRE', KEYS[1], ARGV[2])
    """.trimIndent(),
)

private val abortHandshakeLockScript = RedisLuaScript(
    """
    -- Atomic two-state transition (`P1-5 D2`): `active:<token>` -> `aborted:<token>` (idempotent),
    -- blocking Redis claim while preserving exclusive PG rollback authority.
    local current = redis.call('GET', KEYS[1])
    if current == ARGV[1] or current == ARGV[2] then
        redis.call('SET', KEYS[1], ARGV[2], 'PX', ARGV[3])
        return 1
    else
        return 0
    end
    """.trimIndent(),
)

private val renewHandshakeLockForRollbackScript = RedisLuaScript(
    """
    -- Rollback renewal (`P1-5 C/D2`): accepts `active:<token>` or `aborted:<token>` for this owner only.
    local current = redis.call('GET', KEYS[1])
    if current ~= ARGV[1] and current ~= ARGV[2] then return 0 end
    return redis.call('PEXPIRE', KEYS[1], ARGV[3])
    """.trimIndent(),
)

private val releaseHandshakeLockScript = RedisLuaScript(
    """
    local current = redis.call('GET', KEYS[1])
    if current == ARGV[1] or current == ARGV[2] then return redis.call('DEL', KEYS[1]) else return 0 end
    """.trimIndent(),
)
