package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests as B
import io.github.stream29.kodex.rpc.contract.http.StatelessSessionBusiness
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest

public actual fun httpStatelessSessionBusiness(client: BusinessHttpClient): StatelessSessionBusiness {
    val global = httpGlobalBusiness(client)
    return object : StatelessSessionBusiness {
        override suspend fun spawnSession(request: SessionSpawnRequest) = global.spawnSession(request)
        override suspend fun forkAgent(agentId: AgentId): AgentId = global.forkAgent(agentId)
        override suspend fun forkAgentHistory(agentId: AgentId, boundary: B.HistoryBoundary) =
            global.forkAgentHistory(agentId, boundary.untilExclusive, boundary.expectedRevertClock)
        override suspend fun archiveSession(rootAgentId: AgentId) = global.archiveSession(rootAgentId)
        override suspend fun unarchiveSession(rootAgentId: AgentId) = global.unarchiveSession(rootAgentId)
        override fun observeSessionCatalog() = global.unifiedSessionCatalogNonce()
    }
}
