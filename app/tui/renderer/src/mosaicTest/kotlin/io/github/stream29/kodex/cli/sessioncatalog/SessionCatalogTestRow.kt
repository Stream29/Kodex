package io.github.stream29.kodex.cli.sessioncatalog

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import kotlin.time.Instant

internal fun catalogRow(
    rootAgentId: AgentId,
    name: String? = null,
    environmentId: String = "",
    archived: Boolean = false,
    running: Boolean = false,
    updatedAt: Instant? = null,
    runnerKind: SessionRunnerKind = SessionRunnerKind.Responses,
) = SessionCatalogRow(
    rootAgentId = rootAgentId,
    name = name,
    cwd = null,
    environmentId = environmentId,
    archived = archived,
    hasSchedule = false,
    running = running,
    hasPendingAsk = false,
    offline = false,
    updatedAt = updatedAt,
    createdAt = null,
    runnerKind = runnerKind,
)
