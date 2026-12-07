package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpDetachReason
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.Range
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.async.RedisAsyncCommands
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap

/** Lightweight change notification published on `kodex:acp:v1:{sid}:pub`. */
@Serializable
public data class AcpPubSignal(
    public val sessionId: AcpSessionId,
    public val latestSeq: Int,
    public val state: AcpSessionStateValue,
    public val pendingInputCount: Int,
)

/** Hot-state snapshot stored in Redis `kodex:acp:v1:{sid}:state`. */
@Serializable
public data class AcpHotSnapshot(
    public val state: AcpSessionStateValue = AcpSessionStateValue.Detached(AcpDetachReason.NeverAttached),
    public val latestSeq: Int = -1,
    public val environmentId: String? = null,
    public val generation: Long? = null,
    public val bridgeId: String? = null,
    public val updatedAtMs: Long = 0L,
)

public data class AcpCatalogHotState(
    public val snapshot: AcpHotSnapshot?,
    public val queueSize: Int,
    public val pendingInputs: List<QueuedAcpPrompt>,
)

/**
 * Hot-state backing for ACP sessions (`kodex:acp:v1`).
 *
 * Keys:
 * 1. `<prefix>:{sid}:state` (Hash)
 * 2. `<prefix>:{sid}:queue` (List)
 * 3. `<prefix>:{sid}:waiters` (Set of built-in `agentId`)
 * 4. `<prefix>:envgen:<envId>:<gen>` (Set of active `sid`)
 * 5. `<prefix>:{sid}:pub` (Pub/Sub via [RedisPubSubBus])
 * 6. `<prefix>:turn_leases` (expiry ZSET) and `<prefix>:turn_lease_owners` (turn IDs)
 * 7. `<prefix>:active-text:<textKey>` (accumulated live text)
 */
public interface AcpHotStateBacking {
    public suspend fun getSnapshot(sessionId: AcpSessionId): AcpHotSnapshot?

    /** Reads each requested ID's snapshot, queue length and queued inputs, even if the snapshot is absent. */
    public suspend fun readCatalogHotStates(sessionIds: List<AcpSessionId>): Map<AcpSessionId, AcpCatalogHotState>

    /** Single-flight CAS: `Detached` (or absent) -> `Attaching`. Returns true iff this caller won. */
    public suspend fun tryBeginAttach(
        sessionId: AcpSessionId,
        environmentId: String,
        generation: Long,
        bridgeId: String,
        latestSeq: Int,
    ): Boolean

    /** Atomically updates `:state`, optionally clears `:queue`, updates `:envgen`, and publishes `:pub`. */
    public suspend fun commitState(
        sessionId: AcpSessionId,
        snapshot: AcpHotSnapshot,
        clearQueue: Boolean = false,
        expireAfterDetachMs: Long? = null,
    ): Int

    public suspend fun enqueuePrompt(sessionId: AcpSessionId, prompt: QueuedAcpPrompt): Int

    /** Append to the existing FIFO and leave proof of insertion even if the queue is later cleared. */
    public suspend fun enqueueSubmitPrompt(sessionId: AcpSessionId, prompt: QueuedAcpPrompt, deadlineMs: Long): Boolean
    /** Resolve a lost enqueue acknowledgement and revoke a potentially late enqueue. */
    public suspend fun settleSubmitEnqueue(sessionId: AcpSessionId, messageId: String): Boolean
    /** Atomically records the schedule receipt and enqueues the input, at most once. */
    public suspend fun enqueueSchedulePrompt(sessionId: AcpSessionId, receipt: String, prompt: QueuedAcpPrompt): Boolean
    public suspend fun hasScheduleReceipt(sessionId: AcpSessionId, receipt: String): Boolean
    public suspend fun clearScheduleReceipt(sessionId: AcpSessionId, receipt: String)
    public suspend fun peekNextPrompt(sessionId: AcpSessionId): QueuedAcpPrompt?
    public suspend fun popNextPrompt(sessionId: AcpSessionId): QueuedAcpPrompt?
    public suspend fun queueSize(sessionId: AcpSessionId): Int
    public suspend fun pendingInputs(sessionId: AcpSessionId): List<QueuedAcpPrompt>
    public suspend fun clearQueue(sessionId: AcpSessionId)

    public suspend fun addWaiter(sessionId: AcpSessionId, agentId: Int)
    public suspend fun drainWaiters(sessionId: AcpSessionId): Set<Int>

