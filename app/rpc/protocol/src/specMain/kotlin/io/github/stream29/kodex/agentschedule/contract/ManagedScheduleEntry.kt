package io.github.stream29.kodex.agentschedule.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** An active schedule with metadata and status of its owning session. */
@Serializable
public data class ManagedScheduleEntry(
    public val record: ScheduleRecord,
    public val rootAgentId: AgentId = record.agentId,
    @SerialName("session_name")
    public val sessionName: String? = null,
    public val cwd: String? = null,
    @SerialName("environment_id")
    public val environmentId: String = "",
    public val sessionRunning: Boolean = false,
    public val sessionHasPendingAsk: Boolean = false,
    public val environmentOnline: Boolean = false,
    public val sessionCompletionStatus: AgentCompletionOutcome? = null,
    public val createdAt: Instant? = null,
    public val updatedAt: Instant? = null,
) {
    public val sessionArchived: Boolean get() = sessionCompletionStatus != null

    init {
        require(rootAgentId == record.agentId) {
            "ManagedScheduleEntry.rootAgentId must match record.agentId."
        }
    }
}
