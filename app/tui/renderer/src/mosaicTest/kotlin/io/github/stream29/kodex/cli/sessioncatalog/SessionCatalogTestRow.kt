package io.github.stream29.kodex.cli.sessioncatalog

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRef
import kotlin.time.Instant

internal fun catalogRow(
    rootAgentId: AgentId,
    name: String? = null,
    environmentId: String = "",
    archived: Boolean = false,
    running: Boolean = false,
    updatedAt: Instant? = null,
) = SessionCatalogRow(
    SessionRef.BuiltIn(rootAgentId), name, null, environmentId, archived,
    hasSchedule = false, running, hasPendingAsk = false, offline = false, updatedAt, createdAt = null,
)
