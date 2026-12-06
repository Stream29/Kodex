@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentschedule.contract

import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.flow.StateFlow
import kotlinx.datetime.TimeZone
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Mutually exclusive schedule trigger specification evaluated against the backend's single clock.
 */
@Serializable
public sealed interface ScheduleTriggerSpec {
    @Serializable
    @SerialName("at")
    public data class At(public val triggerAt: Instant) : ScheduleTriggerSpec

    @Serializable
    @SerialName("delay")
    public data class DelaySeconds(public val seconds: Long) : ScheduleTriggerSpec {
        init {
            require(seconds > 0L) { "Schedule delay must be a positive number of seconds: $seconds" }
        }
    }

    /** Validated by the backend when resolving the trigger, including blank expressions. */
    @Serializable
    @SerialName("cron")
    public data class Cron(public val expression: String) : ScheduleTriggerSpec
}

/**
 * Persistence repository for external one-shot timers and recurring cron schedules.
 *
 * Schedule rows live outside `agent_commits` and are unaffected by conversation `revert`
 * or `fork`. Callers consuming due schedules via [listDue] must durably deliver or record
 * the outcome for the target before calling [delete] (for `cron == null`) or [advance]
 * (for `cron != null`) so triggers are not lost across crashes.
 */
public interface ScheduleRepository {
    /** Earliest [ScheduleRecord.triggerAt] across all persisted schedules, or `null` when empty. */
    public val nextTriggerAt: StateFlow<Instant?>

    /** Monotonic invalidation signal published after each successful schedule mutation. */
    public val changesNonce: StateFlow<Long>

    /**
     * Creates and persists a one-shot (`cron == null`) or recurring 5-field cron schedule
     * targeting [target], updating [nextTriggerAt].
     *
     * @throws IllegalArgumentException if [cron] is non-null and not a valid 5-field cron expression.
     */
    public suspend fun create(
        target: ScheduleTarget,
        triggerAt: Instant,
        cron: String? = null,
        description: String,
        createdAt: Instant = Clock.System.now(),
    ): ScheduleRecord

    /** Creates a schedule targeting a built-in agent. */
    public suspend fun create(
        agentId: AgentId,
        triggerAt: Instant,
        cron: String? = null,
        description: String,
        createdAt: Instant = Clock.System.now(),
    ): ScheduleRecord = create(ScheduleTarget.BuiltInAgent(agentId), triggerAt, cron, description, createdAt)

    /** Lists active schedules targeting [target], ordered ascending by `(triggerAt, scheduleId)`. */
    public suspend fun list(target: ScheduleTarget): List<ScheduleRecord>

    /** Lists active schedules targeting a built-in agent. */
    public suspend fun list(agentId: AgentId): List<ScheduleRecord> = list(ScheduleTarget.BuiltInAgent(agentId))

    /** Returns the schedule with [scheduleId], or `null` if it does not exist. */
    public suspend fun get(scheduleId: Long): ScheduleRecord?

    /** Lists all active schedules ordered ascending by `(triggerAt, scheduleId)`. */
    public suspend fun listAll(): List<ScheduleRecord>

    /**
     * Replaces the trigger and description, returning the persisted record or `null` if missing.
     *
     * @throws IllegalArgumentException if [cron] is non-null and not a valid 5-field cron expression.
     */
    public suspend fun update(
        scheduleId: Long,
        triggerAt: Instant,
        cron: String?,
        description: String,
    ): ScheduleRecord? = update(scheduleId) { it.copy(triggerAt = triggerAt, cron = cron, description = description) }

    /**
     * Atomically derives an edit from the current record, so omitted fields cannot overwrite a
     * concurrent edit or a trigger advance. Only the trigger and description are persisted.
     * [edit] must be side-effect-free and is not called if the schedule is missing.
     */
    public suspend fun update(scheduleId: Long, edit: (ScheduleRecord) -> ScheduleRecord): ScheduleRecord?

    /** Lists all schedules with `triggerAt <= now`, ordered ascending by `(triggerAt, scheduleId)`. */
    public suspend fun listDue(now: Instant): List<ScheduleRecord>

    /**
     * Advances a recurring [scheduleId] to [nextTriggerAt] after successful event delivery,
     * returning `true` if [scheduleId] still existed or `false` if concurrently deleted.
     */
    public suspend fun advance(
        scheduleId: Long,
        nextTriggerAt: Instant,
    ): Boolean

    /** Deletes [scheduleId], returning `true` if it existed. */
    public suspend fun delete(scheduleId: Long): Boolean

    /** Removes all schedules for the ACP session while its deletion is serialized by the session service. */
    public suspend fun deleteForAcpSession(acpSessionId: AcpSessionId)
}

/**
 * Validates [cron] as a standard 5-field cron expression (`minute hour day-of-month month day-of-week`)
 * and returns the earliest trigger [Instant] strictly after [after] in [timeZone].
 *
 * @throws IllegalArgumentException if [cron] is invalid.
 */
public expect fun nextCronTriggerAt(
    cron: String,
    after: Instant,
    timeZone: TimeZone = TimeZone.currentSystemDefault(),
): Instant
