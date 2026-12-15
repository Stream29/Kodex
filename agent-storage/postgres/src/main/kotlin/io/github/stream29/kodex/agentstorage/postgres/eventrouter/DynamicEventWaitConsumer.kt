package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.postgres.LockOrderDriftException
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.RowLockMode
import io.github.stream29.kodex.agentstorage.postgres.TreeLockMode
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeLocks
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.agentstorage.postgres.pgClockTimestamp
import io.github.stream29.kodex.agentstorage.postgres.suspendTransactionRetryingDrift
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.scheduler.postgres.SchedulerDiagnostic
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.sql.Connection
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

private val WaitConsumerLogger = KotlinLogging.logger {}

/** Diagnostic evidence only. Only WakeupOutboxWorker may derive a retry. */
public enum class OrphanWaitEvidence { StillInQueueOrAdmitted, ProvablyOrphaned, Uncertain }

private const val Exhausted = """
    (status = 'dead_letter'
      OR (status = 'claimed' AND attempt >= max_attempts AND lease_until <= statement_timestamp()))
"""
private const val ExhaustedExpiry = "kind = 'await.expire' AND $Exhausted"
private const val ExhaustedFire = "kind = 'schedule.fire' AND $Exhausted"

private data class FailedFire(val event: DynamicEventId.Fired, val reason: String) {
    val eventId = event.encode()
}

/** Unconsumed resolved managed wait discovered during recovery sweeps. */
public data class UnconsumedResolvedWait(
    public val awaitId: AwaitId,
    public val agentId: AgentId,
    public val mode: EventWaitMode,
    public val hasLiveOutboxRow: Boolean,
    public val deadLetterError: String?,
    public val hasRetryIssued: Boolean = false,
    public val diagnosticReason: String? = null,
)

/**
 * Independent managed Wait consumer (`mode IN ('builtin', 'acp')`) living in `agent-storage/postgres`.
 *
 * Driven by [wakeups] (from [PostgresListenHub.dynamicEventWakeups]) plus a bounded periodic sweep:
 * 1. Scans unresolved managed waits whose target event has occurred using `idx_event_awaits_managed_pending`
 *    and `idx_event_interests_wait_event`.
 * 2. Resolves each wait strictly in §四.1 Receiver-Tree lock order (`ReceiverTree Shared -> ReceiverAgent KEY SHARE
 *    -> W FOR UPDATE -> target dynamic_events C ↑`), never locking the emitter tree.
 * 3. Periodically audits resolved-but-unconsumed managed waits (`idx_event_awaits_managed_resolved_unconsumed`)
 *    and delegates optional recovery verification to [onUnconsumedResolvedWait].
 *
 * Scheduler failure recovery also covers external and `ask_creator` waits.
 */
