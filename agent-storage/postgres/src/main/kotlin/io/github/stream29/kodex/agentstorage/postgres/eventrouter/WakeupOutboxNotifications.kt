package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.postgresql.PGConnection
import java.sql.Connection
import kotlin.time.Duration
import kotlin.time.TimeSource

/** Uses a caller-owned connection, outside a transaction, for standalone tests without [PostgresListenHub]. */
internal class WakeupOutboxNotifications(
    private val connection: Connection,
    schema: String,
) : AutoCloseable {
    private val channel = outboxReadyChannel(schema)
    private val pg = connection.unwrap(PGConnection::class.java)

    init {
        connection.createStatement().use { it.execute("LISTEN $channel") }
    }

    suspend fun waitForChange(maxWait: Duration) {
        val started = TimeSource.Monotonic.markNow()
        while (true) {
            currentCoroutineContext().ensureActive()
            val remaining = maxWait - started.elapsedNow()
            if (remaining <= Duration.ZERO) return
            val waitMillis = remaining.inWholeMilliseconds.coerceIn(1L, 1_000L).toInt()
            if (pg.getNotifications(waitMillis).orEmpty().any { it.name == channel }) return
        }
    }

    override fun close() {
        connection.createStatement().use { it.execute("UNLISTEN $channel") }
    }
}
