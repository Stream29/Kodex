package io.github.stream29.kodex.acp.backend

import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.acp.contract.AcpDetachReason
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.acp.contract.AcpPromptPart
import io.github.stream29.kodex.acp.contract.QueuedAcpPrompt
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.RedisPubSubEvent
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.lettuce.core.ScriptOutputType
import io.lettuce.core.Range
import io.lettuce.core.ZAddArgs
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.async.RedisAsyncCommands
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.future.await
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import java.util.concurrent.ConcurrentHashMap

/** Hot-state snapshot stored in Redis `kodex:acp:v1:{sid}:state-v2`. */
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

@Serializable
public sealed interface AcpControl {
    public val commandId: String
    public val createdAtMs: Long

    @Serializable
    @SerialName("prompt")
    public data class Prompt(
        override val commandId: String,
        public val parts: List<AcpPromptPart>,
        override val createdAtMs: Long,
    ) : AcpControl

    @Serializable
    @SerialName("schedule_prompt")
    public data class SchedulePrompt(
        override val commandId: String,
        public val receiptKey: String,
        public val scheduleId: Long,
        public val parts: List<AcpPromptPart>,
        override val createdAtMs: Long,
    ) : AcpControl

    @Serializable
    @SerialName("resume")
    public data class Resume(override val commandId: String, override val createdAtMs: Long) : AcpControl
}

/** Retains the exact Redis bytes for the dispatch CAS. */
public data class AcpControlEnvelope(public val raw: String, public val control: AcpControl)

public data class AcpInflightControl(
    public val envelope: AcpControlEnvelope,
    public val turnId: String,
    public val bridgeId: String,
    public val afterSeq: Int = -1,
)

private fun decodeControl(raw: String): AcpControlEnvelope =
    AcpControlEnvelope(raw, AcpContractJson.decodeFromString(AcpControl.serializer(), raw))

private fun AcpControl.pendingInput(): QueuedAcpPrompt? = when (this) {
    is AcpControl.Prompt -> QueuedAcpPrompt(commandId, parts, createdAtMs)
    is AcpControl.SchedulePrompt -> QueuedAcpPrompt(commandId, parts, createdAtMs)
    is AcpControl.Resume -> null
}

private fun AcpControl.validate() {
    require(commandId.isNotBlank())
    when (this) {
        is AcpControl.Prompt -> require(parts.isNotEmpty())
        is AcpControl.SchedulePrompt -> require(parts.isNotEmpty())
        is AcpControl.Resume -> Unit
    }
}

/**
 * Hot-state backing for ACP sessions (`kodex:acp:v1`).
 *
 * Keys:
 * 1. `<prefix>:{sid}:state-v2` (Hash)
 * 2. `<prefix>:{sid}:controls` (List of provably unsent [AcpControl]s)
 * 3. `<prefix>:{sid}:waiters` (Set of built-in `agentId`)
 * 4. `<prefix>:envgen:<envId>:<gen>` (Set of active `sid`)
 * 5. `<prefix>:{sid}:pub-v2` (Pub/Sub via [RedisPubSubBus])
 * 6. `<prefix>:turn_leases` (expiry ZSET) and `<prefix>:turn_lease_owners` (turn IDs)
 * 7. `<prefix>:active-text:<textKey>` (accumulated live text)
 * 8. `<prefix>:{sid}:inflight_control` (Hash) and `<prefix>:{sid}:recent_commands` (ZSET)
 * 9. `<prefix>:watchdog:sessions` (next-attempt ZSET)
 */
