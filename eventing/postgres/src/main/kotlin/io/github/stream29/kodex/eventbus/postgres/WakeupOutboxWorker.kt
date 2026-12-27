package io.github.stream29.kodex.eventbus.postgres

import io.github.stream29.kodex.scheduler.postgres.hintAfterCommit
import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentAskEvent
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.TenantRole
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.userContextElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val logger = KotlinLogging.logger {}

public const val ADMISSION_WINDOW_EXPIRED_DEAD_LETTER: String = "ADMISSION_WINDOW_EXPIRED"
public const val DELIVERY_ATTEMPTS_EXHAUSTED_DEAD_LETTER: String = "DELIVERY_ATTEMPTS_EXHAUSTED"

private data class WakeupOutboxEntry(
    val id: Long,
    val agentId: AgentId,
    val commandId: String,
    val payloadJson: String,
    val claimToken: String,
    val attempts: Int,
    val notAfterMs: Long,
)

/** The lease may have been claimed before member removal started. Recheck before admission. */
internal fun JdbcTransaction.wakeupOwner(agent: AgentId, lock: Boolean = false): UserContext? {
    val fence = if (lock) " FOR SHARE OF u" else ""
    return (connection.connection as Connection).prepareStatement(
        """SELECT u.user_id, u.tenant_id, u.tenant_role FROM agents a
           JOIN users u ON (u.user_id, u.tenant_id) = (a.owner_user_id, a.tenant_id)
           WHERE a.agent_id = ? AND u.deleting_at IS NULL$fence""",
    ).use { stmt ->
        stmt.setInt(1, agent.value)
        stmt.executeQuery().use { rows ->
            if (!rows.next()) return null
            val role = when (rows.getString(3)) {
                "owner" -> TenantRole.Owner
                "admin" -> TenantRole.Admin
                "member" -> TenantRole.Member
                else -> error("Invalid tenant role")
            }
            UserContext(UserId(rows.getString(1)), TenantId(rows.getString(2)), role)
        }
    }
}

