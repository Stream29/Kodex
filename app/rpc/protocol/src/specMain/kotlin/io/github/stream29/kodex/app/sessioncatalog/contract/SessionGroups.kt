package io.github.stream29.kodex.app.sessioncatalog.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import kotlinx.serialization.Serializable
import kotlin.time.Instant

@Serializable
public data class SessionGroupSummary(
    public val cwd: AgentCwd,
    public val latestUpdatedAt: Instant?,
    public val hasRunning: Boolean,
    public val hasUnarchived: Boolean,
)

@Serializable
public data class SessionGroupPage(
    public val cwd: AgentCwd,
    public val entries: List<SessionCatalogEntry>,
    /** Number of matching entries omitted by the requested limit. */
    public val hiddenCount: Int,
)