public interface AcpHotStateBacking {
    /** Returns true for a queued, in-flight or recently settled command ID. */
    public suspend fun enqueueControl(sessionId: AcpSessionId, control: AcpControl): Boolean
    /** Returns true if the receipt or command is already present. */
    public suspend fun enqueueScheduleControl(sessionId: AcpSessionId, receiptKey: String, control: AcpControl.SchedulePrompt): Boolean
    public suspend fun peekControl(sessionId: AcpSessionId): AcpControlEnvelope?
    public suspend fun listControls(sessionId: AcpSessionId): List<AcpControlEnvelope>
    /** Moves the exact head to the dispatch fence, only if no fence already exists. */
    public suspend fun claimControlForSend(
        sessionId: AcpSessionId, expectedRaw: String, turnId: String, bridgeId: String,
    ): Boolean
    public suspend fun getInflightControl(sessionId: AcpSessionId): AcpInflightControl?
    /** Atomically retires a settled fence and remembers its ID for 24 hours. */
    public suspend fun clearInflightControl(sessionId: AcpSessionId, commandId: String): Boolean
    /** Retires all unsent controls and returns their count. Does not touch the dispatch fence. */
    public suspend fun clearControls(sessionId: AcpSessionId): Int
    public suspend fun scheduleWatchdog(sessionId: AcpSessionId, nextAttemptEpochMs: Long, onlyIfAbsent: Boolean = false)
    /** Atomically removes and returns due sessions; startup recovery must rediscover claims lost to a crash. */
    public suspend fun claimDueWatchdog(nowEpochMs: Long, limit: Int): List<AcpSessionId>
    public suspend fun removeWatchdog(sessionId: AcpSessionId)
    public suspend fun rescheduleWatchdogBatch(sessionIds: List<AcpSessionId>, nextAttemptEpochMs: Long)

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

    /** Updates `:state` and `:envgen` and publishes `:pub`. */
    public suspend fun commitState(
        sessionId: AcpSessionId,
        snapshot: AcpHotSnapshot,
        expireAfterDetachMs: Long? = null,
    )

    public suspend fun hasScheduleReceipt(sessionId: AcpSessionId, receipt: String): Boolean
    public suspend fun clearScheduleReceipt(sessionId: AcpSessionId, receipt: String)

    public suspend fun addWaiter(sessionId: AcpSessionId, agentId: Int)
    public suspend fun drainWaiters(sessionId: AcpSessionId): Set<Int>

    /** Marks matching sessions as disconnected without discarding queued input. */
    public suspend fun markEnvGenDisconnected(environmentId: String, generation: Long, bridgeId: String? = null): List<AcpSessionId>

    /** Emits committed transitions in order, or null to request a fresh read on subscription/reconnect. */
    public fun observeChanges(sessionId: AcpSessionId): Flow<AcpHotSnapshot?>

    public suspend fun acquireTurnLease(sessionId: AcpSessionId, turnId: String, ttlMs: Long): Boolean
    public suspend fun renewTurnLease(sessionId: AcpSessionId, turnId: String, ttlMs: Long): Boolean
    public suspend fun releaseTurnLease(sessionId: AcpSessionId, turnId: String)
    public suspend fun hasLiveTurnLease(sessionId: AcpSessionId, nowEpochMs: Long): Boolean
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
private const val CommandRetentionMs = 24 * 60 * 60 * 1000L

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

    private fun stateKey(sid: AcpSessionId): String = "$prefix:{${sid.value}}:state-v2"
    private fun controlsKey(sid: AcpSessionId): String = "$prefix:{${sid.value}}:controls"
    private fun inflightKey(sid: AcpSessionId): String = "$prefix:{${sid.value}}:inflight_control"
    private fun recentCommandsKey(sid: AcpSessionId): String = "$prefix:{${sid.value}}:recent_commands"
    private val watchdogKey = "$prefix:watchdog:sessions"
    private fun scheduleReceiptsKey(sid: AcpSessionId): String = "$prefix:{${sid.value}}:schedule-receipts"
    private fun waitersKey(sid: AcpSessionId): String = "$prefix:{${sid.value}}:waiters"
    private fun envGenKey(envId: String, gen: Long): String = "$prefix:envgen:$envId:$gen"
    private fun pubChannel(sid: AcpSessionId): String = "$prefix:{${sid.value}}:pub-v2"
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

    override suspend fun enqueueControl(sessionId: AcpSessionId, control: AcpControl): Boolean =
        enqueueControlRaw(sessionId, control, null)

    override suspend fun enqueueScheduleControl(
        sessionId: AcpSessionId, receiptKey: String, control: AcpControl.SchedulePrompt,
    ): Boolean {
        require(receiptKey == control.receiptKey)
        return enqueueControlRaw(sessionId, control, receiptKey)
    }

