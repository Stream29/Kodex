package io.github.stream29.kodex.agentstorage.postgres.eventrouter

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.postgres.LockOrderDriftException
import io.github.stream29.kodex.agentstorage.postgres.RowLockMode
import io.github.stream29.kodex.agentstorage.postgres.TreeLockMode
import io.github.stream29.kodex.agentstorage.postgres.acquireSessionTreeLocks
import io.github.stream29.kodex.agentstorage.postgres.lockAgentsAscending
import io.github.stream29.kodex.agentstorage.postgres.lookupRootAgentId
import io.github.stream29.kodex.agentstorage.postgres.normalizeToPostgresMicros
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobCodec
import io.github.stream29.kodex.scheduler.contract.JobDefinition
import io.github.stream29.kodex.scheduler.contract.JobKey
import io.github.stream29.kodex.scheduler.contract.JobKind
import io.github.stream29.kodex.scheduler.contract.JobRef
import io.github.stream29.kodex.scheduler.contract.RetryPolicy
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.postgres.PgEffect
import io.github.stream29.kodex.scheduler.postgres.PgHandlers
import io.github.stream29.kodex.scheduler.postgres.withJobs
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.time.OffsetDateTime
import java.time.ZoneOffset
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toJavaInstant
import kotlin.time.toKotlinInstant

/** L0 `JobDefinition` for `await.expire`: fires once per wait deadline and resolves `W` (`cancelExpiryJob = false`). */
public object ExpireAwaitJob : JobDefinition<Long> {
    override val kind: JobKind = JobKind("await.expire")
    override val codec: JobCodec<Long> = object : JobCodec<Long> {
        override fun encode(value: Long): String = value.toString()
        override fun decode(encoded: String): Long = encoded.toLong()
    }
    override val retry: RetryPolicy = RetryPolicy(attempts = 8, base = 1.seconds, cap = 30.seconds)
    override fun key(value: Long): JobKey = JobKey(value.toString())
}

/** L0 `JobDefinition` for `events.gc:global`: fixed-delay batch GC for expired occurred events & retained awaits. */
public object CollectEventsJob : JobDefinition<Unit> {
    override val kind: JobKind = JobKind("events.gc")
    override val codec: JobCodec<Unit> = object : JobCodec<Unit> {
        override fun encode(value: Unit): String = "{}"
        override fun decode(encoded: String) = Unit
    }
    override val retry: RetryPolicy = RetryPolicy(attempts = 6, base = 5.seconds, cap = 60.seconds)
    override fun key(value: Unit): JobKey = JobKey("global")
}

public fun JobDefinition<Long>.ref(awaitId: Long): JobRef<Long> = JobRef(this, JobKey(awaitId.toString()))

/** Shared L0 kind for `schedule.fire` so session tree deletion can cancel schedule jobs in Level 9 order. */
public object FireScheduleJob : JobDefinition<Long> {
    override val kind: JobKind = JobKind("schedule.fire")
    override val codec: JobCodec<Long> = object : JobCodec<Long> {
        override fun encode(value: Long): String = value.toString()
        override fun decode(encoded: String): Long = encoded.toLong()
    }
    override val retry: RetryPolicy = RetryPolicy(attempts = 6, base = 5.seconds, cap = 60.seconds)
    override fun key(value: Long): JobKey = JobKey(value.toString())
}

/** Builds a Level 9 [JobRef] for cancelling `schedule.fire` job [scheduleId] without depending on `agent-schedule-postgres`. */
public fun scheduleFireJobRef(scheduleId: Long): JobRef<Long> =
    FireScheduleJob.ref(scheduleId)

/** Called under the exclusive tree lock after `await.expire` cancellations (Level 9). */
public fun JdbcTransaction.cancelScheduleJobsInOrder(scheduleIds: Collection<Long>) {
    if (scheduleIds.isEmpty()) return
    val refs = scheduleIds.map(::scheduleFireJobRef).sortedBy { it.key.value }
    withJobs { for (ref in refs) cancelIfPresent(ref) }
}

/** Registers the singleton `events.gc:global` job with [Guard.Missing]. */
public fun JdbcTransaction.ensureCollectEventsJobScheduled(
    interval: Duration = 5.minutes,
) {
    withJobs {
        upsert(
            def = CollectEventsJob,
            payload = Unit,
            spec = ScheduleSpec.FixedDelay(interval, first = now + interval),
            guard = Guard.Missing,
        )
    }
}

