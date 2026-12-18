@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentschedule.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.flow.StateFlow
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
 * Schedule definitions survive pauses. Only enabled schedules have an L0 job.
 *
 * Schedule rows live outside `agent_commits` and are unaffected by conversation `revert`
 * or `fork`.
 */
public interface ScheduleRepository {
    /** Monotonic invalidation signal published after each schedule mutation or shared LISTEN wake. */
    public val changesNonce: StateFlow<Long>

    /**
     * Creates an enabled schedule that delivers [message] to an unarchived root session.
     *
     * @throws IllegalArgumentException if [trigger] is invalid.
     * @throws NonRootScheduleTargetException if [agentId] is a child agent.
     */
    public suspend fun create(
        agentId: AgentId,
        trigger: ScheduleTriggerSpec,
        description: String,
        message: String,
    ): ScheduleRecord

    /** Lists schedules for [agentId] by next trigger then ID, followed by paused schedules by ID. */
    public suspend fun list(agentId: AgentId): List<ScheduleRecord>

    /** Returns the schedule with [scheduleId], or `null` if it does not exist. */
    public suspend fun get(scheduleId: Long): ScheduleRecord?

    /** Lists all schedules in the same order as [list]. */
    public suspend fun listAll(): List<ScheduleRecord>

    /**
     * Updates only supplied fields. Editing a paused schedule does not resume it.
     * Returns `null` if missing.
     */
    public suspend fun update(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec? = null,
        description: String? = null,
        message: String? = null,
        enabled: Boolean? = null,
    ): ScheduleRecord?

    /** Deletes [scheduleId] and cancels its L0 job if present. */
    public suspend fun delete(scheduleId: Long): Boolean
}