    private suspend fun enqueueControlRaw(sessionId: AcpSessionId, control: AcpControl, receipt: String?): Boolean {
        control.validate()
        val raw = AcpContractJson.encodeToString(AcpControl.serializer(), control)
        return cmd().eval<Long>(
            """
            if ARGV[3] == '1' and redis.call('SISMEMBER', KEYS[2], ARGV[4]) == 1 then return 1 end
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            redis.call('ZREMRANGEBYSCORE', KEYS[5], '-inf', now)
            local duplicate = redis.call('HGET', KEYS[4], 'command_id') == ARGV[1]
                or redis.call('ZSCORE', KEYS[5], ARGV[1])
            if not duplicate then
                for _, item in ipairs(redis.call('LRANGE', KEYS[1], 0, -1)) do
                    if cjson.decode(item).commandId == ARGV[1] then duplicate = true; break end
                end
            end
            if ARGV[3] == '1' then redis.call('SADD', KEYS[2], ARGV[4]) end
            if duplicate then return 1 end
            redis.call('RPUSH', KEYS[1], ARGV[2])
            redis.call('PUBLISH', KEYS[3], '')
            return 0
            """.trimIndent(),
            ScriptOutputType.INTEGER,
            arrayOf(controlsKey(sessionId), scheduleReceiptsKey(sessionId), pubChannel(sessionId),
                inflightKey(sessionId), recentCommandsKey(sessionId)),
            control.commandId, raw, if (receipt == null) "0" else "1", receipt.orEmpty(),
        ).await() == 1L
    }

    override suspend fun peekControl(sessionId: AcpSessionId): AcpControlEnvelope? =
        cmd().lindex(controlsKey(sessionId), 0).await()?.let(::decodeControl)

    override suspend fun listControls(sessionId: AcpSessionId): List<AcpControlEnvelope> =
        cmd().lrange(controlsKey(sessionId), 0, -1).await().map(::decodeControl)

    override suspend fun claimControlForSend(
        sessionId: AcpSessionId, expectedRaw: String, turnId: String, bridgeId: String,
    ): Boolean =
        cmd().eval<Long>(
            """
            if redis.call('EXISTS', KEYS[2]) ~= 0 or redis.call('LINDEX', KEYS[1], 0) ~= ARGV[1] then return 0 end
            redis.call('HSET', KEYS[2], 'raw', ARGV[1], 'turn_id', ARGV[2], 'bridge_id', ARGV[3],
                'command_id', cjson.decode(ARGV[1]).commandId,
                'after_seq', redis.call('HGET', KEYS[4], 'latest_seq') or '-1')
            redis.call('LPOP', KEYS[1])
            redis.call('PUBLISH', KEYS[3], '')
            return 1
            """.trimIndent(),
            ScriptOutputType.INTEGER, arrayOf(controlsKey(sessionId), inflightKey(sessionId), pubChannel(sessionId), stateKey(sessionId)),
            expectedRaw, turnId, bridgeId,
        ).await() == 1L

    override suspend fun getInflightControl(sessionId: AcpSessionId): AcpInflightControl? {
        val fields = cmd().hgetall(inflightKey(sessionId)).await()
        if (fields.isEmpty()) return null
        return AcpInflightControl(
            decodeControl(fields.getValue("raw")), fields.getValue("turn_id"), fields.getValue("bridge_id"),
            fields.getValue("after_seq").toInt(),
        )
    }

    override suspend fun clearInflightControl(sessionId: AcpSessionId, commandId: String): Boolean =
        cmd().eval<Long>(
            """
            if redis.call('HGET', KEYS[2], 'command_id') ~= ARGV[2] then return 0 end
            $LUA_RECENT_COMMANDS
            redis.call('ZADD', KEYS[1], expires, ARGV[2])
            redis.call('PEXPIRE', KEYS[1], ARGV[1])
            redis.call('DEL', KEYS[2])
            return 1
            """.trimIndent(), ScriptOutputType.INTEGER, arrayOf(recentCommandsKey(sessionId), inflightKey(sessionId)),
            CommandRetentionMs.toString(), commandId,
        ).await() == 1L