    /** Marks matching sessions as disconnected without discarding queued input. */
    public suspend fun markEnvGenDisconnected(environmentId: String, generation: Long, bridgeId: String? = null): List<AcpSessionId>

    public fun subscribe(sessionId: AcpSessionId): Flow<AcpPubSignal>

    public suspend fun acquireTurnLease(sessionId: AcpSessionId, turnId: String, ttlMs: Long): Boolean
    public suspend fun renewTurnLease(sessionId: AcpSessionId, turnId: String, ttlMs: Long): Boolean
    public suspend fun releaseTurnLease(sessionId: AcpSessionId, turnId: String)
    public suspend fun listExpiredTurnLeases(nowEpochMs: Long): List<AcpSessionId>

    /** Rechecks expiry before removing a lease returned by a sweep. */
    public suspend fun removeExpiredTurnLease(sessionId: AcpSessionId, nowEpochMs: Long): Boolean

    public suspend fun appendActiveText(textKey: String, chunk: String)
    public suspend fun clearActiveText(textKey: String)
    public fun followActiveText(textKey: String): Flow<String>
}

public const val DefaultAcpRedisKeyPrefix: String = "kodex:acp:v1"
public const val DefaultAcpDetachedTtlMillis: Long = 600_000L
private const val AcpCatalogRedisBatchSize = 128

