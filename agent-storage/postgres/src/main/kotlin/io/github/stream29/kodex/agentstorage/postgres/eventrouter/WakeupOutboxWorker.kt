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
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.sql.Connection
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource

private val logger = KotlinLogging.logger {}
private const val OutboxListenMinPoolSize = 6
private val ShortPollMaxInterval: Duration = 100.milliseconds

/** Durable timeout identity within an Agent's revert generation. */
public fun awaitTimeoutCommandId(revertClock: RevertClock, callId: String): String =
    "await-timeout:${revertClock.value}:$callId"

public data class WakeupOutboxEntry(
    public val agentId: AgentId,
    public val commandId: String,
    public val payload: JsonElement,
)

/**
 * Dispatches committed outbox rows using one coroutine per worker.
 *
 * When the application pool has at least 6 connections (`maximumPoolSize >= 6`), the worker pins a
 * dedicated `LISTEN` connection. On smaller pools (`maximumPoolSize < 6`), it uses short polling
 * with a monotonic checkout deadline and step budget, yielding the connection back to HikariCP
 * between slices.
 *
 * [delivery] receives the worker's currently locked JDBC [Connection] so pre-checks run on the same
 * connection without borrowing a second pool slot. It must return only after idempotent admission
 * and wakeup, deduplicating by agent and command ID, and must not wait for the consuming turn to
 * finish.
 */
public class WakeupOutboxWorker(
    private val database: PostgresDatabase,
    scope: CoroutineScope,
    private val delivery: suspend (Connection, WakeupOutboxEntry) -> Unit,
    private val outboxSweepInterval: Duration = 5.seconds,
    private val deliveryTimeout: Duration = 3.seconds,
) : AutoCloseable {
    init {
        require(outboxSweepInterval.isFinite() && outboxSweepInterval.isPositive())
        require(deliveryTimeout.isFinite() && deliveryTimeout.isPositive())
    }

    private val job = scope.launch(database.ioDispatcher) {
        if (database.config.appPool.maximumPoolSize >= OutboxListenMinPoolSize) {
            runListenLoop()
        } else {
            runShortPollLoop()
        }
    }

    private suspend fun runListenLoop() {
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                database.jdbcDataSource.connection.use { connection ->
                    WakeupOutboxNotifications(connection, database.config.schema).use { notifications ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            // Read before draining so a row crossing its deadline mid-scan cannot
                            // disappear between the due scan and the next-future lookup.
                            val started = TimeSource.Monotonic.markNow()
                            val nextFuture = connection.nextFutureDelay()
                            connection.drainDue(
                                startAfter = 0L,
                                maxSteps = Int.MAX_VALUE,
                                borrowDeadline = null,
                                commitBuffer = Duration.ZERO,
                            )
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

    private suspend fun runShortPollLoop() {
        val poolConfig = database.config.appPool
        val maxStepsPerBorrow = if (poolConfig.maximumPoolSize <= 2) 1 else 8
        // Keep the monotonic borrow budget strictly below connectionTimeoutMillis / 4 (even at the
        // 250ms pool minimum: 250 / 5 = 50ms < 62.5ms) and reserve a buffer for commit/rollback.
        val borrowBudgetMillis = (poolConfig.connectionTimeoutMillis / 5L).coerceAtLeast(25L)
        val commitBufferMillis = (borrowBudgetMillis / 5L).coerceIn(10L, 100L)
            .coerceAtMost((borrowBudgetMillis - 1L).coerceAtLeast(0L))
        val borrowBudget = borrowBudgetMillis.milliseconds
        val commitBuffer = commitBufferMillis.milliseconds
        val pollCap = minOf(outboxSweepInterval, ShortPollMaxInterval)

        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                var after = 0L
                val sweepStarted = TimeSource.Monotonic.markNow()
                var nextFuture: Duration? = null
                var exhausted = false
                while (!exhausted) {
                    currentCoroutineContext().ensureActive()
                    val outcome = database.jdbcDataSource.connection.use { connection ->
                        val borrowDeadline = TimeSource.Monotonic.markNow() + borrowBudget
                        if (after == 0L) {
                            // Capture the earliest future row before draining the sweep.
                            nextFuture = connection.nextFutureDelay()
                        }
                        connection.drainDue(
                            startAfter = after,
                            maxSteps = maxStepsPerBorrow,
                            borrowDeadline = borrowDeadline,
                            commitBuffer = commitBuffer,
                        )
                    }
                    after = outcome.lastId
                    exhausted = outcome.exhausted
                    if (!exhausted) {
                        // Return the connection and yield so contending transactions can acquire it.
                        yield()
                    }
                }
                val next = nextFuture?.let { it - sweepStarted.elapsedNow() } ?: pollCap
                val wait = minOf(pollCap, next)
                if (wait > Duration.ZERO) {
                    delay(wait)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn(e) { "Could not process the PostgreSQL wakeup outbox" }
                delay(minOf(outboxSweepInterval, ShortPollMaxInterval))
            }
        }
    }

    private suspend fun Connection.drainDue(
        startAfter: Long,
        maxSteps: Int,
        borrowDeadline: TimeMark?,
        commitBuffer: Duration,
    ): DrainOutcome {
        var after = startAfter
        var steps = 0
        var hadFailure = false
        autoCommit = false
        try {
            while (steps < maxSteps) {
                currentCoroutineContext().ensureActive()
                if (borrowDeadline != null && borrowDeadline.remainingForDelivery(commitBuffer) <= Duration.ZERO) {
                    return DrainOutcome(lastId = after, exhausted = false, hadFailure = hadFailure)
                }
                val row = claimDueAfter(after) ?: return DrainOutcome(lastId = after, exhausted = true, hadFailure = hadFailure)
                after = row.id
                steps++
                val effectiveTimeout = if (borrowDeadline == null) {
                    deliveryTimeout
                } else {
                    val remaining = borrowDeadline.remainingForDelivery(commitBuffer)
                    if (remaining <= Duration.ZERO) {
                        rollback()
                        logger.warn { "Wakeup ${row.commandId} skipped due to exhausted pool borrow budget" }
                        return DrainOutcome(lastId = after, exhausted = false, hadFailure = true)
                    }
                    minOf(deliveryTimeout, remaining)
                }
                val delivered = try {
                    val entry = WakeupOutboxEntry(row.agentId, row.commandId, Json.parseToJsonElement(row.payload))
                    val completed = withTimeoutOrNull(effectiveTimeout) {
                        delivery(this@drainDue, entry)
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
            return DrainOutcome(lastId = after, exhausted = false, hadFailure = hadFailure)
        } finally {
            rollback()
            autoCommit = true
        }
    }

    public override fun close() {
        job.cancel()
    }
}

private data class DrainOutcome(
    val lastId: Long,
    val exhausted: Boolean,
    val hadFailure: Boolean,
)

private fun TimeMark.remainingForDelivery(commitBuffer: Duration): Duration =
    -elapsedNow() - commitBuffer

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