    override suspend fun clearControls(sessionId: AcpSessionId): Int =
        cmd().eval<Long>(
            """
            local items = redis.call('LRANGE', KEYS[2], 0, -1)
            if #items == 0 then return 0 end
            $LUA_RECENT_COMMANDS
            for _, item in ipairs(items) do redis.call('ZADD', KEYS[1], expires, cjson.decode(item).commandId) end
            redis.call('PEXPIRE', KEYS[1], ARGV[1])
            redis.call('DEL', KEYS[2])
            redis.call('PUBLISH', KEYS[3], '')
            return #items
            """.trimIndent(), ScriptOutputType.INTEGER,
            arrayOf(recentCommandsKey(sessionId), controlsKey(sessionId), pubChannel(sessionId)),
            CommandRetentionMs.toString(),
        ).await().toInt()

    override suspend fun scheduleWatchdog(sessionId: AcpSessionId, nextAttemptEpochMs: Long, onlyIfAbsent: Boolean) {
        val commands = cmd()
        val member = sessionId.value.toString()
        if (onlyIfAbsent) {
            commands.zadd(watchdogKey, ZAddArgs.Builder.nx(), nextAttemptEpochMs.toDouble(), member).await()
        } else {
            commands.zadd(watchdogKey, nextAttemptEpochMs.toDouble(), member).await()
        }
    }

    override suspend fun claimDueWatchdog(nowEpochMs: Long, limit: Int): List<AcpSessionId> {
        require(limit > 0)
        return cmd().eval<List<String>>(
            """
            local due = redis.call('ZRANGEBYSCORE', KEYS[1], '-inf', ARGV[1], 'LIMIT', 0, ARGV[2])
            for _, sid in ipairs(due) do redis.call('ZREM', KEYS[1], sid) end
            return due
            """.trimIndent(), ScriptOutputType.MULTI, arrayOf(watchdogKey), nowEpochMs.toString(), limit.toString(),
        ).await().map { AcpSessionId(it.toInt()) }
    }

    override suspend fun removeWatchdog(sessionId: AcpSessionId) {
        cmd().zrem(watchdogKey, sessionId.value.toString()).await()
    }

    override suspend fun rescheduleWatchdogBatch(sessionIds: List<AcpSessionId>, nextAttemptEpochMs: Long) {
        if (sessionIds.isEmpty()) return
        cmd().eval<Long>(
            "for i = 2, #ARGV do redis.call('ZADD', KEYS[1], ARGV[1], ARGV[i]) end; return #ARGV - 1",
            ScriptOutputType.INTEGER, arrayOf(watchdogKey),
            *arrayOf(nextAttemptEpochMs.toString(), *sessionIds.map { it.value.toString() }.toTypedArray()),
        ).await()
    }

