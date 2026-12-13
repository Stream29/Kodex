package io.github.stream29.kodex.cli.sessioncatalog

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionCatalogRow
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import kotlin.time.Instant

internal fun catalogRow(
    rootAgentId: AgentId,
    name: String? = null,
    environmentId: String = "",
    isChild: Boolean = false,
    lifecycle: SessionLifecycle? = if (isChild) null else SessionLifecycle.Active,
    completionStatus: AgentCompletionOutcome? = null,
    hasError: Boolean = false,
    running: Boolean = false,
    hasPendingAsk: Boolean = false,
    awaitingEvent: Boolean = false,
    updatedAt: Instant? = null,
    runnerKind: SessionRunnerKind = SessionRunnerKind.Responses,
) = SessionCatalogRow(
    rootAgentId = rootAgentId,
    name = name,
    cwd = null,
    environmentId = environmentId,
    lifecycle = lifecycle,
    completionStatus = completionStatus,
    hasError = hasError,
    running = running,
    hasPendingAsk = hasPendingAsk,
    awaitingEvent = awaitingEvent,
    offline = false,
    updatedAt = updatedAt,
    createdAt = null,
    runnerKind = runnerKind,
    isChild = isChild,
)