/** Redis implementation of [AcpHotStateBacking] sharing [SharedRedisClient] and [RedisPubSubBus]. */
public class RedisAcpHotStateBacking(
    private val sharedClient: SharedRedisClient,
    rawPrefix: String = DefaultAcpRedisKeyPrefix,
    private val pubSub: RedisPubSubBus = RedisPubSubBus(sharedClient),
) : AcpHotStateBacking, AutoCloseable {
    private val prefix = rawPrefix.trimEnd(':')
    private val connMutex = Mutex()
    @Volatile
    private var stringConnection: StatefulRedisConnection<String, String>? = null

    private fun stateKey(sid: AcpSessionId): String = "$prefix:{${sid.value}}:state"
    private fun queueKey(sid: AcpSessionId): String = "$prefix:{${sid.value}}:queue"
    private fun scheduleReceiptsKey(sid: AcpSessionId): String = "$prefix:{${sid.value}}:schedule-receipts"
    private fun submitEnqueueKey(sid: AcpSessionId, messageId: String): String =
        "$prefix:{${sid.value}}:submit-enqueued:$messageId"
    private fun waitersKey(sid: AcpSessionId): String = "$prefix:{${sid.value}}:waiters"
    private fun envGenKey(envId: String, gen: Long): String = "$prefix:envgen:$envId:$gen"
    private fun pubChannel(sid: AcpSessionId): String = "$prefix:{${sid.value}}:pub"
    private val leaseKeys = arrayOf("$prefix:turn_leases", "$prefix:turn_lease_owners")
    private fun textKey(key: String) = "$prefix:active-text:$key"
    private val activeText = AcpActiveText(
        read = { cmd().get(textKey(it)).await() },
        append = { key, chunk ->
            cmd().eval<Long>(
                "redis.call('APPEND', KEYS[1], ARGV[1]); return redis.call('PEXPIRE', KEYS[1], ARGV[2])",
                ScriptOutputType.INTEGER, arrayOf(textKey(key)), chunk, DefaultAcpDetachedTtlMillis.toString(),
            ).await()
        },
        clear = { cmd().del(textKey(it)).await() },
    )

    private suspend fun cmd(): RedisAsyncCommands<String, String> {
        val existing = stringConnection
        if (existing != null && existing.isOpen) return existing.async()
        return connMutex.withLock {
            val current = stringConnection
            if (current != null && current.isOpen) {
                current.async()
            } else {
                val created = sharedClient.connectStrings()
                stringConnection = created
                created.async()
            }
        }
    }

    override fun close() {
        stringConnection?.let { conn ->
            stringConnection = null
            runCatching { conn.closeAsync() }
        }
    }

    override suspend fun getSnapshot(sessionId: AcpSessionId): AcpHotSnapshot? =
        decodeSnapshot(cmd().hgetall(stateKey(sessionId)).await())

    override suspend fun readCatalogHotStates(sessionIds: List<AcpSessionId>): Map<AcpSessionId, AcpCatalogHotState> {
        if (sessionIds.isEmpty()) return emptyMap()
        val commands = cmd()
        return buildMap(sessionIds.size) {
            for (batch in sessionIds.asSequence().chunked(AcpCatalogRedisBatchSize)) {
                val pending = batch.map { id ->
                    val queue = queueKey(id)
                    id to Triple(commands.hgetall(stateKey(id)), commands.llen(queue), commands.lrange(queue, 0, -1))
                }
                for ((id, reads) in pending) {
                    val (snapshot, queueSize, inputs) = reads
                    put(id, AcpCatalogHotState(
                        decodeSnapshot(snapshot.await()), queueSize.await().toInt(), decodePendingInputs(inputs.await()),
                    ))
                }
            }
        }
    }

    private fun decodeSnapshot(map: Map<String, String>?): AcpHotSnapshot? {
        if (map.isNullOrEmpty()) return null
        val stateJson = map["state_json"] ?: return null
        val state = runCatching { AcpContractJson.decodeFromString(AcpSessionStateValue.serializer(), stateJson) }.getOrNull()
            ?: return null
        return AcpHotSnapshot(
            state = state,
            latestSeq = map["latest_seq"]?.toIntOrNull() ?: -1,
            environmentId = map["environment_id"]?.takeIf { it.isNotEmpty() },
            generation = map["generation"]?.toLongOrNull(),
            bridgeId = map["bridge_id"]?.takeIf { it.isNotEmpty() },
            updatedAtMs = map["updated_at_ms"]?.toLongOrNull() ?: 0L,
        )
    }

    override suspend fun tryBeginAttach(
        sessionId: AcpSessionId,
        environmentId: String,
        generation: Long,
        bridgeId: String,
        latestSeq: Int,
    ): Boolean {
        val attachingJson = AcpContractJson.encodeToString(AcpSessionStateValue.serializer(), AcpSessionStateValue.Attaching)
        val nowMs = System.currentTimeMillis().toString()
        val won = cmd().eval<Long>(
            LUA_TRY_BEGIN_ATTACH,
            ScriptOutputType.INTEGER,
            arrayOf(stateKey(sessionId)),
            attachingJson,
            environmentId,
            generation.toString(),
            bridgeId,
            latestSeq.toString(),
            nowMs,
        ).await() == 1L
        if (won) {
            cmd().sadd(envGenKey(environmentId, generation), sessionId.value.toString()).await()
            val qLen = queueSize(sessionId)
            publishSignal(sessionId, latestSeq, AcpSessionStateValue.Attaching, qLen)
        }
        return won
    }

    override suspend fun commitState(
        sessionId: AcpSessionId,
        snapshot: AcpHotSnapshot,
        clearQueue: Boolean,
        expireAfterDetachMs: Long?,
    ): Int {
        val stateJson = AcpContractJson.encodeToString(AcpSessionStateValue.serializer(), snapshot.state)
        val isDetached = snapshot.state is AcpSessionStateValue.Detached
        val ttlMs = if (isDetached) (expireAfterDetachMs ?: DefaultAcpDetachedTtlMillis) else 0L
        val qLen = cmd().eval<Long>(
            LUA_COMMIT_STATE,
            ScriptOutputType.INTEGER,
            arrayOf(stateKey(sessionId), queueKey(sessionId)),
            stateJson,
            snapshot.latestSeq.toString(),
            snapshot.environmentId.orEmpty(),
            snapshot.generation?.toString().orEmpty(),
            snapshot.bridgeId.orEmpty(),
            System.currentTimeMillis().toString(),
            if (clearQueue) "1" else "0",
            ttlMs.toString(),
        ).await().toInt()

        val envId = snapshot.environmentId
        val gen = snapshot.generation
        if (envId != null && gen != null) {
            if (isDetached) {
                cmd().srem(envGenKey(envId, gen), sessionId.value.toString()).await()
            } else {
                cmd().sadd(envGenKey(envId, gen), sessionId.value.toString()).await()
            }
        }
        publishSignal(sessionId, snapshot.latestSeq, snapshot.state, qLen)
        return qLen
    }

    override suspend fun enqueuePrompt(sessionId: AcpSessionId, prompt: QueuedAcpPrompt): Int {
        val raw = AcpContractJson.encodeToString(QueuedAcpPrompt.serializer(), prompt)
        val newSize = cmd().rpush(queueKey(sessionId), raw).await().toInt()
        val snap = getSnapshot(sessionId)
        if (snap != null) {
            publishSignal(sessionId, snap.latestSeq, snap.state, newSize)
        }
        return newSize
    }

    override suspend fun enqueueSchedulePrompt(sessionId: AcpSessionId, receipt: String, prompt: QueuedAcpPrompt): Boolean {
        val raw = AcpContractJson.encodeToString(QueuedAcpPrompt.serializer(), prompt)
        val size = cmd().eval<Long>(
            """
            if redis.call('SADD', KEYS[1], ARGV[1]) == 0 then return 0 end
            return redis.call('RPUSH', KEYS[2], ARGV[2])
            """.trimIndent(),
            ScriptOutputType.INTEGER, arrayOf(scheduleReceiptsKey(sessionId), queueKey(sessionId)), receipt, raw,
        ).await().toInt()
        if (size == 0) return false
        getSnapshot(sessionId)?.let { publishSignal(sessionId, it.latestSeq, it.state, size) }
        return true
    }

    override suspend fun enqueueSubmitPrompt(sessionId: AcpSessionId, prompt: QueuedAcpPrompt, deadlineMs: Long): Boolean {
        val raw = AcpContractJson.encodeToString(QueuedAcpPrompt.serializer(), prompt)
        return cmd().eval<Long>(
            """
            local proof = redis.call('GET', KEYS[1])
            if proof then return tonumber(proof) end
            local now = redis.call('TIME')
            if tonumber(now[1]) * 1000 + tonumber(now[2]) / 1000 >= tonumber(ARGV[3]) then return 0 end
            redis.call('RPUSH', KEYS[2], ARGV[1])
            redis.call('PSETEX', KEYS[1], ARGV[2], '1')
            return 1
            """.trimIndent(),
            ScriptOutputType.INTEGER,
            arrayOf(submitEnqueueKey(sessionId, prompt.messageId), queueKey(sessionId)),
            raw, SubmitRetentionMs.toString(), deadlineMs.toString(),
        ).await() == 1L
    }

    override suspend fun settleSubmitEnqueue(sessionId: AcpSessionId, messageId: String): Boolean =
        cmd().eval<Long>(
            """
            local proof = redis.call('GET', KEYS[1])
            if proof then return tonumber(proof) end
            redis.call('PSETEX', KEYS[1], ARGV[1], '0')
            return 0
            """.trimIndent(),
            ScriptOutputType.INTEGER, arrayOf(submitEnqueueKey(sessionId, messageId)), SubmitRetentionMs.toString(),
        ).await() == 1L

    override suspend fun hasScheduleReceipt(sessionId: AcpSessionId, receipt: String): Boolean =
        cmd().sismember(scheduleReceiptsKey(sessionId), receipt).await()

    override suspend fun clearScheduleReceipt(sessionId: AcpSessionId, receipt: String) {
        cmd().srem(scheduleReceiptsKey(sessionId), receipt).await()
    }

    override suspend fun popNextPrompt(sessionId: AcpSessionId): QueuedAcpPrompt? {
        val raw = cmd().lpop(queueKey(sessionId)).await() ?: return null
        return runCatching { AcpContractJson.decodeFromString(QueuedAcpPrompt.serializer(), raw) }.getOrNull()
    }

    override suspend fun peekNextPrompt(sessionId: AcpSessionId): QueuedAcpPrompt? =
        cmd().lindex(queueKey(sessionId), 0).await()?.let {
            AcpContractJson.decodeFromString(QueuedAcpPrompt.serializer(), it)
        }

    override suspend fun queueSize(sessionId: AcpSessionId): Int =
        cmd().llen(queueKey(sessionId)).await().toInt()

    override suspend fun pendingInputs(sessionId: AcpSessionId): List<QueuedAcpPrompt> =
        decodePendingInputs(cmd().lrange(queueKey(sessionId), 0, -1).await())

    private fun decodePendingInputs(raw: List<String>): List<QueuedAcpPrompt> =
        raw.map { AcpContractJson.decodeFromString(QueuedAcpPrompt.serializer(), it) }

    override suspend fun clearQueue(sessionId: AcpSessionId) {
        cmd().del(queueKey(sessionId)).await()
    }

    override suspend fun addWaiter(sessionId: AcpSessionId, agentId: Int) {
        cmd().sadd(waitersKey(sessionId), agentId.toString()).await()
    }

    override suspend fun drainWaiters(sessionId: AcpSessionId): Set<Int> {
        val key = waitersKey(sessionId)
        val members = cmd().smembers(key).await().orEmpty()
        if (members.isNotEmpty()) {
            cmd().del(key).await()
        }
        return members.mapNotNull { it.toIntOrNull() }.toSet()
    }

    override suspend fun markEnvGenDisconnected(environmentId: String, generation: Long, bridgeId: String?): List<AcpSessionId> {
        val egKey = envGenKey(environmentId, generation)
        val members = cmd().smembers(egKey).await().orEmpty()
        if (members.isEmpty()) return emptyList()
        val disconnected = mutableListOf<AcpSessionId>()
        for (member in members) {
            val id = member.toIntOrNull()?.takeIf { it >= 1 }?.let(::AcpSessionId) ?: continue
            val current = getSnapshot(id)
            if (current?.bridgeId == null || current.generation != generation || current.environmentId != environmentId ||
                (bridgeId != null && current.bridgeId != bridgeId)
            ) continue
            cmd().srem(egKey, member).await()
            commitState(
                sessionId = id,
                snapshot = AcpHotSnapshot(
                    state = AcpSessionStateValue.Detached(AcpDetachReason.Disconnected),
                    latestSeq = current.latestSeq,
                    environmentId = environmentId,
                    generation = generation,
                    bridgeId = null,
                ),
                expireAfterDetachMs = DefaultAcpDetachedTtlMillis,
            )
            disconnected += id
        }
        return disconnected
    }

    override fun subscribe(sessionId: AcpSessionId): Flow<AcpPubSignal> = channelFlow {
        pubSub.withSubscription(pubChannel(sessionId)) { events ->
            for (event in events) {
                when (event) {
                    is RedisPubSubEvent.Message -> {
                        val decoded = runCatching {
                            AcpContractJson.decodeFromString(AcpPubSignal.serializer(), event.payload)
                        }.getOrNull()
                        if (decoded != null) send(decoded)
                    }
                    RedisPubSubEvent.Reconnected -> {
                        val snap = getSnapshot(sessionId)
                        if (snap != null) {
                            send(AcpPubSignal(sessionId, snap.latestSeq, snap.state, queueSize(sessionId)))
                        }
                    }
                }
            }
        }
    }

    override suspend fun acquireTurnLease(sessionId: AcpSessionId, turnId: String, ttlMs: Long): Boolean =
        changeLease("acquire", sessionId, turnId, ttlMs)

    override suspend fun renewTurnLease(sessionId: AcpSessionId, turnId: String, ttlMs: Long): Boolean =
        changeLease("renew", sessionId, turnId, ttlMs)

    override suspend fun releaseTurnLease(sessionId: AcpSessionId, turnId: String) {
        changeLease("release", sessionId, turnId)
    }

    override suspend fun listExpiredTurnLeases(nowEpochMs: Long): List<AcpSessionId> =
        cmd().zrangebyscore(leaseKeys[0], Range.create(0.0, nowEpochMs.toDouble())).await()
            .map { AcpSessionId(it.toInt()) }

    override suspend fun removeExpiredTurnLease(sessionId: AcpSessionId, nowEpochMs: Long): Boolean =
        changeLease("expire", sessionId, "", now = nowEpochMs)

    private suspend fun changeLease(
        operation: String, sessionId: AcpSessionId, turnId: String, ttlMs: Long = 0L,
        now: Long = System.currentTimeMillis(),
    ): Boolean = cmd().eval<Long>(
        LUA_CHANGE_LEASE, ScriptOutputType.INTEGER, leaseKeys,
        operation, sessionId.value.toString(), turnId, now.toString(), (now + ttlMs).toString(),
    ).await() == 1L

    override suspend fun appendActiveText(textKey: String, chunk: String): Unit = activeText.write(textKey, chunk)
    override suspend fun clearActiveText(textKey: String): Unit = activeText.finish(textKey)
    override fun followActiveText(textKey: String): Flow<String> = activeText.follow(textKey)

    private suspend fun publishSignal(
        sessionId: AcpSessionId,
        latestSeq: Int,
        state: AcpSessionStateValue,
        pendingInputCount: Int,
    ) {
        val encoded = AcpContractJson.encodeToString(
            AcpPubSignal.serializer(),
            AcpPubSignal(sessionId, latestSeq, state, pendingInputCount),
        )
        cmd().publish(pubChannel(sessionId), encoded).await()
    }

    private companion object {
        private val LUA_CHANGE_LEASE = """
            local op, sid, turn = ARGV[1], ARGV[2], ARGV[3]
            local expiry = tonumber(redis.call('ZSCORE', KEYS[1], sid))
            local live = expiry and expiry > tonumber(ARGV[4])
            if op == 'acquire' then
                if live then return 0 end
            elseif op == 'expire' then
                if not expiry or live then return 0 end
            elseif redis.call('HGET', KEYS[2], sid) ~= turn then
                return 0
            elseif op == 'renew' and not live then
                return 0
            end
            if op == 'acquire' or op == 'renew' then
                redis.call('HSET', KEYS[2], sid, turn)
                redis.call('ZADD', KEYS[1], ARGV[5], sid)
            else
                redis.call('HDEL', KEYS[2], sid)
                redis.call('ZREM', KEYS[1], sid)
            end
            return 1
        """.trimIndent()

        private val LUA_TRY_BEGIN_ATTACH: String = """
            local cur = redis.call('HGET', KEYS[1], 'state_json')
            if cur and not string.find(cur, '"detached"', 1, true) then
                return 0
            end
            redis.call('HSET', KEYS[1],
                'state_json', ARGV[1],
                'environment_id', ARGV[2],
                'generation', ARGV[3],
                'bridge_id', ARGV[4],
                'latest_seq', ARGV[5],
                'updated_at_ms', ARGV[6]
            )
            redis.call('PERSIST', KEYS[1])
            return 1
        """.trimIndent()

        private val LUA_COMMIT_STATE: String = """
            redis.call('HSET', KEYS[1],
                'state_json', ARGV[1],
                'latest_seq', ARGV[2],
                'environment_id', ARGV[3],
                'generation', ARGV[4],
                'bridge_id', ARGV[5],
                'updated_at_ms', ARGV[6]
            )
            if ARGV[7] == '1' then
                redis.call('DEL', KEYS[2])
            end
            local ttl = tonumber(ARGV[8])
            if ttl and ttl > 0 then
                redis.call('PEXPIRE', KEYS[1], ttl)
            else
                redis.call('PERSIST', KEYS[1])
            end
            return redis.call('LLEN', KEYS[2])
        """.trimIndent()
    }
}