    override suspend fun readCatalogHotStates(sessionIds: List<AcpSessionId>): Map<AcpSessionId, AcpCatalogHotState> {
        if (sessionIds.isEmpty()) return emptyMap()
        val commands = cmd()
        return buildMap(sessionIds.size) {
            for (batch in sessionIds.asSequence().chunked(AcpCatalogRedisBatchSize)) {
                val pending = batch.map { id ->
                    id to Triple(
                        commands.hgetall(stateKey(id)),
                        commands.lrange(controlsKey(id), 0, -1),
                        commands.hget(inflightKey(id), "raw"),
                    )
                }
                for ((id, reads) in pending) {
                    val (snapshot, controls, inflight) = reads
                    val queued = controls.await().mapNotNull { decodeControl(it).control.pendingInput() }
                    val sending = inflight.await()?.let { decodeControl(it).control.pendingInput() }
                    // A prompt may move from the queue to the dispatch fence between the two reads.
                    val inputs = if (sending == null || queued.any { it.messageId == sending.messageId }) queued
                    else listOf(sending) + queued
                    put(id, AcpCatalogHotState(decodeSnapshot(snapshot.await()), queued.size, inputs))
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
            publishChange(sessionId)
        }
        return won
    }

    override suspend fun commitState(
        sessionId: AcpSessionId,
        snapshot: AcpHotSnapshot,
        expireAfterDetachMs: Long?,
    ) {
        val stateJson = AcpContractJson.encodeToString(AcpSessionStateValue.serializer(), snapshot.state)
        val isDetached = snapshot.state is AcpSessionStateValue.Detached
        val ttlMs = if (isDetached) (expireAfterDetachMs ?: DefaultAcpDetachedTtlMillis) else 0L
        cmd().eval<Long>(
            LUA_COMMIT_STATE,
            ScriptOutputType.INTEGER,
            arrayOf(stateKey(sessionId)),
            stateJson,
            snapshot.latestSeq.toString(),
            snapshot.environmentId.orEmpty(),
            snapshot.generation?.toString().orEmpty(),
            snapshot.bridgeId.orEmpty(),
            System.currentTimeMillis().toString(),
            ttlMs.toString(),
        ).await()

        val envId = snapshot.environmentId
        val gen = snapshot.generation
        if (envId != null && gen != null) {
            if (snapshot.bridgeId == null) {
                cmd().srem(envGenKey(envId, gen), sessionId.value.toString()).await()
            } else {
                cmd().sadd(envGenKey(envId, gen), sessionId.value.toString()).await()
            }
        }
        publishChange(sessionId, snapshot)
    }

    override suspend fun hasScheduleReceipt(sessionId: AcpSessionId, receipt: String): Boolean =
        cmd().sismember(scheduleReceiptsKey(sessionId), receipt).await()

    override suspend fun clearScheduleReceipt(sessionId: AcpSessionId, receipt: String) {
        cmd().srem(scheduleReceiptsKey(sessionId), receipt).await()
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

    override fun observeChanges(sessionId: AcpSessionId): Flow<AcpHotSnapshot?> = channelFlow {
        pubSub.withSubscription(pubChannel(sessionId)) { events ->
            send(null)
            for (event in events) {
                val snapshot = (event as? RedisPubSubEvent.Message)?.payload
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { AcpContractJson.decodeFromString(AcpHotSnapshot.serializer(), it) }
                send(snapshot)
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

    override suspend fun hasLiveTurnLease(sessionId: AcpSessionId, nowEpochMs: Long): Boolean =
        cmd().zscore(leaseKeys[0], sessionId.value.toString()).await()?.let { it > nowEpochMs } == true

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

    private suspend fun publishChange(sessionId: AcpSessionId, snapshot: AcpHotSnapshot? = null) {
        val message = snapshot?.let { AcpContractJson.encodeToString(AcpHotSnapshot.serializer(), it) }.orEmpty()
        cmd().publish(pubChannel(sessionId), message).await()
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

        private val LUA_RECENT_COMMANDS: String = """
            local t = redis.call('TIME')
            local now = tonumber(t[1]) * 1000 + math.floor(tonumber(t[2]) / 1000)
            local expires = now + tonumber(ARGV[1])
            redis.call('ZREMRANGEBYSCORE', KEYS[1], '-inf', now)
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
            local ttl = tonumber(ARGV[7])
            if ttl and ttl > 0 then
                redis.call('PEXPIRE', KEYS[1], ttl)
            else
                redis.call('PERSIST', KEYS[1])
            end
            return 1
        """.trimIndent()
    }
}

/** In-memory implementation of [AcpHotStateBacking]. */
public class InMemoryAcpHotStateBacking(
    private val nowMs: () -> Long = System::currentTimeMillis,
) : AcpHotStateBacking {
    private val mutex = Mutex()
    private val controls = mutableMapOf<AcpSessionId, ArrayDeque<String>>()
    private val inflight = mutableMapOf<AcpSessionId, AcpInflightControl>()
    private val recentCommands = mutableMapOf<AcpSessionId, MutableMap<String, Long>>()
    private val watchdog = mutableMapOf<AcpSessionId, Long>()
    private val states = linkedMapOf<AcpSessionId, AcpHotSnapshot>()
    private val waiters = linkedMapOf<AcpSessionId, MutableSet<Int>>()
    private val envGens = linkedMapOf<Pair<String, Long>, MutableSet<AcpSessionId>>()
    private val pubFlow = MutableSharedFlow<Pair<AcpSessionId, AcpHotSnapshot?>>(
        extraBufferCapacity = 256,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private data class TurnLease(val turnId: String, val expiresAtMs: Long)
    private val leases = mutableMapOf<AcpSessionId, TurnLease>()
    private val text = ConcurrentHashMap<String, StringBuilder>()
    private val activeText = AcpActiveText(
        read = { text[it]?.toString() },
        append = { key, chunk -> text.computeIfAbsent(key) { StringBuilder() }.append(chunk) },
        clear = { text.remove(it) },
    )

    override suspend fun enqueueControl(sessionId: AcpSessionId, control: AcpControl): Boolean =
        enqueueControlRaw(sessionId, control, null)

    override suspend fun enqueueScheduleControl(
        sessionId: AcpSessionId, receiptKey: String, control: AcpControl.SchedulePrompt,
    ): Boolean {
        require(receiptKey == control.receiptKey)
        return enqueueControlRaw(sessionId, control, receiptKey)
    }

    private suspend fun enqueueControlRaw(sessionId: AcpSessionId, control: AcpControl, receipt: String?): Boolean =
        mutex.withLock {
            control.validate()
            if (receipt != null && sessionId to receipt in scheduleReceipts) return@withLock true
            pruneRecentCommands(nowMs())
            if (receipt != null) scheduleReceipts.add(sessionId to receipt)
            if (inflight[sessionId]?.envelope?.control?.commandId == control.commandId ||
                recentCommands[sessionId]?.containsKey(control.commandId) == true ||
                controls[sessionId]?.any { decodeControl(it).control.commandId == control.commandId } == true
            ) return@withLock true
            controls.getOrPut(sessionId) { ArrayDeque() }.addLast(
                AcpContractJson.encodeToString(AcpControl.serializer(), control),
            )
            pubFlow.tryEmit(sessionId to null)
            false
        }

    override suspend fun peekControl(sessionId: AcpSessionId): AcpControlEnvelope? = mutex.withLock {
        controls[sessionId]?.firstOrNull()?.let(::decodeControl)
    }

    override suspend fun listControls(sessionId: AcpSessionId): List<AcpControlEnvelope> = mutex.withLock {
        controls[sessionId]?.map(::decodeControl).orEmpty()
    }

    override suspend fun claimControlForSend(
        sessionId: AcpSessionId, expectedRaw: String, turnId: String, bridgeId: String,
    ): Boolean = mutex.withLock {
        val queue = controls[sessionId] ?: return@withLock false
        if (sessionId in inflight || queue.firstOrNull() != expectedRaw) return@withLock false
        inflight[sessionId] = AcpInflightControl(decodeControl(expectedRaw), turnId, bridgeId, states[sessionId]?.latestSeq ?: -1)
        queue.removeFirst()
        if (queue.isEmpty()) controls.remove(sessionId)
        pubFlow.tryEmit(sessionId to null)
        true
    }

    override suspend fun getInflightControl(sessionId: AcpSessionId): AcpInflightControl? =
        mutex.withLock { inflight[sessionId] }

    override suspend fun clearInflightControl(sessionId: AcpSessionId, commandId: String): Boolean = mutex.withLock {
        if (inflight[sessionId]?.envelope?.control?.commandId != commandId) return@withLock false
        rememberCommands(sessionId, listOf(commandId))
        inflight.remove(sessionId)
        true
    }

    override suspend fun clearControls(sessionId: AcpSessionId): Int = mutex.withLock {
        val queue = controls.remove(sessionId) ?: return@withLock 0
        rememberCommands(sessionId, queue.map { decodeControl(it).control.commandId })
        pubFlow.tryEmit(sessionId to null)
        queue.size
    }

    private fun pruneRecentCommands(now: Long) {
        recentCommands.values.removeAll { ids ->
            ids.values.removeAll { it <= now }
            ids.isEmpty()
        }
    }

    private fun rememberCommands(sessionId: AcpSessionId, commandIds: List<String>) {
        val now = nowMs()
        pruneRecentCommands(now)
        val ids = recentCommands.getOrPut(sessionId) { mutableMapOf() }
        commandIds.forEach { ids[it] = now + CommandRetentionMs }
    }

    override suspend fun scheduleWatchdog(sessionId: AcpSessionId, nextAttemptEpochMs: Long, onlyIfAbsent: Boolean) {
        mutex.withLock { if (!onlyIfAbsent || sessionId !in watchdog) watchdog[sessionId] = nextAttemptEpochMs }
    }

    override suspend fun claimDueWatchdog(nowEpochMs: Long, limit: Int): List<AcpSessionId> = mutex.withLock {
        require(limit > 0)
        val due = watchdog.entries.asSequence().filter { it.value <= nowEpochMs }
            .sortedWith(compareBy({ it.value }, { it.key.value.toString() }))
            .take(limit).map { it.key }.toList()
        due.forEach { watchdog.remove(it) }
        due
    }

    override suspend fun removeWatchdog(sessionId: AcpSessionId) {
        mutex.withLock { watchdog.remove(sessionId) }
    }

    override suspend fun rescheduleWatchdogBatch(sessionIds: List<AcpSessionId>, nextAttemptEpochMs: Long) {
        mutex.withLock { sessionIds.forEach { watchdog[it] = nextAttemptEpochMs } }
    }

    override suspend fun getSnapshot(sessionId: AcpSessionId): AcpHotSnapshot? = mutex.withLock {
        states[sessionId]
    }

    override suspend fun readCatalogHotStates(sessionIds: List<AcpSessionId>): Map<AcpSessionId, AcpCatalogHotState> =
        mutex.withLock {
            sessionIds.associateWith { id ->
                val queued = controls[id]?.mapNotNull { decodeControl(it).control.pendingInput() }.orEmpty()
                val sending = inflight[id]?.envelope?.control?.pendingInput()
                AcpCatalogHotState(states[id], queued.size, if (sending == null) queued else listOf(sending) + queued)
            }
        }

    override suspend fun tryBeginAttach(
        sessionId: AcpSessionId,
        environmentId: String,
        generation: Long,
        bridgeId: String,
        latestSeq: Int,
    ): Boolean {
        mutex.withLock {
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
        }
        pubFlow.tryEmit(sessionId to null)
        return true
    }

    override suspend fun commitState(
        sessionId: AcpSessionId,
        snapshot: AcpHotSnapshot,
        expireAfterDetachMs: Long?,
    ) {
        mutex.withLock {
            states[sessionId] = snapshot.copy(updatedAtMs = System.currentTimeMillis())
            val envId = snapshot.environmentId
            val gen = snapshot.generation
            if (envId != null && gen != null) {
                if (snapshot.bridgeId == null) {
                    envGens[envId to gen]?.remove(sessionId)
                } else {
                    envGens.getOrPut(envId to gen) { linkedSetOf() }.add(sessionId)
                }
            }
        }
        pubFlow.tryEmit(sessionId to snapshot)
    }

    private val scheduleReceipts = mutableSetOf<Pair<AcpSessionId, String>>()

    override suspend fun hasScheduleReceipt(sessionId: AcpSessionId, receipt: String): Boolean =
        mutex.withLock { sessionId to receipt in scheduleReceipts }

    override suspend fun clearScheduleReceipt(sessionId: AcpSessionId, receipt: String) {
        mutex.withLock { scheduleReceipts.remove(sessionId to receipt) }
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

    override fun observeChanges(sessionId: AcpSessionId): Flow<AcpHotSnapshot?> =
        pubFlow.onSubscription { emit(sessionId to null) }.transform { (id, snapshot) ->
            if (id == sessionId) emit(snapshot)
        }

    override suspend fun acquireTurnLease(sessionId: AcpSessionId, turnId: String, ttlMs: Long): Boolean = mutex.withLock {
        val now = nowMs()
        if (leases[sessionId]?.expiresAtMs?.let { it > now } == true) return@withLock false
        leases[sessionId] = TurnLease(turnId, now + ttlMs)
        true
    }

    override suspend fun renewTurnLease(sessionId: AcpSessionId, turnId: String, ttlMs: Long): Boolean = mutex.withLock {
        val now = nowMs()
        val lease = leases[sessionId] ?: return@withLock false
        if (lease.turnId != turnId || lease.expiresAtMs <= now) return@withLock false
        leases[sessionId] = lease.copy(expiresAtMs = now + ttlMs)
        true
    }

    override suspend fun releaseTurnLease(sessionId: AcpSessionId, turnId: String) {
        mutex.withLock { if (leases[sessionId]?.turnId == turnId) leases.remove(sessionId) }
    }

    override suspend fun hasLiveTurnLease(sessionId: AcpSessionId, nowEpochMs: Long): Boolean =
        mutex.withLock { leases[sessionId]?.expiresAtMs?.let { it > nowEpochMs } == true }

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
