package io.github.stream29.kodex.scheduler.contract

import kotlinx.datetime.TimeZone
import kotlin.jvm.JvmInline
import kotlin.time.Duration
import kotlin.time.Instant

@JvmInline
public value class JobKind(public val value: String) {
    init {
        require(value.isNotBlank() && '\u0000' !in value) { "Invalid job kind." }
    }

    public companion object {
        public val AwaitTimeout: JobKind = JobKind("await.timeout")
        public val EventsGc: JobKind = JobKind("events.gc")
        public val ScheduleFire: JobKind = JobKind("schedule.fire")
    }
}

@JvmInline
public value class JobKey(public val value: String) {
    init {
        require(value.isNotBlank() && '\u0000' !in value) { "Invalid job key." }
    }
}

/** [Cron.first] and [FixedDelay.first] are the first logical firing, not a delay from insertion. */
public sealed interface ScheduleSpec {
    public data class OneShot(public val at: Instant) : ScheduleSpec
    public data class Cron(public val expression: CronExpression, public val zone: TimeZone, public val first: Instant) : ScheduleSpec
    public data class FixedDelay(public val interval: Duration, public val first: Instant) : ScheduleSpec
}

/** Rescheduling changes [revision]; only periodic success advances [fireSeq]. */
public data class Version(public val revision: Long, public val fireSeq: Long) {
    init {
        require(revision > 0 && fireSeq > 0)
    }
}

/** The same logical firing keeps its ID across attempts, lease transfers and redrive. */
public data class FireId(public val kind: JobKind, public val key: JobKey, public val version: Version)

/** The attempt budget is snapshotted on write; the registered definition supplies the backoff curve. */
public data class RetryPolicy(public val attempts: Int, public val base: Duration, public val cap: Duration) {
    init {
        require(attempts > 0) { "Retry attempts must be positive." }
        require(positiveJobMicros(base) <= positiveJobMicros(cap)) { "Retry cap must not be less than base." }
    }
}

/** Encodes and decodes the persisted JSON payload. */
public interface JobCodec<P : Any> {
    public fun encode(value: P): String
    public fun decode(encoded: String): P
}

public interface JobDefinition<P : Any> {
    public val kind: JobKind
    public val codec: JobCodec<P>
    public val retry: RetryPolicy
    public fun key(value: P): JobKey
}

public data class JobRef<P : Any>(public val definition: JobDefinition<P>, public val key: JobKey)

public enum class JobStatus { Scheduled, Claimed, DeadLetter }

public data class JobSnapshot(
    public val version: Version,
    /** The spec's first time is projected from [scheduledAt], including after periodic advancement. */
    public val spec: ScheduleSpec,
    public val scheduledAt: Instant,
    public val status: JobStatus,
    public val attempt: Int,
    public val lastError: String?,
)

public sealed interface Guard {
    public data object Missing : Guard
    public data class At(public val version: Version) : Guard
}

public sealed interface Mutation {
    public data class Written(public val version: Version) : Mutation
    public data object Absent : Mutation
    public data object Conflict : Mutation
}

/** Transaction-scoped capability; do not retain it, transfer it across threads, or use it after the block ends. */
public interface JobScheduler {
    /** Wall-clock sample from the scheduling authority, not the caller's clock or transaction start. */
    public val now: Instant
    public fun <P : Any> inspect(ref: JobRef<P>): JobSnapshot?
    public fun <P : Any> inspectAll(def: JobDefinition<P>, keys: Set<JobKey>): Map<JobKey, JobSnapshot>

    /**
     * Creates a missing job or reschedules a matching revision. Dead letters always return [Mutation.Conflict].
     * @throws IllegalArgumentException if a written schedule cannot be represented in the scheduler's time domain.
     */
    public fun <P : Any> upsert(def: JobDefinition<P>, payload: P, spec: ScheduleSpec, guard: Guard): Mutation

    public fun <P : Any> cancel(ref: JobRef<P>, expected: Version): Mutation

    /** Only for callers already holding the owning business entity's write lock. */
    public fun <P : Any> cancelIfPresent(ref: JobRef<P>): Mutation
}

/** Controlled operator capability; do not expose it to model tools. */
public interface JobAdministration {
    /** Resets the attempt budget consumption for the same firing, without changing its logical due time. */
    public fun <P : Any> redrive(ref: JobRef<P>, expected: Version): Mutation

    /**
     * Replaces a dead letter with a new revision at the same firing sequence.
     * @throws IllegalArgumentException if the payload belongs to another key or the schedule is not representable.
     */
    public fun <P : Any> replaceDeadLetter(ref: JobRef<P>, expected: Version, payload: P, spec: ScheduleSpec): Mutation
}

public data class DeadLetterCursor(public val kind: JobKind, public val key: JobKey)

public data class DeadLetterRecord(
    public val id: FireId,
    public val scheduledAt: Instant,
    public val attempt: Int,
    public val lastError: String,
) {
    public val cursor: DeadLetterCursor get() = DeadLetterCursor(id.kind, id.key)
}

/** Durable read-only inspection. Notifications are hints, never acknowledgement or consumption. */
public interface JobDeadLetters {
    /**
     * Reads a page ordered by UTF-8 byte order of (kind, key), exclusively after [after].
     * Start a new scan with a null cursor to see dead letters inserted behind an earlier cursor.
     * @throws IllegalArgumentException if [limit] is not positive.
     */
    public fun scan(kind: JobKind? = null, after: DeadLetterCursor? = null, limit: Int): List<DeadLetterRecord>
}

public data class Firing<P : Any>(public val id: FireId, public val due: Instant, public val payload: P)

public data class EngineOptions(
    public val capacity: Int,
    public val lease: Duration,
    public val heartbeat: Duration,
    public val rescan: Duration,
) {
    init {
        require(capacity > 0) { "Scheduler capacity must be positive." }
        require(positiveJobMicros(heartbeat) < positiveJobMicros(lease)) { "Heartbeat must be shorter than the lease." }
        positiveJobMicros(rescan)
    }
}

public interface SchedulerEngine {
    /** Runs until cancelled. Cancelling and joining releases owned tasks and connections, not the host pool. */
    public suspend fun run()
}

/** Signals a non-retryable job failure. Use a stable diagnostic code, not exception text or payload data. */
public class PermanentJobFailure(public val code: String) : Exception(code)