/** In-memory implementation of [AcpHotStateBacking]. */
public class InMemoryAcpHotStateBacking : AcpHotStateBacking {
    private val mutex = Mutex()
    private val states = linkedMapOf<AcpSessionId, AcpHotSnapshot>()
    private val queues = linkedMapOf<AcpSessionId, ArrayDeque<QueuedAcpPrompt>>()
    private val waiters = linkedMapOf<AcpSessionId, MutableSet<Int>>()
    private val envGens = linkedMapOf<Pair<String, Long>, MutableSet<AcpSessionId>>()
    private val pubFlow = MutableSharedFlow<AcpPubSignal>(extraBufferCapacity = 256)
    private data class TurnLease(val turnId: String, val expiresAtMs: Long)
    private val leases = mutableMapOf<AcpSessionId, TurnLease>()
    private val text = ConcurrentHashMap<String, StringBuilder>()
    private val activeText = AcpActiveText(
        read = { text[it]?.toString() },
        append = { key, chunk -> text.computeIfAbsent(key) { StringBuilder() }.append(chunk) },
        clear = { text.remove(it) },
    )

    override suspend fun getSnapshot(sessionId: AcpSessionId): AcpHotSnapshot? = mutex.withLock {
        states[sessionId]
    }

    override suspend fun readCatalogHotStates(sessionIds: List<AcpSessionId>): Map<AcpSessionId, AcpCatalogHotState> =
        mutex.withLock {
            sessionIds.associateWith { id ->
                val inputs = queues[id]?.toList().orEmpty()
                AcpCatalogHotState(states[id], inputs.size, inputs)
            }
        }

