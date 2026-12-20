package io.github.stream29.kodex.mcp.cloud

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.env.protocol.EnvironmentId
import kotlinx.coroutines.channels.ReceiveChannel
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
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}
private const val SnapshotTtlSeconds = 120L

public interface StdioMcpStore {
    public suspend fun withChanges(block: suspend (ReceiveChannel<*>, ReceiveChannel<*>) -> Unit)
    public suspend fun read(ids: List<EnvironmentId>): Map<EnvironmentId, StdioMcpSnapshot>
    public suspend fun update(
        previous: Map<EnvironmentId, StdioMcpSnapshot>, current: Map<EnvironmentId, StdioMcpSnapshot>, ttlSeconds: Long,
    )
    public fun forLog(failure: Throwable): Throwable
}

public class StdioMcpDirectory(private val store: StdioMcpStore) {
    internal suspend fun run(
        local: StateFlow<Map<EnvironmentId, StdioMcpSnapshot>>,
        wanted: StateFlow<List<EnvironmentId>>,
        publish: (List<EnvironmentId>, Map<EnvironmentId, StdioMcpSnapshot>) -> Unit,
    ): Nothing = coroutineScope {
        // One writer per hub, independent of the socket reader and of slow directory reads.
        launch { write(local) }
        wanted.collectLatest { ids ->
            if (ids.isEmpty()) return@collectLatest
            retryDirectory(onFailure = { publish(ids, emptyMap()) }) {
                store.withChanges { leases, catalogs ->
                    while (currentCoroutineContext().isActive) {
                        publish(ids, store.read(ids))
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

    private suspend fun write(local: StateFlow<Map<EnvironmentId, StdioMcpSnapshot>>) {
        var previous = emptyMap<EnvironmentId, StdioMcpSnapshot>()
        // After a lost receipt even a snapshot equal to the last confirmed one needs a full rewrite.
        retryDirectory(onFailure = { previous = emptyMap() }) {
            val current = local.value
            if (current.isEmpty() && previous.isEmpty()) {
                local.first { it.isNotEmpty() }
                return@retryDirectory
            }
            store.update(previous, current, SnapshotTtlSeconds)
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
                logger.warn(store.forLog(failure)) { "Could not synchronize the remote stdio MCP directory." }
                delay(1.seconds)
            }
        }
    }
}
