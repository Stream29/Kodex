package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.environment.host.CommandClaim
import io.github.stream29.kodex.environment.host.CommandEnqueueResult
import io.github.stream29.kodex.environment.host.CommandFinishResult
import io.github.stream29.kodex.environment.host.CommandPeek
import io.github.stream29.kodex.environment.host.CommandRoute
import io.github.stream29.kodex.environment.host.EnvironmentCommandStore
import io.github.stream29.kodex.environment.host.EnvironmentOwner
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.utils.redis.RedisLuaScript
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.evalLuaScript
import io.lettuce.core.ScriptOutputType
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

internal fun permitKey(key: String): String = "$key:permit"
internal const val AcpPreparationTag: String = "acp-"

internal fun commandStream(prefix: String, owner: EnvironmentOwner, id: EnvironmentId): String =
    "$prefix:cmd:${owner.envOwner.environmentPartition()}:${id.value}:${owner.generation.value}"

public class RedisEnvironmentCommandStore(
    private val redis: SharedRedisClient,
    private val bus: RedisPubSubBus,
    private val owners: RedisEnvironmentOwnerDirectory,
    private val scope: CoroutineScope,
    namespace: String,
    private val replicaId: String,
) : EnvironmentCommandStore {
    init {
        require(replicaId.isNotBlank() && ':' !in replicaId)
    }

    private val prefix = "${namespace.trimEnd(':')}:env"
    private val replyChannelPrefix = "$prefix:reply:"
    private val replyChannel = "$replyChannelPrefix$replicaId"
    private val subscriptionLock = Any()
    private var activeSubscription: ReplySubscription? = null

    private class ReplySubscription {
        val ready = CompletableDeferred<Unit>()
        val busClosed = CompletableDeferred<Unit>()
        val waiters = ConcurrentHashMap<String, Channel<Unit>>()
        var closed = false

        fun onEvent(event: RedisPubSubEvent) {
            when (event) {
                is RedisPubSubEvent.Message -> waiters[event.payload]?.trySend(Unit)
                RedisPubSubEvent.Reconnected -> waiters.values.forEach { it.trySend(Unit) }
            }
        }
    }

    private fun subscription(): ReplySubscription {
        val sub = synchronized(subscriptionLock) {
            activeSubscription?.let { return it }
            ReplySubscription().also { activeSubscription = it }
        }
        // The hub owns the subscription even if the first caller cancels during SUBSCRIBE.
        val job = scope.launch {
            try {
                bus.withSubscription(replyChannel, onEvent = sub::onEvent, onClose = { sub.busClosed.complete(Unit) }) {
                    sub.ready.complete(Unit)
                    try {
                        sub.busClosed.await()
                    } finally {
                        // Wake callers before waiting for wire UNSUBSCRIBE.
                        closeSubscription(sub)
                    }
                }
            } catch (failure: Throwable) {
                closeSubscription(sub)
                if (!sub.ready.completeExceptionally(failure)) throw failure
            }
        }
        // An already cancelled hub can prevent the launch body from running at all.
        job.invokeOnCompletion { failure ->
            if (failure != null) {
                closeSubscription(sub)
                sub.ready.completeExceptionally(failure)
            }
        }
        return sub
    }

    private fun closeSubscription(sub: ReplySubscription) {
        val waiters = synchronized(subscriptionLock) {
            if (sub.closed) return
            sub.closed = true
            if (activeSubscription === sub) activeSubscription = null
            ArrayList(sub.waiters.values).also { sub.waiters.clear() }
        }
        waiters.forEach { it.close() }
    }

    override fun route(id: EnvironmentId, owner: EnvironmentOwner, ttl: Long): CommandRoute = Route(id, owner, ttl)

    internal suspend fun <T> withPreparationReply(
        id: EnvironmentId, owner: EnvironmentOwner, ttl: Long, block: suspend (String, ReceiveChannel<Unit>) -> T,
    ): T = Route(id, owner, ttl).withReply(AcpPreparationTag, block)

    private inner class Route(
        private val id: EnvironmentId,
        private val owner: EnvironmentOwner,
        private val ttl: Long,
    ) : CommandRoute {
        override val stream = commandStream(prefix, owner, id)
        private val replyKeyPrefix = "$stream:reply:"
        private val encodedOwner = Json.encodeToString(owner)

        override suspend fun <T> withCallReply(block: suspend (key: String, wakeups: ReceiveChannel<Unit>) -> T): T =
            withReply("", block)

        suspend fun <T> withReply(tag: String, block: suspend (String, ReceiveChannel<Unit>) -> T): T {
            val sub = subscription()
            sub.ready.await()
            val key = "$replyKeyPrefix$replicaId:$tag${UUID.randomUUID()}"
            val wakeups = Channel<Unit>(Channel.CONFLATED)
            try {
                synchronized(subscriptionLock) {
                    scope.ensureActive()
                    check(!sub.closed && !sub.busClosed.isCompleted) { "Environment reply subscription closed." }
                    sub.waiters[key] = wakeups
                }
                return block(key, wakeups)
            } finally {
                sub.waiters.remove(key, wakeups)
                wakeups.close()
            }
        }

        private suspend fun run(script: RedisLuaScript, key: String, vararg args: String): String? =
            redis.connectStrings().evalLuaScript<String, String, String>(
                script, ScriptOutputType.VALUE, arrayOf(owners.key(id), stream, key, permitKey(key)),
                arrayOf(encodedOwner, ttl.toString(), *args),
            )

        override suspend fun enqueue(key: String, kind: String, payload: String): CommandEnqueueResult {
            if (!owner.permits(currentUser())) return CommandEnqueueResult.NotDispatched
            check(run(reserveCommand, key) == "ok")
            return when (run(submitCommand, key, kind, payload)) {
                "enqueued" -> CommandEnqueueResult.Enqueued
                "offline" -> CommandEnqueueResult.NotDispatched
                else -> CommandEnqueueResult.Unknown
            }
        }

        override suspend fun missing(keys: Array<String>): List<String> {
            if (keys.isEmpty()) return emptyList()
            val pairs = Array(keys.size * 2) { index ->
                val key = keys[index / 2]
                if (index % 2 == 0) key else permitKey(key)
            }
            return redis.connectStrings().evalLuaScript<String, String, List<String>>(
                missingRequests, ScriptOutputType.MULTI, pairs, emptyArray(),
            ).orEmpty()
        }

        override suspend fun peek(): CommandPeek {
            val row = redis.connectStrings().evalLuaScript<String, String, List<String?>>(
                peekCommand, ScriptOutputType.MULTI, arrayOf(owners.key(id), stream), arrayOf(encodedOwner),
            ).orEmpty()
            return when {
                row.size == 1 && row[0] == "lost" -> CommandPeek.LostOwner
                row.size == 1 && row[0] == "empty" -> CommandPeek.Empty
                row.size == 5 && row[0] == "entry" -> {
                    val entryId = checkNotNull(row[1])
                    val key = checkNotNull(row[2])
                    val kind = checkNotNull(row[3])
                    val bytes = checkNotNull(row[4]?.toLongOrNull())
                    check(entryId.isNotEmpty() && key.isNotEmpty() && (kind == "call" || kind == "open") && bytes >= 0) {
                        "Invalid command head for $stream."
                    }
                    CommandPeek.Head(entryId, key, kind, bytes)
                }
                else -> error("Malformed peekCommand reply for $stream: tag=${row.firstOrNull()}, size=${row.size}.")
            }
        }

        override suspend fun claim(key: String, entryId: String): CommandClaim {
            val row = redis.connectStrings().evalLuaScript<String, String, List<String?>>(
                claimCommand, ScriptOutputType.MULTI, arrayOf(owners.key(id), stream, key, permitKey(key)),
                arrayOf(encodedOwner, ttl.toString(), entryId),
            ).orEmpty()
            return when {
                row.size == 1 && row[0] == "lost" -> CommandClaim.LostOwner
                row.size == 1 && row[0] == "skip" -> CommandClaim.Skipped
                row.size == 2 && row[0] == "ok" -> CommandClaim.Claimed(checkNotNull(row[1]))
                else -> error("Malformed claimCommand reply for $stream: tag=${row.firstOrNull()}, size=${row.size}.")
            }
        }

        override suspend fun reply(key: String) = run(readReply, key)
        override suspend fun release(key: String) { run(releaseCall, key) }
        override fun isAcpPreparationKey(key: String): Boolean =
            key.startsWith(replyKeyPrefix) && key.substringAfterLast(':').startsWith(AcpPreparationTag)
        override suspend fun admit(key: String): Boolean {
            if (isAcpPreparationKey(key)) return false
            return run(admitCommand, key) != null
        }
        override suspend fun finish(key: String, reply: String): CommandFinishResult {
            val suffix = if (key.startsWith(replyKeyPrefix)) key.substring(replyKeyPrefix.length) else ""
            val separator = suffix.indexOf(':')
            val result = if (separator > 0 && separator < suffix.lastIndex && separator == suffix.lastIndexOf(':')) {
                val callerReplicaId = suffix.substring(0, separator)
                run(finishCall, key, reply, "$replyChannelPrefix$callerReplicaId", key)
            } else {
                // Older callers subscribe directly to their request key.
                run(finishCall, key, reply, key, "1")
            }
            return when (result) {
                "ok" -> CommandFinishResult.Written
                "already_settled" -> CommandFinishResult.AlreadySettled
                else -> CommandFinishResult.Unconfirmed
            }
        }
    }
}

