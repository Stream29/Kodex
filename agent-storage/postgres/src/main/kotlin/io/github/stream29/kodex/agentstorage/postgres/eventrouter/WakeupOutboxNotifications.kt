package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.postgresql.PGConnection
import java.security.MessageDigest
import java.sql.Connection
import java.util.HexFormat
import kotlin.time.Duration
import kotlin.time.TimeSource

/** The schema-scoped channel carrying empty outbox change notifications. */
public fun outboxReadyChannel(schema: String): String =
    "kodex_outbox_ready_" + HexFormat.of().formatHex(
        MessageDigest.getInstance("SHA-256").digest(schema.encodeToByteArray()),
    ).take(24)

/** Uses the worker's connection, outside a transaction, so no second coroutine or connection is needed. */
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
        // Short socket waits bound cancellation latency without adding periodic SQL queries.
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
