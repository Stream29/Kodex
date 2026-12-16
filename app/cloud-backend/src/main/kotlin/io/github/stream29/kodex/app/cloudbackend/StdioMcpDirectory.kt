package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.RemoteStdioMcpState
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlin.time.Duration.Companion.seconds

@Serializable
internal data class PublishedStdioServer(val commandHash: String, val state: RemoteStdioMcpState?)

@Serializable
internal data class StdioMcpSnapshot(
    val generation: ConnectionGeneration,
    val servers: Map<String, PublishedStdioServer>,
)

private val logger = KotlinLogging.logger {}
private const val SnapshotTtlSeconds = 120L

/** The PG generation is never reused. A delayed write or cleanup cannot touch a successor's key. */
internal class StdioMcpDirectory(private val hub: EnvironmentConnectionHub) {
    private val prefix = "${hub.namespace.trimEnd(':')}:env:stdio"
    private val changes = "$prefix:changes"
    internal fun key(id: EnvironmentId, generation: ConnectionGeneration) = "$prefix:${id.value}:${generation.value}"

    suspend fun run(
        local: StateFlow<Map<EnvironmentId, StdioMcpSnapshot>>,
        wanted: StateFlow<List<EnvironmentId>>,
        publish: (List<EnvironmentId>, Map<EnvironmentId, StdioMcpSnapshot>) -> Unit,
    ): Nothing = coroutineScope {
        // One writer per hub, independent of the socket reader and of slow directory reads.
        launch { write(local) }
        wanted.collectLatest { ids ->
            if (ids.isEmpty()) return@collectLatest
            retryDirectory(onFailure = { publish(ids, emptyMap()) }) {
                hub.bus.withSubscription(hub.owners.changes, capacity = 1) { leases ->
                    hub.bus.withSubscription(changes, capacity = 1) { catalogs ->
                        while (currentCoroutineContext().isActive) {
                            publish(ids, read(ids))
                            withTimeoutOrNull(15.seconds) {
                                select<Unit> {
                                    leases.onReceive { }
                                    catalogs.onReceive { }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun read(ids: List<EnvironmentId>): Map<EnvironmentId, StdioMcpSnapshot> {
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

    private suspend fun write(local: StateFlow<Map<EnvironmentId, StdioMcpSnapshot>>) {
        var previous = emptyMap<EnvironmentId, StdioMcpSnapshot>()
        // After a lost receipt even a snapshot equal to the last confirmed one needs a full rewrite.
        retryDirectory(onFailure = { previous = emptyMap() }) {
            val current = local.value
            if (current.isEmpty() && previous.isEmpty()) {
                local.first { it.isNotEmpty() }
                return@retryDirectory
            }
            val async = hub.redis.connectStrings().async()
            val removed = previous.mapNotNull { (id, old) ->
                if (current[id]?.generation != old.generation) key(id, old.generation) else null
            }
            if (removed.isNotEmpty()) async.del(*removed.toTypedArray()).awaitRedisCancellable()
            // Renew unchanged snapshots without resending the catalog; restore an evicted key.
            val renewals = current.filter { (id, snapshot) -> previous[id] == snapshot }.mapValues { (id, snapshot) ->
                async.expire(key(id, snapshot.generation), SnapshotTtlSeconds)
            }
            val writes = current.mapNotNull { (id, snapshot) ->
                if (renewals[id]?.awaitRedisCancellable() == true) return@mapNotNull null
                async.setex(key(id, snapshot.generation), SnapshotTtlSeconds, EnvironmentControlJson.encodeToString(snapshot))
            }
            writes.forEach { it.awaitRedisCancellable() }
            if (writes.isNotEmpty() || removed.isNotEmpty()) hub.owners.signal(changes)
            previous = current
            withTimeoutOrNull((SnapshotTtlSeconds / 3).seconds) { local.first { it != current } }
        }
    }

    private suspend fun retryDirectory(onFailure: () -> Unit = {}, block: suspend () -> Unit) {
        while (currentCoroutineContext().isActive) {
            try {
                block()
            } catch (failure: Exception) {
                currentCoroutineContext().ensureActive()
                onFailure()
                logger.warn(failure.forDiagnosticLog()) { "Could not synchronize the remote stdio MCP directory." }
                delay(1.seconds)
            }
        }
    }
}
