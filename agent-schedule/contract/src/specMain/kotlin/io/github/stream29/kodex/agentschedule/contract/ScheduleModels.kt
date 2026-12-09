@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentschedule.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** Persisted one-shot timer (`cron == null`) or recurring 5-field cron schedule targeting a root session. */
@Serializable
public data class ScheduleRecord(
    @SerialName("schedule_id")
    public val scheduleId: Long,
    @SerialName("agent_id")
    public val agentId: AgentId,
    @SerialName("trigger_at")
    public val triggerAt: Instant,
    public val cron: String? = null,
    public val description: String,
    @SerialName("created_at")
    public val createdAt: Instant,
)

/** The target exists but is a child, not a root session. */
public class NonRootScheduleTargetException(public val agentId: AgentId) :
    IllegalArgumentException("Agent ${agentId.value} is a child agent. Schedules require a root Session.")