    override suspend fun tryBeginAttach(
        sessionId: AcpSessionId,
        environmentId: String,
        generation: Long,
        bridgeId: String,
        latestSeq: Int,
    ): Boolean {
        val qLen = mutex.withLock {
            val cur = states[sessionId]?.state
            if (cur != null && cur !is AcpSessionStateValue.Detached) return false
            states[sessionId] = AcpHotSnapshot(
                state = AcpSessionStateValue.Attaching,
                latestSeq = latestSeq,
                environmentId = environmentId,
                generation = generation,
                bridgeId = bridgeId,
                updatedAtMs = System.currentTimeMillis(),
            )
            envGens.getOrPut(environmentId to generation) { linkedSetOf() }.add(sessionId)
            queues[sessionId]?.size ?: 0
        }
        pubFlow.tryEmit(AcpPubSignal(sessionId, latestSeq, AcpSessionStateValue.Attaching, qLen))
        return true
    }

    override suspend fun commitState(
        sessionId: AcpSessionId,
        snapshot: AcpHotSnapshot,
        clearQueue: Boolean,
        expireAfterDetachMs: Long?,
    ): Int {
        val isDetached = snapshot.state is AcpSessionStateValue.Detached
        val qLen = mutex.withLock {
            states[sessionId] = snapshot.copy(updatedAtMs = System.currentTimeMillis())
            if (clearQueue) {
                queues.remove(sessionId)
            }
            val envId = snapshot.environmentId
            val gen = snapshot.generation
            if (envId != null && gen != null) {
                if (isDetached) {
                    envGens[envId to gen]?.remove(sessionId)
                } else {
                    envGens.getOrPut(envId to gen) { linkedSetOf() }.add(sessionId)
                }
            }
            queues[sessionId]?.size ?: 0
        }
        pubFlow.tryEmit(AcpPubSignal(sessionId, snapshot.latestSeq, snapshot.state, qLen))
        return qLen
    }

