@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentschedule.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.flow.StateFlow
import kotlinx.datetime.TimeZone
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/**
 * Mutually exclusive schedule trigger specification evaluated against the scheduler authority's clock.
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
 * Persistence repository for external one-shot timers and recurring cron schedules backed by
 * the unified L0 PostgreSQL scheduler (`scheduled_jobs`) and `dynamic_events`.
 *
 * Schedule rows live outside `agent_commits` and are unaffected by conversation `revert`
 * or `fork`.
 */
public interface ScheduleRepository {
    /** Monotonic invalidation signal published after each schedule mutation or shared LISTEN wake. */
    public val changesNonce: StateFlow<Long>

    /**
     * Creates and persists a one-shot or recurring 5-field cron schedule targeting root session
     * [agentId], unarchiving the root if archived and registering `Fired(scheduleId, 1)` for it.
     *
     * @throws IllegalArgumentException if [trigger] is invalid.
     * @throws NonRootScheduleTargetException if [agentId] is a child agent.
     */
    public suspend fun create(
        agentId: AgentId,
        trigger: ScheduleTriggerSpec,
        description: String,
        zone: TimeZone = TimeZone.currentSystemDefault(),
    ): ScheduleRecord

    /** Lists active schedules targeting [agentId], ordered ascending by `(triggerAt, scheduleId)`. */
    public suspend fun list(agentId: AgentId): List<ScheduleRecord>

    /** Returns the schedule with [scheduleId], or `null` if it does not exist. */
    public suspend fun get(scheduleId: Long): ScheduleRecord?

    /** Lists all active schedules ordered ascending by `(triggerAt, scheduleId)`. */
    public suspend fun listAll(): List<ScheduleRecord>

    /**
     * Updates the description and/or trigger of [scheduleId], preserving the current `fire_seq`
     * and existing Owner/Wait interests while advancing the job revision. Returns `null` if missing.
     */
    public suspend fun update(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec? = null,
        description: String? = null,
        zone: TimeZone = TimeZone.currentSystemDefault(),
    ): ScheduleRecord?

    /** Deletes [scheduleId], retiring its unfulfilled current firing edge and cancelling its L0 job. */
    public suspend fun delete(scheduleId: Long): Boolean
}
