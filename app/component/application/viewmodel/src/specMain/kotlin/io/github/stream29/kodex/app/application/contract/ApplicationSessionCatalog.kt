package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.app.session.contract.PersistedSessionViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads

public interface ApplicationSessionCatalog : SessionGroupReads {
    public suspend fun isCurrentRoot(id: AgentId): Boolean
    public suspend fun open(id: AgentId, name: String?, environmentId: String): PersistedSessionViewModel
    public suspend fun rename(id: AgentId, name: String)
}
