package io.github.stream29.kodex.agentschedule.contract

import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** An active schedule with metadata and status of its owning session. */
@Serializable
public data class ManagedScheduleEntry(
    public val record: ScheduleRecord,
    public val sessionRef: SessionRef = when (val target = record.target) {
        is ScheduleTarget.BuiltInAgent -> SessionRef.BuiltIn(target.agentId)
        is ScheduleTarget.AcpSession -> SessionRef.Acp(target.acpSessionId)
    },
    @SerialName("session_name")
    public val sessionName: String? = null,
    public val cwd: String? = null,
    @SerialName("environment_id")
    public val environmentId: String = "",
    public val sessionArchived: Boolean = false,
    public val sessionRunning: Boolean = false,
    public val sessionHasPendingAsk: Boolean = false,
    public val environmentOnline: Boolean = false,
) {
    init {
        require(when (sessionRef) {
            is SessionRef.BuiltIn -> record.target == ScheduleTarget.BuiltInAgent(sessionRef.rootAgentId)
            is SessionRef.Acp -> record.target == ScheduleTarget.AcpSession(sessionRef.sessionId)
        })
    }
}
