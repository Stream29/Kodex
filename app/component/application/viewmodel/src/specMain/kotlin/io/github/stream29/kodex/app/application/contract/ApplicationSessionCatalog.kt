package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads

public interface ApplicationSessionCatalog : SessionGroupReads {
    public suspend fun isCurrentRoot(id: AgentId): Boolean
    public suspend fun open(id: AgentId, name: String?, environmentId: String): PersistedSessionViewModel
    /** Opens the catalog snapshot read-only, seeding initial display metadata without mutating lifecycle or completion. */
    public suspend fun open(
        id: AgentId,
        name: String?,
        environmentId: String,
        completionStatus: AgentCompletionOutcome?,
        lifecycle: SessionLifecycle = SessionLifecycle.Active,
        hasError: Boolean = false,
    ): PersistedSessionViewModel = open(id, name, environmentId)
    public suspend fun rename(id: AgentId, name: String)
}
