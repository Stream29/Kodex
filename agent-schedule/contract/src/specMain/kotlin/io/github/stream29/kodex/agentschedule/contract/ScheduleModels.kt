@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.agentschedule.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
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
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("zone_id")
    public val zoneId: String? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("next_fire_event_id")
    public val nextFireEventId: String? = null,
    @OptIn(ExperimentalSerializationApi::class)
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    @SerialName("dead_letter_error")
    public val deadLetterError: String? = null,
)

/** The target exists but is a child, not a root session. */
public class NonRootScheduleTargetException(public val agentId: AgentId) :
    IllegalArgumentException("Agent ${agentId.value} is a child agent. Schedules require a root Session.")
