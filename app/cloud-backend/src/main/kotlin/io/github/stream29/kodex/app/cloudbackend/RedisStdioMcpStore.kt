package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.mcp.impl.StdioMcpStore
import io.github.stream29.kodex.mcp.impl.StdioMcpSnapshot
import kotlinx.coroutines.channels.ReceiveChannel
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable

/** The PG generation is never reused. A delayed write or cleanup cannot touch a successor's key. */
internal class RedisStdioMcpStore(private val hub: EnvironmentConnectionHub) : StdioMcpStore {
    private val prefix = "${hub.namespace.trimEnd(':')}:env:stdio"
    private val changes = "$prefix:changes"
    private fun key(id: EnvironmentId, generation: ConnectionGeneration) = "$prefix:${id.value}:${generation.value}"

    override fun forLog(failure: Throwable): Throwable = failure.forDiagnosticLog()

    override suspend fun withChanges(block: suspend (ReceiveChannel<*>, ReceiveChannel<*>) -> Unit) {
        hub.bus.withSubscription(hub.owners.changes, capacity = 1) { leases ->
            hub.bus.withSubscription(changes, capacity = 1) { catalogs -> block(leases, catalogs) }
        }
    }

    override suspend fun read(ids: List<EnvironmentId>): Map<EnvironmentId, StdioMcpSnapshot> {
        val owners = hub.owners.snapshot(ids).filterValues { it.replicaId != hub.replicaId }.entries.toList()
        if (owners.isEmpty()) return emptyMap()
        val keys = owners.map { (id, owner) -> key(id, owner.generation) }
        val entries = hub.redis.connectStrings().async().mget(*keys.toTypedArray()).awaitRedisCancellable()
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
        val async = hub.redis.connectStrings().async()
        val removed = previous.mapNotNull { (id, old) ->
            if (current[id]?.generation != old.generation) key(id, old.generation) else null
        }
        if (removed.isNotEmpty()) async.del(*removed.toTypedArray()).awaitRedisCancellable()
        // Renew unchanged snapshots without resending the catalog; restore an evicted key.
        val renewals = current.filter { (id, snapshot) -> previous[id] == snapshot }.mapValues { (id, snapshot) ->
            async.expire(key(id, snapshot.generation), ttlSeconds)
        }
        val writes = current.mapNotNull { (id, snapshot) ->
            if (renewals[id]?.awaitRedisCancellable() == true) return@mapNotNull null
            async.setex(key(id, snapshot.generation), ttlSeconds, EnvironmentControlJson.encodeToString(snapshot))
        }
        writes.forEach { it.awaitRedisCancellable() }
        if (writes.isNotEmpty() || removed.isNotEmpty()) hub.owners.signal(changes)
    }
}
