package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import kotlinx.serialization.Serializable

/** Synchronous receipt for a root-session archive or unarchive command (`G118` / `G119`). */
@Serializable
public data class SessionArchiveReceipt(
    public val rootAgentId: AgentId,
    public val lifecycle: SessionLifecycle,
    public val changed: Boolean,
)
