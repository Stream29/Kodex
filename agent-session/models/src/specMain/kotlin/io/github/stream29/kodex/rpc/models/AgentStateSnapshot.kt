package io.github.stream29.kodex.rpc.models

import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import kotlinx.serialization.Serializable

/** Durable state and operation capabilities at one history position. */
@Serializable
public data class AgentStateSnapshot(
    public val value: AgentStateValue,
    public val pending: List<PendingRecord> = emptyList(),
    public val canResume: Boolean = false,
    public val canCompact: Boolean = false,
)