/** Binds both `await.expire` and `events.gc` handlers onto an L0 PostgreSQL scheduler. */
public fun PgHandlers.bindDynamicEventJobs(
    schema: String,
    gcBatchLimit: Int = 200,
    eventRetention: Duration = DefaultOccurredEventRetention,
    awaitRetention: Duration = DefaultAwaitResultRetention,
    acpControlEncoder: ((EventAwaitRecord, EventOutcome) -> TurnControl)? = ::defaultAcpControlEncoder,
) {
    bind(ExpireAwaitJob) { firing ->
        val awaitId = AwaitId(firing.payload)
        PgEffect { now ->
            expireAwaitInTx(
                schema = schema,
                awaitId = awaitId,
                now = now,
                eventRetention = eventRetention,
                awaitRetention = awaitRetention,
                acpControlEncoder = acpControlEncoder,
            )
        }
    }
    bind(CollectEventsJob) {
        PgEffect { now ->
            collectExpiredEventsAndAwaitsInTx(now = now, batchLimit = gcBatchLimit)
        }
    }
}

/**
 * Transactional effect for `ExpireAwaitJob`.
 *
 * CRITICAL (§三): NEVER cancels or modifies its own `scheduled_jobs` row (`cancelExpiryJob = false`),
 * even if `W` is already closed/absent — L0 `JobStore.succeed` locks the job row after this effect
 * returns, re-checks lease ownership, and deletes the OneShot row atomically!
 */
public fun JdbcTransaction.expireAwaitInTx(
    schema: String,
    awaitId: AwaitId,
    now: Instant,
    eventRetention: Duration = DefaultOccurredEventRetention,
    awaitRetention: Duration = DefaultAwaitResultRetention,
    acpControlEncoder: ((EventAwaitRecord, EventOutcome) -> TurnControl)? = ::defaultAcpControlEncoder,
) {
    val jdbc = connection.connection as Connection
    // Unlocked pre-read of W's agent and target events to follow §四.1 Receiver-Tree lock order.
    val preAgentId = jdbc.prepareStatement("SELECT agent_id, result_json FROM event_awaits WHERE await_id = ?").use { stmt ->
        stmt.setLong(1, awaitId.value)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return
            if (rs.getString(2) != null) return // Already resolved; let L0 delete OneShot cleanly.
            rs.getInt(1).let { if (rs.wasNull()) null else AgentId(it) }
        }
    }

    val preRootId = preAgentId?.let { lookupRootAgentId(it) }
    if (preRootId != null) {
        acquireSessionTreeLocks(mapOf(preRootId to TreeLockMode.Shared))
    }
    if (preAgentId != null) {
        val locked = lockAgentsAscending(mapOf(preAgentId to RowLockMode.KeyShare))[preAgentId]
        if (locked != null && locked.rootAgentId != preRootId) {
            throw LockOrderDriftException("Wait $awaitId recipient $preAgentId root drifted.")
        }
    }

    // Level 5: Lock W.
    val wait = lockEventAwaitsAscending(listOf(awaitId))[awaitId] ?: return
    if (wait.resultJson != null) return

    // Level 6: Lock private timeout + all target events in COLLATE "C" ascending order.
    val targetEvents = findEventsByWaitsUnlocked(jdbc, listOf(awaitId)) + DynamicEventId.Timeout(awaitId).encode()
    val lockedEvents = lockDynamicEventsAscending(targetEvents)

    resolveWaitInTx(
        schema = schema,
        wait = wait,
        lockedEvents = lockedEvents,
        now = now,
        timedOut = true,
        directConsume = false,
        cancelExpiryJob = false, // NEVER touch own job row inside firing effect!
        acpControlEncoder = acpControlEncoder,
        eventRetention = eventRetention,
        awaitRetention = awaitRetention,
    )
}

/**
 * Batch garbage collector for `CollectEventsJob` (`events.gc:global`):
 * 1. Deletes expired occurred `dynamic_events` (`WHERE occurred_at IS NOT NULL AND deadline <= now`)
 *    ONLY when zero `event_interests` and zero `pg_wakeup_outbox` rows (including dead letters!)
 *    reference them. NEVER touches Pending events or terminal preparing tickets (`occurred_at IS NULL`).
 * 2. Deletes expired retained `event_awaits` (`WHERE retain_until IS NOT NULL AND retain_until <= now`)
 *    that are terminal (external/ask_creator with `result_json IS NOT NULL`, or managed with `consumed_at IS NOT NULL`)
 *    and have zero remaining `event_interests`.
 */
