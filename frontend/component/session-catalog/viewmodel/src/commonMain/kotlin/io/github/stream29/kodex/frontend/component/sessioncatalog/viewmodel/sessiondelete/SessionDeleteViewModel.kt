package io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.sessiondelete

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteDependencies
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel

public actual fun createSessionDeleteViewModel(
    rootAgentId: AgentId,
    name: String?,
    dependencies: SessionDeleteDependencies,
): SessionDeleteViewModel = DefaultSessionDeleteViewModel(rootAgentId, name, dependencies)

private class DefaultSessionDeleteViewModel(
    override val rootAgentId: AgentId,
    override val name: String?,
    private val dependencies: SessionDeleteDependencies,
) : SessionDeleteViewModel {
    override var isActive: Boolean = true
        private set

    override suspend fun delete(): Boolean {
        check(isActive) { "Delete Session popup is closed." }
        return dependencies.delete(rootAgentId)
    }

    override fun close() {
        isActive = false
    }
}
