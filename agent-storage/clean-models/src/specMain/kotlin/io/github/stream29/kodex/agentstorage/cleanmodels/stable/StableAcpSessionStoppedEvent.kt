package io.github.stream29.kodex.agentstorage.cleanmodels.stable

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** A watched ACP turn stop delivered to a built-in Agent. */
@Serializable
@SerialName("event_acp_session_stopped")
public data class StableAcpSessionStoppedEvent(
    @SerialName("acp_session_id") public val acpSessionId: Int,
    @SerialName("turn_id") public val turnId: String,
    @SerialName("stop_reason") public val stopReason: String,
    public val summary: String? = null,
    public val timestamp: Instant,
) : WorkCommit, AgentCommit.Steerable {
    init {
        require(acpSessionId >= 1) { "ACP session ID must be positive." }
    }
}
