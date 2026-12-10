package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.postgresql.PGConnection
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/** One LISTEN connection; notifications are dirty bits, never the source of a group's result. */
public class EventRouterNotifications(
    private val database: PostgresDatabase,
    private val router: EventRouter,
    scope: CoroutineScope,
) : AutoCloseable {
    private val lock = Any()
    private val subscriptions = mutableMapOf<UUID?, MutableSet<Channel<Unit>>>()
    private var closed = false
    private val listener = scope.launch(database.ioDispatcher) { listen() }

    /** Register locally before reading durable state. Reconnecting LISTEN invalidates all subscriptions. */
    public suspend fun <T> withSubscription(
        selectGroupId: UUID,
        block: suspend (ReceiveChannel<Unit>) -> T,
    ): T = subscribe(selectGroupId, block)

    internal suspend fun <T> withChanges(block: suspend (ReceiveChannel<Unit>) -> T): T =
        subscribe(null, block)

    private suspend fun <T> subscribe(key: UUID?, block: suspend (ReceiveChannel<Unit>) -> T): T {
        val signal = Channel<Unit>(Channel.CONFLATED)
        synchronized(lock) {
            check(!closed) { "Event router notifications are closed" }
            subscriptions.getOrPut(key, ::mutableSetOf).add(signal)
        }
        return try {
            block(signal)
        } finally {
            synchronized(lock) {
                subscriptions[key]?.let {
                    it.remove(signal)
                    if (it.isEmpty()) subscriptions.remove(key)
                }
                signal.close()
            }
        }
    }

    private fun changed(group: UUID?, all: Boolean = false) = synchronized(lock) {
        if (all) subscriptions.values.forEach { bucket -> bucket.forEach { it.trySend(Unit) } }
        else {
            subscriptions[null]?.forEach { it.trySend(Unit) }
            if (group != null) subscriptions[group]?.forEach { it.trySend(Unit) }
        }
    }

    private suspend fun listen() {
        val context = currentCoroutineContext()
        val channels = listOf(router.groupChangedChannel, router.deadlinesChangedChannel, router.outboxReadyChannel)
        try {
            while (context.isActive) {
                try {
                    database.jdbcDataSource.connection.use { connection ->
                        val pg = connection.unwrap(PGConnection::class.java)
                        connection.createStatement().use { statement ->
                            channels.forEach { statement.execute("LISTEN $it") }
                            try {
                                // Repairs the subscribe/read window as well as missed notifications after a disconnect.
                                changed(null, all = true)
                                while (context.isActive) {
                                    // Bounded socket wait so scope cancellation releases the pooled connection.
                                    for (notice in pg.getNotifications(1_000).orEmpty()) {
                                        when (notice.name) {
                                            router.groupChangedChannel ->
                                                changed(runCatching { UUID.fromString(notice.parameter) }.getOrNull())
                                            router.deadlinesChangedChannel, router.outboxReadyChannel -> changed(null)
                                        }
                                    }
                                }
                            } finally {
                                channels.forEach { statement.execute("UNLISTEN $it") }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (context.isActive) logger.warn(failure) { "Event router LISTEN disconnected" }
                    delay(1.seconds)
                }
            }
        } finally {
            closeSubscriptions()
        }
    }

    private fun closeSubscriptions(): Unit = synchronized(lock) {
        closed = true
        subscriptions.values.forEach { bucket -> bucket.forEach { it.close() } }
        subscriptions.clear()
    }

    public override fun close() {
        listener.cancel()
        closeSubscriptions()
    }
}