private val missingRequests = RedisLuaScript(
    """
    local missing = {}
    for i = 1, #KEYS, 2 do
        local state = redis.call('GETRANGE', KEYS[i], 0, 7)
        if state == '' or (state == 'claimed' and redis.call('EXISTS', KEYS[i + 1]) == 0) then
            table.insert(missing, KEYS[i])
        end
    end
    return missing
    """.trimIndent(),
)

private val peekCommand = RedisLuaScript(
    """
    if redis.call('GET', KEYS[1]) ~= ARGV[1] then return {'lost'} end
    local entry = redis.call('XRANGE', KEYS[2], '-', '+', 'COUNT', 1)[1]
    if not entry then return {'empty'} end
    local fields = {}
    for i = 1, #entry[2], 2 do fields[entry[2][i]] = entry[2][i+1] end
    return {'entry', entry[1], fields.key, fields.kind, tostring(#fields.payload)}
    """.trimIndent(),
)

// KEYS: exact owner lease, generation-specific stream, renewable state, single-use permit.
// Only reserve starts the admission deadline. All replicas sharing this stream must enforce it.
internal const val ReserveEnvironmentCommand: String = """
    local function reserve(command, permit, ttl, marker)
        if redis.call('EXISTS', command) == 1 then return nil end
        redis.call('SET', command, 'new', 'PX', ttl)
        redis.call('SET', permit, marker, 'PX', ttl)
        return 'ok'
    end
"""