public class DynamicEventWaitConsumer(
    private val database: PostgresDatabase,
    scope: CoroutineScope,
    wakeups: Flow<Unit>? = null,
    private val batchLimit: Int = 64,
    private val sweepInterval: Duration = 2.seconds,
    private val eventRetention: Duration = DefaultOccurredEventRetention,
    private val awaitRetention: Duration = DefaultAwaitResultRetention,
    private val acpControlEncoder: ((EventAwaitRecord, EventOutcome) -> TurnControl)? = null,
    private val onUnconsumedResolvedWait: (suspend (UnconsumedResolvedWait) -> Unit)? = null,
    schedulerDeadLetters: Flow<SchedulerDiagnostic.DeadLettered>? = null,
    private val inspectOrphanWait: (suspend (UnconsumedResolvedWait) -> OrphanWaitEvidence)? = null,
) : AutoCloseable {
    init {
        require(batchLimit > 0)
        require(sweepInterval.isFinite() && sweepInterval.isPositive())
    }

    private val schema = database.config.schema
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    private val forwarderJob: Job? = wakeups?.let { flow ->
        scope.launch {
            flow.collect { wakeSignal.trySend(Unit) }
        }
    }

    private val deadLetterForwarder = schedulerDeadLetters?.let { flow ->
        scope.launch {
            flow.collect {
                val kind = it.record.id.kind
                if (kind == ExpireAwaitJob.kind || kind == FireScheduleJob.kind) triggerWake()
            }
        }
    }

    private val job: Job = scope.launch(database.ioDispatcher) {
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                sweepDeadLetteredJobs()
                drainReadyManagedWaits()
                auditUnconsumedResolvedWaits()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                WaitConsumerLogger.warn(error) { "Independent Wait consumer sweep failed; retrying." }
                delay(sweepInterval)
                continue
            }
            withTimeoutOrNull(sweepInterval) {
                wakeSignal.receive()
            }
        }
    }

    /** Runs one complete drain of currently ready managed waits (also callable directly from tests). */
    public suspend fun drainReadyManagedWaits(): Int {
        var resolvedCount = 0
        var afterAwaitId = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val candidates = database.suspendTransaction {
                val jdbc = connection.connection as Connection
                jdbc.prepareStatement(
                    """
                    SELECT DISTINCT w.await_id
                    FROM event_awaits w
                    JOIN event_interests i ON i.await_id = w.await_id
                    JOIN dynamic_events e ON e.event_id = i.event_id
                    WHERE w.result_json IS NULL
                      AND w.await_id > ?
                      AND w.mode IN ('builtin', 'acp')
                      AND e.occurred_at IS NOT NULL
                    ORDER BY w.await_id ASC
                    LIMIT ?
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.setLong(1, afterAwaitId)
                    stmt.setInt(2, batchLimit)
                    stmt.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(AwaitId(rs.getLong(1))) }
                    }
                }
            }
            if (candidates.isEmpty()) break
            afterAwaitId = candidates.last().value
            for (awaitId in candidates) {
                currentCoroutineContext().ensureActive()
                if (resolveManagedWaitById(awaitId)) {
                    resolvedCount++
                }
            }
            if (candidates.size < batchLimit) break
        }
        return resolvedCount
    }

    private fun JdbcTransaction.lockRecipientWait(awaitId: AwaitId): EventAwaitRecord? {
        val jdbc = connection.connection as Connection
        val preAgentId = jdbc.prepareStatement("SELECT agent_id FROM event_awaits WHERE await_id = ?").use { stmt ->
            stmt.setLong(1, awaitId.value)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                rs.getInt(1).let { if (rs.wasNull()) null else AgentId(it) }
            }
        }
        if (preAgentId != null) {
            val preRootId = lookupRootAgentId(preAgentId) ?: throw LockOrderDriftException("Missing recipient $preAgentId")
            acquireSessionTreeLocks(mapOf(preRootId to TreeLockMode.Shared))
            val lockedAgent = lockAgentsAscending(mapOf(preAgentId to RowLockMode.KeyShare))[preAgentId]
            if (lockedAgent?.rootAgentId != preRootId) {
                throw LockOrderDriftException("Wait $awaitId recipient $preAgentId root drifted.")
            }
        }
        val wait = lockEventAwaitsAscending(listOf(awaitId))[awaitId] ?: return null
        if (wait.agentId != preAgentId) throw LockOrderDriftException("Wait $awaitId recipient drifted.")
        return wait
    }

    public suspend fun resolveManagedWaitById(awaitId: AwaitId): Boolean = resolvePending(awaitId, null)

    public suspend fun recoverDeadLetteredExpireWait(awaitId: AwaitId, reason: String): Boolean =
        resolvePending(awaitId, reason)

    public suspend fun sweepDeadLetteredJobs(): Int =
        sweepDeadLetteredFireJobs() + sweepDeadLetteredExpireJobs()

    private suspend fun sweepDeadLetteredFireJobs(): Int {
        var afterKey = ""
        var count = 0
        do {
            val page = database.suspendTransaction {
                (connection.connection as Connection).prepareStatement(
                    """
                    SELECT job_key, fire_seq, last_error FROM scheduled_jobs
                    WHERE $ExhaustedFire AND job_key > ? ORDER BY job_key LIMIT ?
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.setString(1, afterKey)
                    stmt.setInt(2, batchLimit)
                    stmt.executeQuery().use { rs ->
                        buildList {
                            while (rs.next()) add(Triple(rs.getString(1), rs.getLong(2), rs.getString(3)))
                        }
                    }
                }
            }
            for ((key, seq, error) in page) {
                afterKey = key
                val id = key.toLongOrNull()?.takeIf { it > 0 && it.toString() == key } ?: continue
                val fire = FailedFire(DynamicEventId.Fired(id, seq), "SCHEDULE_FIRE_DEAD_LETTER: ${error ?: "schedule.fire exhausted"}")
                count += resolveFireSubscribers(fire)
            }
        } while (page.size == batchLimit)
        return count
    }

    private suspend fun resolveFireSubscribers(fire: FailedFire): Int {
        var afterAwaitId = 0L
        var count = 0
        do {
            val page = database.suspendTransaction {
                (connection.connection as Connection).prepareStatement(
                    """
                    SELECT w.await_id FROM event_interests i JOIN event_awaits w ON w.await_id = i.await_id
                    WHERE i.event_id = ? AND w.result_json IS NULL AND w.await_id > ?
                    ORDER BY w.await_id LIMIT ?
                    """.trimIndent(),
                ).use { stmt ->
                    stmt.setString(1, fire.eventId)
                    stmt.setLong(2, afterAwaitId)
                    stmt.setInt(3, batchLimit)
                    stmt.executeQuery().use { rs -> buildList { while (rs.next()) add(AwaitId(rs.getLong(1))) } }
                }
            }
            for (id in page) {
                currentCoroutineContext().ensureActive()
                afterAwaitId = id.value
                if (resolvePending(id, null, fire)) count++
            }
        } while (page.size == batchLimit)
        return count
    }

    private fun Connection.isExhaustedFire(fire: FailedFire, lock: Boolean): Boolean =
        prepareStatement(
            "SELECT 1 FROM scheduled_jobs WHERE $ExhaustedFire AND job_key = ? AND fire_seq = ?" +
                if (lock) " FOR SHARE" else "",
        ).use { stmt ->
            stmt.setString(1, fire.event.scheduleId.toString())
            stmt.setLong(2, fire.event.fireSeq)
            stmt.executeQuery().use { it.next() }
        }

    public suspend fun sweepDeadLetteredExpireJobs(): Int {
        var afterKey = ""
        var count = 0
        do {
            val page = database.suspendTransaction {
                (connection.connection as Connection).prepareStatement(
                    "SELECT job_key, last_error FROM scheduled_jobs WHERE $ExhaustedExpiry AND job_key > ? ORDER BY job_key LIMIT ?",
                ).use { stmt ->
                    stmt.setString(1, afterKey)
                    stmt.setInt(2, batchLimit)
                    stmt.executeQuery().use { rs ->
                        buildList { while (rs.next()) add(rs.getString(1) to (rs.getString(2) ?: "await.expire exhausted")) }
                    }
                }
            }
            for ((key, reason) in page) {
                afterKey = key
                val id = key.toLongOrNull()?.takeIf { it > 0 && it.toString() == key } ?: continue
                if (recoverDeadLetteredExpireWait(AwaitId(id), reason)) count++
            }
        } while (page.size == batchLimit)
        return count
    }

    private suspend fun resolvePending(awaitId: AwaitId, failure: String?, fire: FailedFire? = null): Boolean =
        database.suspendTransactionRetryingDrift {
            val jdbc = connection.connection as Connection
            val wait = lockRecipientWait(awaitId)
            if (failure != null) {
                val exhausted = jdbc.prepareStatement("SELECT 1 FROM scheduled_jobs WHERE $ExhaustedExpiry AND job_key = ?").use {
                    it.setString(1, awaitId.value.toString())
                    it.executeQuery().use { rs -> rs.next() }
                }
                if (!exhausted) return@suspendTransactionRetryingDrift false
            }
            if (wait == null || wait.resultJson != null || (failure == null && fire == null && !wait.mode.isManaged)) {
                if (failure != null) deleteExhaustedExpiry(jdbc, awaitId)
                return@suspendTransactionRetryingDrift false
            }

            // Level 6: Lock all competing target events + private timeout in COLLATE "C" ascending order.
            val targetEvents = findEventsByWaitsUnlocked(jdbc, listOf(awaitId)) + DynamicEventId.Timeout(awaitId).encode()
            val lockedEvents = lockDynamicEventsAscending(targetEvents)
            if (fire != null && (fire.eventId !in targetEvents || !jdbc.isExhaustedFire(fire, lock = false))) {
                return@suspendTransactionRetryingDrift false
            }
            // resolveWaitInTx gives every occurred target priority over delivery failure.
            val failedFire = fire?.takeUnless { lockedEvents[it.eventId]?.isOccurred == true }

            val now = pgClockTimestamp()
            val resolution = resolveWaitInTx(
                schema = schema,
                wait = wait,
                lockedEvents = lockedEvents,
                now = now,
                directConsume = false,
                deliveryFailedReason = failure ?: failedFire?.reason,
                cancelExpiryJob = failure == null,
                acpControlEncoder = acpControlEncoder,
                eventRetention = eventRetention,
                awaitRetention = awaitRetention,
            )
            // Level 9 comes last. A concurrent redrive must roll back the entire freeze.
            if (failedFire != null && !jdbc.isExhaustedFire(failedFire, lock = true)) {
                throw LockOrderDriftException("Schedule job for ${failedFire.eventId} changed during recovery.")
            }
            if (failure != null && !deleteExhaustedExpiry(jdbc, awaitId)) {
                throw LockOrderDriftException("Expiry job for $awaitId changed during recovery.")
            }
            resolution is WaitResolutionResult.Resolved
        }

    private fun deleteExhaustedExpiry(jdbc: Connection, awaitId: AwaitId): Boolean =
        jdbc.prepareStatement("DELETE FROM scheduled_jobs WHERE $ExhaustedExpiry AND job_key = ?").use {
            it.setString(1, awaitId.value.toString())
            it.executeUpdate() == 1
        }

    /** Audits resolved-but-unconsumed managed waits using `idx_event_awaits_managed_resolved_unconsumed`. */
    public suspend fun auditUnconsumedResolvedWaits(): List<UnconsumedResolvedWait> {
        val rows = mutableListOf<UnconsumedResolvedWait>()
        var afterAwaitId = 0L
        do {
            val page = readAuditPage(afterAwaitId)
            for (item in page) {
                currentCoroutineContext().ensureActive()
                afterAwaitId = item.awaitId.value
                rows += item
                if (item.hasLiveOutboxRow) continue
                try {
                    val reason = item.deadLetterError?.let { "OUTBOX_DEAD_LETTER: $it" }
                        ?: when (inspectOrphanWait?.invoke(item) ?: OrphanWaitEvidence.Uncertain) {
                            OrphanWaitEvidence.ProvablyOrphaned -> "ORPHAN_MISSING_FROM_QUEUE"
                            OrphanWaitEvidence.Uncertain -> "UNCERTAIN_QUEUE_EVIDENCE"
                            OrphanWaitEvidence.StillInQueueOrAdmitted -> continue
                        }
                    val diagnostic = item.copy(diagnosticReason = reason)
                    rows[rows.lastIndex] = diagnostic
                    onUnconsumedResolvedWait?.invoke(diagnostic) ?: WaitConsumerLogger.error {
                        "Unconsumed wait ${item.awaitId} for ${item.agentId}: $reason (retryIssued=${item.hasRetryIssued})"
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    WaitConsumerLogger.error(error) { "Could not audit wait ${item.awaitId}" }
                }
            }
        } while (page.size == batchLimit)
        return rows
    }

    private suspend fun readAuditPage(afterAwaitId: Long): List<UnconsumedResolvedWait> =
        database.suspendTransaction {
            val jdbc = connection.connection as Connection
            jdbc.prepareStatement(
                """
                SELECT w.await_id, w.agent_id, w.mode,
                       EXISTS (
                           SELECT 1 FROM pg_wakeup_outbox o
                           WHERE o.agent_id = w.agent_id
                             AND (o.command_id = ('wait:' || w.await_id::text)
                                  OR o.command_id LIKE ('wait-retry:' || w.await_id::text || ':%'))
                             AND o.dead_letter_error IS NULL
                       ) AS has_live_outbox,
                       (
                           SELECT o.dead_letter_error FROM pg_wakeup_outbox o
                           WHERE o.agent_id = w.agent_id
                             AND (o.command_id = ('wait:' || w.await_id::text)
                                  OR o.command_id LIKE ('wait-retry:' || w.await_id::text || ':%'))
                             AND o.dead_letter_error IS NOT NULL
                             AND o.dead_letter_error <> 'WAIT_RETRY_ISSUED'
                           ORDER BY o.id DESC
                           LIMIT 1
                       ) AS dead_letter_error,
                       EXISTS (
                           SELECT 1 FROM pg_wakeup_outbox o
                           WHERE o.agent_id = w.agent_id
                             AND (o.command_id LIKE ('wait-retry:' || w.await_id::text || ':%')
                                  OR (o.command_id = ('wait:' || w.await_id::text)
                                      AND o.dead_letter_error = 'WAIT_RETRY_ISSUED'))
                       ) AS has_retry_issued
                FROM event_awaits w
                WHERE w.result_json IS NOT NULL
                  AND w.await_id > ?
                  AND w.consumed_at IS NULL
                  AND w.mode IN ('builtin', 'acp')
                ORDER BY w.await_id ASC
                LIMIT ?
                """.trimIndent(),
            ).use { stmt ->
                stmt.setLong(1, afterAwaitId)
                stmt.setInt(2, batchLimit)
                stmt.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                UnconsumedResolvedWait(
                                    awaitId = AwaitId(rs.getLong(1)),
                                    agentId = AgentId(rs.getInt(2)),
                                    mode = EventWaitMode.fromWireName(rs.getString(3)),
                                    hasLiveOutboxRow = rs.getBoolean(4),
                                    deadLetterError = rs.getString(5),
                                    hasRetryIssued = rs.getBoolean(6),
                                ),
                            )
                        }
                    }
                }
            }
        }

    public fun triggerWake() {
        wakeSignal.trySend(Unit)
    }

    public suspend fun closeAndJoin() {
        withContext(NonCancellable) {
            forwarderJob?.cancelAndJoin()
            deadLetterForwarder?.cancelAndJoin()
            job.cancelAndJoin()
        }
    }

    override fun close() {
        forwarderJob?.cancel()
        deadLetterForwarder?.cancel()
        job.cancel()
    }
}
