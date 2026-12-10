package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import java.sql.Connection
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val logger = KotlinLogging.logger {}

/** A committed wakeup. Delivery must deduplicate [commandId] per agent and wake the session. */
public data class WakeupOutboxEntry(
    public val agentId: AgentId,
    public val commandId: String,
    public val payload: JsonElement,
)

/**
 * One deadline timer and, when a consumer is installed, one outbox dispatcher per backend.
 * The Redis callback must return only after idempotent `:controls` admission and wakeup; the
 * downstream consumer must fence execution by the epoch and pending call ID from the payload.
 */
public class EventRouterWorkers(
    private val database: PostgresDatabase,
    private val router: EventRouter,
    scope: CoroutineScope,
    notifications: EventRouterNotifications,
    private val delivery: (suspend (WakeupOutboxEntry) -> Unit)? = null,
    private val outboxSweepInterval: Duration = 5.seconds,
    private val deliveryTimeout: Duration = 3.seconds,
) : AutoCloseable {
    private val jobs: List<Job>

    init {
        require(outboxSweepInterval.isFinite() && outboxSweepInterval.isPositive())
        require(deliveryTimeout.isFinite() && deliveryTimeout.isPositive())
        jobs = listOfNotNull(
            scope.launch {
                notifications.withChanges { changes ->
                    while (true) {
                        val next = try {
                            if (router.processDue() != 0) Duration.ZERO else router.nextDeadlineDelay()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logger.warn(e) { "Could not process event router deadlines" }
                            delay(1.seconds)
                            continue
                        }
                        when {
                            next == null -> if (changes.receiveCatching().isClosed) break
                            // A due row can be temporarily locked by a concurrent winner/worker.
                            next <= Duration.ZERO -> delay(10.milliseconds)
                            else -> {
                                val closed = withTimeoutOrNull(next) { changes.receiveCatching().isClosed }
                                if (closed == true) break
                            }
                        }
                    }
                }
            },
            delivery?.let { send ->
                scope.launch {
                    notifications.withChanges { changes ->
                        do {
                            try {
                                drain(send)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                logger.warn(e) { "Could not scan the event router wakeup outbox" }
                            }
                        } while (withTimeoutOrNull(outboxSweepInterval) { changes.receiveCatching().isClosed } != true)
                    }
                }
            },
        )
    }

    private suspend fun drain(send: suspend (WakeupOutboxEntry) -> Unit) {
        var after = 0L
        while (true) {
            after = withContext(database.ioDispatcher) {
                database.jdbcDataSource.connection.use { connection ->
                    connection.autoCommit = false
                    try {
                        val (id, wakeup) = connection.claimAfter(after) ?: return@withContext null
                        try {
                            withTimeout(deliveryTimeout) { send(wakeup) }
                        } catch (e: TimeoutCancellationException) {
                            currentCoroutineContext().ensureActive()
                            logger.warn { "Wakeup ${wakeup.commandId} timed out and remains pending" }
                            return@withContext id
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logger.warn(e) { "Wakeup ${wakeup.commandId} remains pending" }
                            return@withContext id
                        }
                        connection.prepareStatement("DELETE FROM pg_wakeup_outbox WHERE id = ?").use {
                            it.setLong(1, id)
                            it.executeUpdate()
                        }
                        connection.commit()
                        id
                    } finally {
                        // Also releases the SKIP LOCKED claim after cancellation or a lost Redis receipt.
                        connection.rollback()
                    }
                }
            } ?: return
        }
    }

    public override fun close() {
        jobs.forEach { it.cancel() }
    }
}

private fun Connection.claimAfter(after: Long): Pair<Long, WakeupOutboxEntry>? =
    prepareStatement(
        """
        SELECT id, agent_id, command_id, payload_json
        FROM pg_wakeup_outbox WHERE id > ?
        ORDER BY id LIMIT 1 FOR UPDATE SKIP LOCKED
        """.trimIndent(),
    ).use { query ->
        query.setLong(1, after)
        query.executeQuery().use { rows ->
            if (!rows.next()) null else rows.getLong(1) to WakeupOutboxEntry(
                AgentId(rows.getInt(2)),
                rows.getString(3),
                Json.parseToJsonElement(rows.getString(4)),
            )
        }
    }
