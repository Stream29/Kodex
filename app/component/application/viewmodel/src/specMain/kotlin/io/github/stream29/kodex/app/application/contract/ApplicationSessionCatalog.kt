package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads

public interface ApplicationSessionCatalog : SessionGroupReads {
    public suspend fun isCurrentRoot(id: AgentId): Boolean
    public suspend fun open(id: AgentId, name: String?, environmentId: String): PersistedSessionViewModel
    /** Opens the catalog snapshot, requesting reopen only when [completionStatus] is non-null. */
    public suspend fun open(
        id: AgentId, name: String?, environmentId: String, completionStatus: AgentCompletionOutcome?,
    ): PersistedSessionViewModel = open(id, name, environmentId)
    public suspend fun rename(id: AgentId, name: String)
}
