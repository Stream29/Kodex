package io.github.stream29.kodex.app.backend.persistence

import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.environment.host.EnvironmentOwner
import io.github.stream29.kodex.identity.currentUserOrNull
import io.github.stream29.kodex.mcp.cloud.StdioMcpSnapshot
import io.github.stream29.kodex.mcp.cloud.StdioMcpStore
import io.github.stream29.kodex.utils.redis.RedisPubSubBus
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import kotlinx.coroutines.channels.ReceiveChannel

/** The PG generation is never reused. A delayed write or cleanup cannot touch a successor's key. */
public class RedisStdioMcpStore(
    private val redis: SharedRedisClient,
    private val bus: RedisPubSubBus,
    private val directory: RedisEnvironmentOwnerDirectory,
    namespace: String,
    private val replicaId: String,
    private val diagnostic: (Throwable) -> Throwable,
) : StdioMcpStore {
    private val prefix = "${namespace.trimEnd(':')}:env:stdio"
    private val changes = "$prefix:changes"
    private fun key(id: EnvironmentId, owner: EnvironmentOwner, generation: ConnectionGeneration) =
        "$prefix:${owner.envOwner.environmentPartition()}:${id.value}:${generation.value}"

    // The directory reconciler has no request principal. It mirrors leased catalogs, never dispatches.
    private suspend fun leases(ids: List<EnvironmentId>): Map<EnvironmentId, EnvironmentOwner> {
        val caller = currentUserOrNull()
        return directory.snapshot(ids).filterValues { caller == null || it.permits(caller) }
    }

    override fun forLog(failure: Throwable): Throwable = diagnostic(failure)

    override suspend fun withChanges(block: suspend (ReceiveChannel<*>, ReceiveChannel<*>) -> Unit) {
        bus.withSubscription(directory.changes, capacity = 1) { leases ->
            bus.withSubscription(changes, capacity = 1) { catalogs -> block(leases, catalogs) }
        }
    }

    override suspend fun read(ids: List<EnvironmentId>): Map<EnvironmentId, StdioMcpSnapshot> {
        val owners = leases(ids).filterValues { it.replicaId != replicaId }.entries.toList()
        if (owners.isEmpty()) return emptyMap()
        val keys = owners.map { (id, owner) -> key(id, owner, owner.generation) }
        val entries = redis.connectStrings().async().mget(*keys.toTypedArray()).awaitRedisCancellable()
        return buildMap {
            entries.forEachIndexed { index, value ->
                val (id, owner) = owners[index]
                val snapshot = if (value.hasValue()) {
                    EnvironmentControlJson.decodeFromString<StdioMcpSnapshot>(value.value)
                } else {
                    StdioMcpSnapshot(owner.generation, emptyMap())
                }
                if (snapshot.generation == owner.generation) put(id, snapshot)
            }
        }
    }

    override suspend fun update(
        previous: Map<EnvironmentId, StdioMcpSnapshot>, current: Map<EnvironmentId, StdioMcpSnapshot>, ttlSeconds: Long,
    ) {
        val async = redis.connectStrings().async()
        val owners = leases((previous.keys + current.keys).toList())
        val removed = previous.mapNotNull { (id, old) ->
            val owner = owners[id] ?: return@mapNotNull null // No lease: let the old catalog expire.
            if (current[id]?.generation != old.generation) key(id, owner, old.generation) else null
        }
        if (removed.isNotEmpty()) async.del(*removed.toTypedArray()).awaitRedisCancellable()
        // Renew unchanged snapshots without resending the catalog; restore an evicted key.
        val keys = current.mapNotNull { (id, snapshot) ->
            val owner = owners[id] ?: return@mapNotNull null
            if (owner.replicaId != replicaId || owner.generation != snapshot.generation) return@mapNotNull null
            id to key(id, owner, snapshot.generation)
        }.toMap()
        val renewals = keys.filterKeys { previous[it] == current[it] }.mapValues { (_, key) ->
            async.expire(key, ttlSeconds)
        }
        val writes = keys.mapNotNull { (id, key) ->
            if (renewals[id]?.awaitRedisCancellable() == true) return@mapNotNull null
            async.setex(key, ttlSeconds, EnvironmentControlJson.encodeToString(current.getValue(id)))
        }
        writes.forEach { it.awaitRedisCancellable() }
        if (writes.isNotEmpty() || removed.isNotEmpty()) directory.signal(changes)
    }
}