public fun JdbcTransaction.collectExpiredEventsAndAwaitsInTx(
    now: Instant,
    batchLimit: Int = 200,
): Pair<Int, Int> {
    require(batchLimit > 0) { "batchLimit must be positive: $batchLimit" }
    val jdbc = connection.connection as Connection
    val cutoff = now.normalizeToPostgresMicros().toJavaInstant().atOffset(ZoneOffset.UTC)

    val deletedEvents = jdbc.prepareStatement(
        """
        DELETE FROM dynamic_events e
        WHERE e.event_id IN (
            SELECT d.event_id
            FROM dynamic_events d
            WHERE d.occurred_at IS NOT NULL
              AND d.deadline <= ?
              AND NOT EXISTS (
                  SELECT 1 FROM agents a
                  WHERE a.agent_id::text = split_part(d.event_id, ':', 2)
                    AND d.event_id = format('agent:%s:stopped:%s', a.agent_id, a.turn_clock)
              )
              AND NOT EXISTS (SELECT 1 FROM event_interests i WHERE i.event_id = d.event_id)
              AND NOT EXISTS (SELECT 1 FROM pg_wakeup_outbox o WHERE o.event_id = d.event_id)
            ORDER BY d.deadline ASC, d.event_id COLLATE "C" ASC
            LIMIT ?
            FOR UPDATE SKIP LOCKED
        )
        """.trimIndent(),
    ).use { stmt ->
        stmt.setObject(1, cutoff)
        stmt.setInt(2, batchLimit)
        stmt.executeUpdate()
    }

    val deletedAwaits = jdbc.prepareStatement(
        """
        DELETE FROM event_awaits w
        WHERE w.await_id IN (
            SELECT a.await_id
            FROM event_awaits a
            WHERE a.retain_until IS NOT NULL
              AND a.retain_until <= ?
              AND a.result_json IS NOT NULL
              AND (a.mode IN ('external', 'ask_creator') OR a.consumed_at IS NOT NULL)
              AND NOT EXISTS (SELECT 1 FROM event_interests i WHERE i.await_id = a.await_id)
            ORDER BY a.retain_until ASC, a.await_id ASC
            LIMIT ?
            FOR UPDATE SKIP LOCKED
        )
        """.trimIndent(),
    ).use { stmt ->
        stmt.setObject(1, cutoff)
        stmt.setInt(2, batchLimit)
        stmt.executeUpdate()
    }

    return deletedEvents to deletedAwaits
}

/** Expired terminal preparing ticket entry returned by [scanExpiredTerminalPreparingTickets]. */
public data class ExpiredTerminalPreparingTicket(
    public val eventId: String,
    public val payload: TerminalPreparingPayload,
    public val deadline: Instant,
)

/**
 * Scans `idx_terminal_preparing` (`occurred_at IS NULL AND deadline IS NOT NULL AND deadline <= now`)
 * so the caller can first CAS-freeze the Redis dispatch ticket before retiring the PG preparing row (§四.4).
 */
public fun JdbcTransaction.scanExpiredTerminalPreparingTickets(
    now: Instant,
    limit: Int = 64,
    afterDeadline: Instant? = null,
    afterEventId: String? = null,
): List<ExpiredTerminalPreparingTicket> {
    require((afterDeadline == null) == (afterEventId == null))
    val cursor = if (afterDeadline == null) "" else """AND (deadline, event_id COLLATE "C") > (?, ?)"""
    val jdbc = connection.connection as Connection
    val cutoff = now.normalizeToPostgresMicros().toJavaInstant().atOffset(ZoneOffset.UTC)
    return jdbc.prepareStatement(
        """
        SELECT event_id, payload_json, deadline
        FROM dynamic_events
        WHERE occurred_at IS NULL
          AND deadline IS NOT NULL
          AND deadline <= ?
          $cursor
        ORDER BY deadline ASC, event_id COLLATE "C" ASC
        LIMIT ?
        """.trimIndent(),
    ).use { stmt ->
        stmt.setObject(1, cutoff)
        if (afterDeadline != null) {
            stmt.setObject(2, afterDeadline.normalizeToPostgresMicros().toJavaInstant().atOffset(ZoneOffset.UTC))
            stmt.setString(3, afterEventId)
            stmt.setInt(4, limit)
        } else stmt.setInt(2, limit)
        stmt.executeQuery().use { rs ->
            buildList {
                while (rs.next()) {
                    val eventId = rs.getString(1)
                    val payload = DynamicEventJson.decodeFromString(TerminalPreparingPayload.serializer(), rs.getString(2))
                    val deadline = rs.getObject(3, OffsetDateTime::class.java).toInstant().toKotlinInstant()
                    add(ExpiredTerminalPreparingTicket(eventId, payload, deadline))
                }
            }
        }
    }
}
