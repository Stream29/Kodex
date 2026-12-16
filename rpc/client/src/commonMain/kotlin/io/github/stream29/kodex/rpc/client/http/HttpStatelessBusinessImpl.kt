package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters as P
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests as B
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessSessionBusiness
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest

public actual fun httpStatelessSessionBusiness(client: BusinessHttpClient): StatelessSessionBusiness =
    object : StatelessSessionBusiness {
        override suspend fun spawnSession(request: SessionSpawnRequest) =
            client.unary(GlobalBusinessRoutes.spawnSession, Unit, request)
        override suspend fun forkAgent(agentId: AgentId): Nothing =
            throw UnsupportedOperationException("Forking an agent is available through POST /api/cli.")
        override suspend fun forkAgentHistory(agentId: AgentId, boundary: B.HistoryBoundary) =
            client.unary(GlobalBusinessRoutes.forkAgentHistory, P.Agent(agentId), boundary)
        override suspend fun archiveSession(rootAgentId: AgentId) =
            client.unary(GlobalBusinessRoutes.archiveSession, P.Root(rootAgentId), Unit)
        override suspend fun unarchiveSession(rootAgentId: AgentId) =
            client.unary(GlobalBusinessRoutes.unarchiveSession, P.Root(rootAgentId), Unit)
        override fun observeSessionCatalog() = client.snapshots(GlobalBusinessRoutes.unifiedSessionCatalogNonce, Unit, Unit)
    }