    override suspend fun enqueuePrompt(sessionId: AcpSessionId, prompt: QueuedAcpPrompt): Int {
        val (size, snap) = mutex.withLock {
            val q = queues.getOrPut(sessionId) { ArrayDeque() }
            q.addLast(prompt)
            q.size to states[sessionId]
        }
        if (snap != null) {
            pubFlow.tryEmit(AcpPubSignal(sessionId, snap.latestSeq, snap.state, size))
        }
        return size
    }

    private val scheduleReceipts = mutableSetOf<Pair<AcpSessionId, String>>()
    private data class SubmitEnqueueProof(val enqueued: Boolean, val expiresAtMs: Long)
    private val submitEnqueueProofs = mutableMapOf<Pair<AcpSessionId, String>, SubmitEnqueueProof>()

    override suspend fun enqueueSubmitPrompt(sessionId: AcpSessionId, prompt: QueuedAcpPrompt, deadlineMs: Long): Boolean =
        mutex.withLock {
            val now = System.currentTimeMillis()
            submitEnqueueProofs.values.removeAll { it.expiresAtMs <= now }
            val key = sessionId to prompt.messageId
            submitEnqueueProofs[key]?.let { return@withLock it.enqueued }
            if (now >= deadlineMs) return@withLock false
            queues.getOrPut(sessionId) { ArrayDeque() }.addLast(prompt)
            submitEnqueueProofs[key] = SubmitEnqueueProof(enqueued = true, expiresAtMs = now + SubmitRetentionMs)
            true
        }

