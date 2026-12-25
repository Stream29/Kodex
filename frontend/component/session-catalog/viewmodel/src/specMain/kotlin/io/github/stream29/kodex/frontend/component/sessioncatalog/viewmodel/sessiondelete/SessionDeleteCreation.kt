package io.github.stream29.kodex.frontend.component.sessioncatalog.viewmodel.sessiondelete

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteDependencies
import io.github.stream29.kodex.app.sessiondelete.contract.SessionDeleteViewModel

public expect fun createSessionDeleteViewModel(
    rootAgentId: AgentId,
    name: String?,
    dependencies: SessionDeleteDependencies,
): SessionDeleteViewModel
