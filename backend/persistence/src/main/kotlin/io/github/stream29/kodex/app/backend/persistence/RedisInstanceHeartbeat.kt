@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.admin.contract.ClusterInstanceHeartbeat
import io.github.stream29.kodex.backend.http.credentialFailure
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json

private val heartbeatLogger = KotlinLogging.logger {}
private val HeartbeatJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
}

public const val RuntimeInstanceKeyPrefix: String = "kodex:runtime:instances:"
public val RuntimeInstanceHeartbeatInterval: Duration = 10.seconds
public const val RuntimeInstanceHeartbeatTtlSeconds: Long = 30L

public fun runtimeInstanceHeartbeatKey(instanceId: String): String {
    require(instanceId.isNotBlank() && ':' !in instanceId && '\u0000' !in instanceId) {
        "Invalid runtime instanceId: '$instanceId'"
    }
    return "$RuntimeInstanceKeyPrefix$instanceId"
}

/**
 * Periodically writes a TTL-bounded JSON heartbeat for one `api` / `worker` / `all` replica
 * and deletes it on graceful shutdown.
 */
public suspend fun publishClusterInstanceHeartbeat(
    redis: SharedRedisClient,
    instanceId: String,
    role: String,
    version: String,
    clock: Clock = Clock.System,
    isReady: suspend () -> Boolean,
    isDraining: () -> Boolean,
    sseStreams: () -> Int,
    activeAgentsLocal: () -> Int = { 0 },
    interval: Duration = RuntimeInstanceHeartbeatInterval,
    ttlSeconds: Long = RuntimeInstanceHeartbeatTtlSeconds,
) {
    val key = runtimeInstanceHeartbeatKey(instanceId)
    val startedAt = clock.now()
    val async = redis.connectStrings().async()
    suspend fun writeOnce() {
        val now = clock.now()
        val payload = HeartbeatJson.encodeToString(
            ClusterInstanceHeartbeat.serializer(),
            ClusterInstanceHeartbeat(
                instanceId = instanceId,
                role = role,
                version = version,
                startedAt = startedAt,
                updatedAt = now,
                ready = isReady(),
                draining = isDraining(),
                sseStreams = sseStreams().coerceAtLeast(0),
                activeAgentsLocal = activeAgentsLocal().coerceAtLeast(0),
            ),
        )
        async.setex(key, ttlSeconds, payload).awaitRedisCancellable()
    }
    try {
        while (currentCoroutineContext().isActive) {
            try {
                writeOnce()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                heartbeatLogger.warn(credentialFailure("Publishing instance heartbeat", failure)) {
                    "Failed to refresh Redis runtime heartbeat for instance=$instanceId."
                }
            }
            delay(interval)
        }
    } finally {
        withContext(NonCancellable) {
            withTimeoutOrNull(2.seconds) {
                runCatching { async.del(key).awaitRedisCancellable() }
            }
        }
    }
}

/** Reads all live cluster instance heartbeats via non-blocking Redis `SCAN` + `MGET`. */
public suspend fun readClusterInstanceHeartbeats(redis: SharedRedisClient): List<ClusterInstanceHeartbeat> {
    val async = redis.connectStrings().async()
    val args = ScanArgs.Builder.matches("$RuntimeInstanceKeyPrefix*").limit(100)
    val keys = linkedSetOf<String>()
    var cursor: ScanCursor = ScanCursor.INITIAL
    while (true) {
        val page = async.scan(cursor, args).awaitRedisCancellable()
        keys.addAll(page.keys)
        if (page.isFinished || keys.size >= 512) break
        cursor = ScanCursor.of(page.cursor)
    }
    if (keys.isEmpty()) return emptyList()
    val entries = async.mget(*keys.toTypedArray()).awaitRedisCancellable()
    return entries.mapNotNull { entry ->
        if (!entry.hasValue()) null
        else runCatching { HeartbeatJson.decodeFromString(ClusterInstanceHeartbeat.serializer(), entry.value) }.getOrNull()
    }.sortedWith(compareBy<ClusterInstanceHeartbeat>({ it.role }, { it.instanceId }))
}
