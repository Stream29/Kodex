package io.github.stream29.kodex.app.application.contract

import io.github.stream29.kodex.app.session.contract.AgentTabViewModel
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionGroupReads

public interface ApplicationSessionCatalog : SessionGroupReads {
    public suspend fun open(id: AgentId, name: String?, environmentId: String): AgentTabViewModel
    /** Opens the catalog snapshot read-only, seeding initial display metadata without mutating Session lifecycle. */
    public suspend fun open(
        id: AgentId,
        name: String?,
        environmentId: String,
        lifecycle: SessionLifecycle? = null,
        hasError: Boolean = false,
    ): AgentTabViewModel = open(id, name, environmentId)
    public suspend fun rename(id: AgentId, name: String)
}