    override suspend fun settleSubmitEnqueue(sessionId: AcpSessionId, messageId: String): Boolean = mutex.withLock {
        val now = System.currentTimeMillis()
        submitEnqueueProofs.values.removeAll { it.expiresAtMs <= now }
        submitEnqueueProofs.getOrPut(sessionId to messageId) { SubmitEnqueueProof(false, now + SubmitRetentionMs) }.enqueued
    }

    override suspend fun enqueueSchedulePrompt(sessionId: AcpSessionId, receipt: String, prompt: QueuedAcpPrompt): Boolean {
        val (size, snap) = mutex.withLock {
            if (!scheduleReceipts.add(sessionId to receipt)) return false
            val queue = queues.getOrPut(sessionId) { ArrayDeque() }
            queue.addLast(prompt)
            queue.size to states[sessionId]
        }
        snap?.let { pubFlow.tryEmit(AcpPubSignal(sessionId, it.latestSeq, it.state, size)) }
        return true
    }

    override suspend fun hasScheduleReceipt(sessionId: AcpSessionId, receipt: String): Boolean =
        mutex.withLock { sessionId to receipt in scheduleReceipts }

    override suspend fun clearScheduleReceipt(sessionId: AcpSessionId, receipt: String) {
        mutex.withLock { scheduleReceipts.remove(sessionId to receipt) }
    }

