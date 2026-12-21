@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentschedule.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** A root session's timer or recurring schedule. Only paused cron schedules have no next trigger. */
@Serializable
public data class ScheduleRecord(
    @SerialName("schedule_id")
    public val scheduleId: Long,
    @SerialName("agent_id")
    public val agentId: AgentId,
    @SerialName("trigger_at")
    public val triggerAt: Instant? = null,
    /** Canonical `CRON_TZ=<zone> <five fields>`, or null for a one-shot timer. */
    public val cron: String? = null,
    public val description: String,
    public val message: String,
    public val enabled: Boolean = true,
    @SerialName("created_at")
    public val createdAt: Instant,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("dead_letter_error")
    public val deadLetterError: String? = null,
)

/** A schedule paired with its owning root session's static catalog metadata. */
public data class ScheduleSummary(
    public val record: ScheduleRecord,
    public val sessionName: String? = null,
    public val cwd: String? = null,
    public val environmentId: String = "",
)

/** The target exists but is a child, not a root session. */
public class NonRootScheduleTargetException(public val agentId: AgentId) :
    IllegalArgumentException("Agent ${agentId.value} is a child agent. Schedules require a root Session.")