/** Claim and confirm in separate short transactions, never holding a connection during delivery. */
@OptIn(ExperimentalUuidApi::class)
public class WakeupOutboxWorker(
    private val database: EventDatabase,
    scope: CoroutineScope,
    private val turnStore: TurnStore,
    wakeups: Flow<Unit>? = null,
    private val admissionWindowMs: Long = 30_000L,
    private val claimTtlMs: Long = 10_000L,
    private val batchSize: Int = 32,
    private val maxAttempts: Int = 10,
    private val outboxSweepInterval: Duration = 2.seconds,
    private val deliveryTimeout: Duration = 3.seconds,
    private val onDeadLetterAlert: ((AgentId, String, String) -> Unit)? = null,
) : AutoCloseable {
    private val deduplicationTtlMs: Long = turnStore.deduplicationTtlMs

    init {
        require(admissionWindowMs > 0L) { "admissionWindowMs must be positive: $admissionWindowMs" }
        require(admissionWindowMs < deduplicationTtlMs) {
            "admissionWindowMs ($admissionWindowMs) must be strictly less than System deduplicationTtlMs ($deduplicationTtlMs)."
        }
        require(claimTtlMs > 0L) { "claimTtlMs must be positive: $claimTtlMs" }
        require(batchSize > 0) { "batchSize must be positive: $batchSize" }
        require(maxAttempts > 0) { "maxAttempts must be positive: $maxAttempts" }
        require(outboxSweepInterval.isFinite() && outboxSweepInterval.isPositive())
        require(deliveryTimeout.isFinite() && deliveryTimeout.isPositive())
    }

    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    private val forwarderJob: Job? = wakeups?.let { flow ->
        scope.launch {
            flow.collect { wakeSignal.trySend(Unit) }
        }
    }

    private val job: Job = scope.launch(database.ioDispatcher) {
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                val processed = drainOnce()
                if (processed >= batchSize) continue
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                logger.warn(error) { "WakeupOutboxWorker sweep failed; retrying." }
                delay(minOf(outboxSweepInterval, 500.milliseconds))
                continue
            }
            withTimeoutOrNull(outboxSweepInterval) {
                wakeSignal.receive()
            }
        }
    }

    /** Executes one batch claim-deliver-confirm cycle; returns the number of claimed rows processed. */
    public suspend fun drainOnce(): Int {
        // 1. Sample target Redis TIME ONCE per batch before claiming PG rows.
        val sampledRedisMs = turnStore.currentTimeMs()
        val defaultNotAfterMs = Math.addExact(sampledRedisMs, admissionWindowMs)
        val claimToken = Uuid.random().toString()

        // 2. Short PG claim transaction (per-agent minimum non-dead-letter id, SKIP LOCKED).
        val claimed = database.suspendTransaction {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                """
                WITH per_agent_head AS (
                    SELECT DISTINCT ON (agent_id) id
                    FROM pg_wakeup_outbox
                    WHERE dead_letter_error IS NULL
                    ORDER BY agent_id ASC, id ASC
                ),
                picked AS (
                    SELECT o.id
                    FROM pg_wakeup_outbox o
                    JOIN per_agent_head h ON h.id = o.id
                    JOIN agents a ON a.agent_id = o.agent_id
                    JOIN users u ON (u.user_id, u.tenant_id) = (a.owner_user_id, a.tenant_id)
                    WHERE o.dead_letter_error IS NULL
                      AND u.deleting_at IS NULL
                      AND (o.claim_until IS NULL OR o.claim_until <= statement_timestamp())
                      AND o.next_attempt_at <= statement_timestamp()
                    ORDER BY o.agent_id ASC, o.id ASC
                    LIMIT ?
                    FOR UPDATE OF o SKIP LOCKED
                )
                UPDATE pg_wakeup_outbox o
                SET claim_token = ?,
                    claim_until = statement_timestamp() + (? * interval '1 millisecond'),
                    attempts = o.attempts + 1,
                    not_after_ms = COALESCE(o.not_after_ms, ?)
                FROM picked p
                WHERE o.id = p.id
                RETURNING o.id, o.agent_id, o.command_id, o.payload_json, o.claim_token, o.attempts, o.not_after_ms
                """.trimIndent(),
            ).use { stmt ->
                stmt.setInt(1, batchSize)
                stmt.setString(2, claimToken)
                stmt.setLong(3, claimTtlMs)
                stmt.setLong(4, defaultNotAfterMs)
                stmt.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                WakeupOutboxEntry(
                                    id = rs.getLong(1),
                                    agentId = AgentId(rs.getInt(2)),
                                    commandId = rs.getString(3),
                                    payloadJson = rs.getString(4),
                                    claimToken = rs.getString(5),
                                    attempts = rs.getInt(6),
                                    notAfterMs = rs.getLong(7),
                                ),
                            )
                        }
                    }
                }
            }
        }

        if (claimed.isEmpty()) return 0

        // 3. Deliver per-agent heads concurrently OUTSIDE the claim transaction; isolate per-row failures.
        supervisorScope {
            for (entry in claimed) {
                launch {
                    try {
                        processClaimedEntry(entry)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        logger.warn(error) {
                            "Wakeup outbox row ${entry.id} (${entry.commandId}) for agent ${entry.agentId} failed during settlement; leaving for claim expiry retry."
                        }
                    }
                }
            }
        }
        return claimed.size
    }

    private suspend fun processClaimedEntry(entry: WakeupOutboxEntry) {
        val decoded = try {
            TurnControlJson.decodeFromString(TurnControl.serializer(), entry.payloadJson)
        } catch (error: Exception) {
            val reason = "CORRUPT_PAYLOAD: ${error.message ?: error::class.simpleName}"
            markDeadLetter(entry, reason)
            return
        }

        val outcome: ControlAdmission? = try {
            withTimeoutOrNull(deliveryTimeout) {
                val ask = (decoded as? TurnControl.Steer)?.events?.singleOrNull() as? StableSubagentAskEvent
                val owner = database.suspendTransaction {
                    if (ask != null && !database.agentLocks.isPendingSubagentAsk(this, entry.agentId, ask)) {
                        return@suspendTransaction null
                    }
                    wakeupOwner(entry.agentId)
                } ?: return@withTimeoutOrNull ControlAdmission.AlreadyAccepted
                withContext(userContextElement(owner)) {
                    turnStore.enqueueControl(
                        agentId = entry.agentId,
                        control = decoded,
                        deduplicationScope = ControlDeduplicationScope.System,
                        notAfterMs = entry.notAfterMs,
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logger.warn(error) { "Wakeup ${entry.commandId} delivery error for agent ${entry.agentId}; scheduling retry." }
            null
        }

        when (outcome) {
            ControlAdmission.Accepted, ControlAdmission.AlreadyAccepted -> ackOutboxRow(entry)
            ControlAdmission.PayloadConflict -> markDeadLetter(entry, "CONTROL_CONFLICT")
            ControlAdmission.WindowExpired -> markDeadLetter(entry, ADMISSION_WINDOW_EXPIRED_DEAD_LETTER)
            null -> handleTransientDeliveryFailure(entry)
        }
    }

    private suspend fun ackOutboxRow(entry: WakeupOutboxEntry) {
        database.suspendTransaction { (connection.connection as Connection).deleteClaim(entry) }
    }

    private fun Connection.deleteClaim(entry: WakeupOutboxEntry) {
        prepareStatement("DELETE FROM pg_wakeup_outbox WHERE id = ? AND claim_token = ?").use { stmt ->
            stmt.setLong(1, entry.id)
            stmt.setString(2, entry.claimToken)
            stmt.executeUpdate()
        }
    }

    private suspend fun handleTransientDeliveryFailure(entry: WakeupOutboxEntry) {
        if (entry.attempts >= maxAttempts) {
            markDeadLetter(entry, DELIVERY_ATTEMPTS_EXHAUSTED_DEAD_LETTER)
            return
        }
        val backoffMs = (100L shl (entry.attempts - 1).coerceAtMost(8)).coerceAtMost(5_000L)
        database.suspendTransaction {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                """
                UPDATE pg_wakeup_outbox
                SET claim_token = NULL,
                    claim_until = NULL,
                    next_attempt_at = statement_timestamp() + (? * interval '1 millisecond')
                WHERE id = ? AND claim_token = ? AND dead_letter_error IS NULL
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, backoffMs)
                stmt.setLong(2, entry.id)
                stmt.setString(3, entry.claimToken)
                stmt.executeUpdate()
            }
        }
    }

    private suspend fun markDeadLetter(entry: WakeupOutboxEntry, reason: String) {
        val updated = database.suspendTransaction {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                """
                UPDATE pg_wakeup_outbox
                SET dead_letter_error = ?, claim_token = NULL, claim_until = NULL
                WHERE id = ? AND claim_token = ? AND dead_letter_error IS NULL
                """.trimIndent(),
            ).use { stmt ->
                stmt.setString(1, reason)
                stmt.setLong(2, entry.id)
                stmt.setString(3, entry.claimToken)
                stmt.executeUpdate()
            }
        }
        if (updated > 0) {
            logger.error { "Wakeup outbox row ${entry.id} (${entry.commandId}) for agent ${entry.agentId} dead-lettered: $reason" }
            onDeadLetterAlert?.invoke(entry.agentId, entry.commandId, reason)
        }
    }

    public suspend fun closeAndJoin() {
        withContext(NonCancellable) {
            forwarderJob?.cancelAndJoin()
            job.cancelAndJoin()
        }
    }

    public override fun close() {
        forwarderJob?.cancel()
        job.cancel()
    }
}

public data class OutboxDeadLetterRecord(
    public val id: Long,
    public val agentId: AgentId,
    public val commandId: String,
    public val attempts: Int,
    public val error: String,
    public val notAfterMs: Long? = null,
)

public fun Connection.scanActionableOutboxDeadLetters(limit: Int = 100): List<OutboxDeadLetterRecord> =
    prepareStatement(
        """
        SELECT id, agent_id, command_id, attempts, dead_letter_error, not_after_ms
        FROM pg_wakeup_outbox
        WHERE dead_letter_error IS NOT NULL
        ORDER BY id ASC
        LIMIT ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setInt(1, limit)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    add(
                        OutboxDeadLetterRecord(
                            id = rs.getLong(1),
                            agentId = AgentId(rs.getInt(2)),
                            commandId = rs.getString(3),
                            attempts = rs.getInt(4),
                            error = rs.getString(5),
                            notAfterMs = (rs.getObject(6) as? Number)?.toLong(),
                        ),
                    )
                }
            }
        }
    }

public fun JdbcTransaction.redriveOutboxDeadLetter(
    outboxRowId: Long,
    currentRedisTimeMs: Long,
): Boolean {
    require(currentRedisTimeMs >= 0L) { "currentRedisTimeMs must be non-negative: $currentRedisTimeMs" }
    val updated = (connection.connection as Connection).prepareStatement(
        """
        UPDATE pg_wakeup_outbox
        SET dead_letter_error = NULL,
            claim_token = NULL,
            claim_until = NULL,
            attempts = 0,
            next_attempt_at = statement_timestamp()
        WHERE id = ?
          AND dead_letter_error = ?
          AND (not_after_ms IS NULL OR not_after_ms > ?)
        """.trimIndent(),
    ).use { stmt ->
        stmt.setLong(1, outboxRowId)
        stmt.setString(2, DELIVERY_ATTEMPTS_EXHAUSTED_DEAD_LETTER)
        stmt.setLong(3, currentRedisTimeMs)
        stmt.executeUpdate()
    }
    if (updated == 1) hintAfterCommit(OutboxReady)
    return updated == 1
}