    override suspend fun popNextPrompt(sessionId: AcpSessionId): QueuedAcpPrompt? = mutex.withLock {
        val queue = queues[sessionId] ?: return@withLock null
        queue.removeFirstOrNull().also { if (queue.isEmpty()) queues.remove(sessionId) }
    }

    override suspend fun peekNextPrompt(sessionId: AcpSessionId): QueuedAcpPrompt? = mutex.withLock {
        queues[sessionId]?.firstOrNull()
    }

    override suspend fun queueSize(sessionId: AcpSessionId): Int = mutex.withLock {
        queues[sessionId]?.size ?: 0
    }

    override suspend fun pendingInputs(sessionId: AcpSessionId): List<QueuedAcpPrompt> = mutex.withLock {
        queues[sessionId]?.toList().orEmpty()
    }

    override suspend fun clearQueue(sessionId: AcpSessionId) {
        mutex.withLock { queues.remove(sessionId) }
    }

    override suspend fun addWaiter(sessionId: AcpSessionId, agentId: Int) {
        mutex.withLock { waiters.getOrPut(sessionId) { linkedSetOf() }.add(agentId) }
    }

    override suspend fun drainWaiters(sessionId: AcpSessionId): Set<Int> = mutex.withLock {
        waiters.remove(sessionId)?.toSet() ?: emptySet()
    }

    override suspend fun markEnvGenDisconnected(environmentId: String, generation: Long, bridgeId: String?): List<AcpSessionId> {
        val affected = mutex.withLock {
            val key = environmentId to generation
            val members = envGens[key] ?: return@withLock emptyList()
            val matching = members.filter { id ->
                val state = states[id]
                state?.bridgeId != null && state.environmentId == environmentId && state.generation == generation &&
                    (bridgeId == null || state.bridgeId == bridgeId)
            }
            members.removeAll(matching.toSet())
            if (members.isEmpty()) envGens.remove(key)
            matching
        }
        for (sid in affected) {
            val cur = getSnapshot(sid)
            commitState(
                sessionId = sid,
                snapshot = AcpHotSnapshot(
                    state = AcpSessionStateValue.Detached(AcpDetachReason.Disconnected),
                    latestSeq = cur?.latestSeq ?: -1,
                    environmentId = environmentId,
                    generation = generation,
                    bridgeId = null,
                ),
            )
        }
        return affected
    }

    override fun subscribe(sessionId: AcpSessionId): Flow<AcpPubSignal> =
        pubFlow.filter { it.sessionId == sessionId }

    override suspend fun acquireTurnLease(sessionId: AcpSessionId, turnId: String, ttlMs: Long): Boolean = mutex.withLock {
        val now = System.currentTimeMillis()
        if (leases[sessionId]?.expiresAtMs?.let { it > now } == true) return@withLock false
        leases[sessionId] = TurnLease(turnId, now + ttlMs)
        true
    }

    override suspend fun renewTurnLease(sessionId: AcpSessionId, turnId: String, ttlMs: Long): Boolean = mutex.withLock {
        val now = System.currentTimeMillis()
        val lease = leases[sessionId] ?: return@withLock false
        if (lease.turnId != turnId || lease.expiresAtMs <= now) return@withLock false
        leases[sessionId] = lease.copy(expiresAtMs = now + ttlMs)
        true
    }

    override suspend fun releaseTurnLease(sessionId: AcpSessionId, turnId: String) {
        mutex.withLock { if (leases[sessionId]?.turnId == turnId) leases.remove(sessionId) }
    }

    override suspend fun listExpiredTurnLeases(nowEpochMs: Long): List<AcpSessionId> = mutex.withLock {
        leases.filterValues { it.expiresAtMs <= nowEpochMs }.keys.toList()
    }

    override suspend fun removeExpiredTurnLease(sessionId: AcpSessionId, nowEpochMs: Long): Boolean = mutex.withLock {
        if (leases[sessionId]?.expiresAtMs?.let { it <= nowEpochMs } != true) return@withLock false
        leases.remove(sessionId)
        true
    }

    override suspend fun appendActiveText(textKey: String, chunk: String): Unit = activeText.write(textKey, chunk)
    override suspend fun clearActiveText(textKey: String): Unit = activeText.finish(textKey)
    override fun followActiveText(textKey: String): Flow<String> = activeText.follow(textKey)
}
