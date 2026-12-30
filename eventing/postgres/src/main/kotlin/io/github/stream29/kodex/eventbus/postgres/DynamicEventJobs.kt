package io.github.stream29.kodex.eventbus.postgres

import io.github.stream29.kodex.eventbus.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitTimeoutAnchor
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnControl
import kotlinx.serialization.Serializable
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
import io.github.stream29.kodex.scheduler.postgres.cancelScheduleFireJobs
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

private object LongJobCodec : JobCodec<Long> {
    override fun encode(value: Long): String = value.toString()
    override fun decode(encoded: String): Long = encoded.toLong()
}

@Serializable
public data class AwaitTimeoutJobPayload(public val agentId: AgentId, public val anchor: AwaitTimeoutAnchor)

public object AwaitTimeoutJob : JobDefinition<AwaitTimeoutJobPayload> {
    override val kind: JobKind = JobKind.AwaitTimeout
    override val codec: JobCodec<AwaitTimeoutJobPayload> = object : JobCodec<AwaitTimeoutJobPayload> {
        override fun encode(value: AwaitTimeoutJobPayload): String =
            DynamicEventJson.encodeToString(AwaitTimeoutJobPayload.serializer(), value)
        override fun decode(encoded: String): AwaitTimeoutJobPayload =
            DynamicEventJson.decodeFromString(AwaitTimeoutJobPayload.serializer(), encoded)
    }
    override val retry: RetryPolicy = RetryPolicy(attempts = 8, base = 1.seconds, cap = 30.seconds)
    override fun key(value: AwaitTimeoutJobPayload): JobKey {
        val suffix = when (val a = value.anchor) {
            is AwaitTimeoutAnchor.Builtin -> "builtin:${a.callId}"
            is AwaitTimeoutAnchor.Acp -> "acp:${a.turnClock}:${a.promptSeq}"
        }
        return JobKey("${value.agentId}:${value.anchor.revertClock}:$suffix")
    }
}

public object CollectEventsJob : JobDefinition<Unit> {
    override val kind: JobKind = JobKind.EventsGc
    override val codec: JobCodec<Unit> = object : JobCodec<Unit> {
        override fun encode(value: Unit): String = "{}"
        override fun decode(encoded: String) = Unit
    }
    override val retry: RetryPolicy = RetryPolicy(attempts = 6, base = 5.seconds, cap = 60.seconds)
    override fun key(value: Unit): JobKey = JobKey("global")
}

public fun JobDefinition<Long>.ref(id: Long): JobRef<Long> = JobRef(this, JobKey(id.toString()))

/** Shared L0 kind for `schedule.fire` so session tree deletion can cancel schedule jobs in job-key order. */
public object FireScheduleJob : JobDefinition<Long> {
    override val kind: JobKind = JobKind.ScheduleFire
    override val codec: JobCodec<Long> = LongJobCodec
    override val retry: RetryPolicy = RetryPolicy(attempts = 6, base = 5.seconds, cap = 60.seconds)
    override fun key(value: Long): JobKey = JobKey(value.toString())
}

/** Builds a [JobRef] for cancelling `schedule.fire` job [scheduleId] without depending on `agent-schedule-postgres`. */
public fun scheduleFireJobRef(scheduleId: Long): JobRef<Long> =
    FireScheduleJob.ref(scheduleId)

/** Called under the exclusive tree lock; cancels `schedule.fire` jobs in job-key (`COLLATE "C"`) order. */
public fun JdbcTransaction.cancelScheduleJobsInOrder(scheduleIds: Collection<Long>) {
    if (scheduleIds.isEmpty()) return
    cancelScheduleFireJobs(scheduleIds.map(FireScheduleJob::key))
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

public fun PgHandlers.bindDynamicEventJobs() {
    bind(AwaitTimeoutJob) { firing ->
        val (agent, anchor) = firing.payload
        val command = TurnControl.AwaitTimeout(
            "await.timeout:${firing.id.key.value}:${firing.id.version.revision}", RevertClock(anchor.revertClock), anchor,
        )
        PgEffect { now ->
            val owner = wakeupOwner(agent, lock = true) ?: return@PgEffect
            PostgresEventLedger(this, owner.tenantId).enqueueDirectWakeup(agent, command, now)
        }
    }
    bind(CollectEventsJob) {
        PgEffect { now -> PostgresEventLedger(this).gc(now) }
    }
}
