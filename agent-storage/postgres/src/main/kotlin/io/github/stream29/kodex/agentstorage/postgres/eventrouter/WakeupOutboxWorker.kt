package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.postgres.COMPLETION_GUARD_PREFIX
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.sql.Connection
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}

/** Durable timeout identity within an Agent's revert generation. */
public fun awaitTimeoutCommandId(revertClock: RevertClock, callId: String): String =
    "await-timeout:${revertClock.value}:$callId"

public data class WakeupOutboxEntry(
    public val agentId: AgentId,
    public val commandId: String,
    public val payload: JsonElement,
)

/**
 * Dispatches committed outbox rows using one coroutine and one LISTEN connection per worker.
 * [delivery] must return only after idempotent admission and wakeup, deduplicating by agent and
 * command ID. It must not wait for the consuming turn to finish: the outbox row stays locked
 * until delivery returns and the worker deletes it.
 */
public class WakeupOutboxWorker(
    private val database: PostgresDatabase,
    scope: CoroutineScope,
    private val delivery: suspend (WakeupOutboxEntry) -> Unit,
    private val outboxSweepInterval: Duration = 5.seconds,
    private val deliveryTimeout: Duration = 3.seconds,
) : AutoCloseable {
    init {
        require(outboxSweepInterval.isFinite() && outboxSweepInterval.isPositive())
        require(deliveryTimeout.isFinite() && deliveryTimeout.isPositive())
    }

    private val job = scope.launch(database.ioDispatcher) {
        while (true) {
            ensureActive()
            try {
                database.jdbcDataSource.connection.use { connection ->
                    WakeupOutboxNotifications(connection, database.config.schema).use { notifications ->
                        while (true) {
                            ensureActive()
                            // Read before draining so a row crossing its deadline mid-scan cannot
                            // disappear between the due scan and the next-future lookup.
                            val started = TimeSource.Monotonic.markNow()
                            val nextFuture = connection.nextFutureDelay()
                            val hadFailure = connection.drainDue()
                            val next = nextFuture?.let { it - started.elapsedNow() } ?: outboxSweepInterval
                            val wait = minOf(outboxSweepInterval, next)
                            notifications.waitForChange(wait)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "Could not process the PostgreSQL wakeup outbox" }
                delay(outboxSweepInterval)
            }
        }
    }

    private suspend fun Connection.drainDue(): Boolean {
        var after = 0L
        var hadFailure = false
        autoCommit = false
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val row = claimDueAfter(after) ?: return hadFailure
                after = row.id
                val delivered = try {
                    val entry = WakeupOutboxEntry(row.agentId, row.commandId, Json.parseToJsonElement(row.payload))
                    val completed = withTimeoutOrNull(deliveryTimeout) {
                        delivery(entry)
                        true
                    } ?: false
                    if (!completed) logger.warn { "Wakeup ${row.commandId} timed out and remains pending" }
                    completed
                } catch (e: Exception) {
                    // Propagate worker shutdown, but a callback-local failure (including its own
                    // cancellation) must not stop the scan or block later rows.
                    currentCoroutineContext().ensureActive()
                    logger.warn(e) { "Wakeup ${row.commandId} remains pending" }
                    false
                }
                if (delivered) {
                    prepareStatement("DELETE FROM pg_wakeup_outbox WHERE id = ?").use {
                        it.setLong(1, row.id)
                        it.executeUpdate()
                    }
                    commit()
                } else {
                    rollback()
                    hadFailure = true
                }
            }
        } finally {
            rollback()
            autoCommit = true
        }
    }

    public override fun close() {
        job.cancel()
    }
}

private data class ClaimedWakeup(val id: Long, val agentId: AgentId, val commandId: String, val payload: String)

private fun Connection.claimDueAfter(after: Long): ClaimedWakeup? =
    prepareStatement(
        """
        SELECT id, agent_id, command_id, payload_json
        FROM pg_wakeup_outbox
        WHERE deliver_after <= statement_timestamp() AND id > ?
          AND command_id NOT LIKE '$COMPLETION_GUARD_PREFIX%'
        ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED
        """.trimIndent(),
    ).use { query ->
        query.setLong(1, after)
        query.executeQuery().use { rows ->
            if (!rows.next()) null else ClaimedWakeup(rows.getLong(1), AgentId(rows.getInt(2)), rows.getString(3), rows.getString(4))
        }
    }

internal fun Connection.nextFutureDelay(): Duration? =
    createStatement().use { query ->
        query.executeQuery(
            """
            SELECT extract(epoch FROM (min(deliver_after) - clock_timestamp()))
            FROM pg_wakeup_outbox WHERE deliver_after > clock_timestamp()
              AND command_id NOT LIKE '$COMPLETION_GUARD_PREFIX%'
            """.trimIndent(),
        ).use { rows ->
            check(rows.next())
            val seconds = rows.getDouble(1)
            if (rows.wasNull()) null else seconds.seconds
        }
    }