private val reserveCommand = RedisLuaScript(
    """
    $ReserveEnvironmentCommand
    return reserve(KEYS[3], KEYS[4], ARGV[2], '1')
    """.trimIndent(),
)

// The caller checks the exact lease and its operation-specific permit in the same script.
internal const val SubmitEnvironmentCommand: String = """
    local function submit(stream, command, ttl, kind, payload)
        local id = redis.call('XADD', stream, '*', 'key', command, 'kind', kind, 'payload', payload)
        redis.call('SET', command, id, 'KEEPTTL')
        redis.call('PEXPIRE', stream, ttl)
        redis.call('PUBLISH', stream, '1')
        return 'enqueued'
    end
"""

private val submitCommand = RedisLuaScript(
    """
    $SubmitEnvironmentCommand
    local state = redis.call('GET', KEYS[3])
    if not state then return 'unknown' end
    if state ~= 'new' then return 'enqueued' end
    if redis.call('GET', KEYS[1]) ~= ARGV[1] or redis.call('EXISTS', KEYS[4]) == 0 then
        return 'offline'
    end
    return submit(KEYS[2], KEYS[3], ARGV[2], ARGV[3], ARGV[4])
    """.trimIndent(),
)

private val claimCommand = RedisLuaScript(
    """
    if redis.call('GET', KEYS[1]) ~= ARGV[1] then return {'lost'} end
    local entry = redis.call('XRANGE', KEYS[2], ARGV[3], ARGV[3])[1]
    if not entry then return {'skip'} end
    redis.call('XDEL', KEYS[2], ARGV[3])
    if redis.call('GET', KEYS[3]) ~= ARGV[3] or redis.call('EXISTS', KEYS[4]) == 0 then return {'skip'} end
    redis.call('SET', KEYS[3], 'claimed', 'KEEPTTL')
    for i = 1, #entry[2], 2 do
        if entry[2][i] == 'payload' then return {'ok', entry[2][i+1]} end
    end
    return {'skip'}
    """.trimIndent(),
)

// The caller fences the owner and any additional operation-specific facts in the same script.
internal const val AdmitEnvironmentCommand: String = """
    local function admit(command, permit, state, ttl, marker)
        if state == 'running' then
            redis.call('PEXPIRE', command, ttl)
            return 'running'
        end
        if state ~= 'claimed' or redis.call('GET', permit) ~= marker then return nil end
        redis.call('SET', command, 'running', 'PX', ttl)
        redis.call('DEL', permit)
        return 'first'
    end
"""

private val admitCommand = RedisLuaScript(
    """
    $AdmitEnvironmentCommand
    if redis.call('GET', KEYS[1]) ~= ARGV[1] then return nil end
    return admit(KEYS[3], KEYS[4], redis.call('GET', KEYS[3]), ARGV[2], '1')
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
    if state ~= 'running' and redis.call('EXISTS', KEYS[4]) == 0 then return 'offline' end
    redis.call('PEXPIRE', KEYS[3], ARGV[2])
    return 'pending'
    """.trimIndent(),
)

private val finishCall = RedisLuaScript(
    """
    local state = redis.call('GET', KEYS[3])
    if state and string.sub(state, 1, 1) == '{' then return 'already_settled' end
    if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 'unconfirmed' end
    if state ~= 'claimed' and state ~= 'running' then return 'unconfirmed' end
    redis.call('SET', KEYS[3], ARGV[3], 'PX', ARGV[2])
    redis.call('PUBLISH', ARGV[4], ARGV[5])
    return 'ok'
    """.trimIndent(),
)

private val releaseCall = RedisLuaScript(
    """
    local state = redis.call('GET', KEYS[3])
    redis.call('DEL', KEYS[3], KEYS[4])
    if not state or state == 'new' or string.sub(state, 1, 1) == '{' then return nil end
    if state ~= 'claimed' and state ~= 'running' then
        redis.call('XDEL', KEYS[2], state)
    end
    if redis.call('GET', KEYS[1]) == ARGV[1] then
        redis.call('PUBLISH', KEYS[2] .. ':cancel', '1')
    end
    return 'ok'
    """.trimIndent(),
)
