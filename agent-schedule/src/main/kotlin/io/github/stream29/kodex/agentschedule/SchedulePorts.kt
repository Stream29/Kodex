package io.github.stream29.kodex.agentschedule

import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleSummary
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.scheduler.contract.Guard
import io.github.stream29.kodex.scheduler.contract.JobSnapshot
import io.github.stream29.kodex.scheduler.contract.Mutation
import io.github.stream29.kodex.scheduler.contract.ScheduleSpec
import io.github.stream29.kodex.scheduler.contract.Version
import kotlin.time.Instant

/** Persisted schedule trigger rule stored independently of any active L0 scheduler job. */
public sealed interface StoredScheduleTrigger {
    public data class OneShot(public val triggerAt: Instant) : StoredScheduleTrigger
    public data class Cron(public val expression: String, public val zoneId: String) : StoredScheduleTrigger
}

/** Locked durable schedule row read inside a write transaction. */
public data class StoredScheduleRow(
    public val scheduleId: Long,
    public val rootAgentId: AgentId,
    public val description: String,
    public val message: String,
    public val enabled: Boolean,
    public val createdAt: Instant,
    public val trigger: StoredScheduleTrigger,
)

/** Opaque transaction handle shared across schedule storage, target guard, and wakeup ports. */
public interface ScheduleTxContext {
    /** Authoritative wall-clock timestamp sampled inside the transaction. */
    public val now: Instant
}

/**
 * Transaction-scoped table persistence and L0 job binding capability owned by [ScheduleStore].
 * Do not retain or use outside the enclosing write transaction or L0 scheduler effect.
 */
public interface ScheduleWriteTransaction : ScheduleTxContext {
    /** Marks that durable schedule state changed so commit-time invalidations are emitted. */
    public fun markChanged()

    public fun insertSchedule(
        rootAgentId: AgentId,
        description: String,
        message: String,
        createdAt: Instant,
        trigger: StoredScheduleTrigger,
    ): Long

    /** Acquires the Level 1 shared session-tree lock for [scheduleId]'s root, or returns null if absent. */
    public fun lockScheduleTree(scheduleId: Long): AgentId?

    /** Acquires the Level 3 row lock for [scheduleId] and verifies it still belongs to [expectedRootAgentId]. */
    public fun lockSchedule(scheduleId: Long, expectedRootAgentId: AgentId): StoredScheduleRow?

    public fun updateScheduleRow(
        scheduleId: Long,
        description: String?,
        message: String?,
        enabled: Boolean,
        trigger: StoredScheduleTrigger?,
    )

    public fun incrementFireSeq(scheduleId: Long): Long

    public fun deleteLockedSchedule(scheduleId: Long)

    public fun queryScheduleRecord(scheduleId: Long): ScheduleRecord?

    public fun inspectJob(scheduleId: Long): JobSnapshot?

    public fun upsertJob(scheduleId: Long, spec: ScheduleSpec, guard: Guard): Mutation

    public fun replaceDeadLetterJob(scheduleId: Long, expected: Version, spec: ScheduleSpec): Mutation

    public fun cancelJobIfPresent(scheduleId: Long): Mutation

    /** Aborts the current attempt so the store rolls back and retries on concurrent lock/job drift. */
    public fun failConcurrentMutation(message: String): Nothing
}

/** Pure storage and L0 job-binding boundary for [ScheduleService]. */
public interface ScheduleStore {
    public suspend fun list(agentId: AgentId): List<ScheduleRecord>
    public suspend fun listAll(): List<ScheduleRecord>
    public suspend fun get(scheduleId: Long): ScheduleRecord?

    /** Runs [block] inside a single atomic write transaction with lock-order drift retries. */
    public suspend fun <T> write(block: ScheduleWriteTransaction.() -> T): T
}

/** Result of locking and inspecting a schedule creation target inside a write transaction. */
public enum class ScheduleTargetStatus {
    Ready,
    NotFound,
    Subagent,
    Archived,
}

/** Locked root session identity and revert epoch used for atomic delete and fire delivery. */
public data class LockedScheduleRoot(
    public val agentId: AgentId,
    public val rootAgentId: AgentId,
    public val revertClock: RevertClock,
)

/** Validates unarchived root session targets and maintains `Root.Active` / `Root.Scheduled` transitions. */
public interface ScheduleTargetGuard {
    /** Returns `true` iff [agentId] exists and is a child agent rather than a root Session. */
    public suspend fun isChildAgent(agentId: AgentId): Boolean

    /** Acquires Level 1 tree and Level 2 root locks inside [tx] and classifies the target agent. */
    public fun lockAndInspectCreateTarget(tx: ScheduleTxContext, agentId: AgentId): ScheduleTargetStatus

    /** Acquires Level 2 `FOR NO KEY UPDATE` lock on [rootAgentId] inside [tx], or returns null if deleted. */
    public fun lockRootForUpdate(tx: ScheduleTxContext, rootAgentId: AgentId): LockedScheduleRoot?

    /** Reconciles `Root.Active` <-> `Root.Scheduled` for [rootAgentId] inside [tx]. */
    public fun refreshSessionType(tx: ScheduleTxContext, rootAgentId: AgentId)
}

/** Enqueues a fired schedule's [TurnControl.Steer] command into the eventbus wakeup outbox inside [tx]. */
public fun interface ScheduleWakeupPort {
    public fun enqueueScheduleWakeup(
        tx: ScheduleTxContext,
        agentId: AgentId,
        command: TurnControl.Steer,
        createdAt: Instant,
    )
}

/** Optional session-catalog projections backing `GET /schedules` and `kodex schedule list --all`. */
public interface ManagedScheduleCatalogPort {
    public suspend fun listAll(): List<ManagedScheduleEntry>
    public suspend fun listSummaries(): List<ScheduleSummary>
}
