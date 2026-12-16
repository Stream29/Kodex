package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.AgentStatePosition
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpResponse
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters as P
import io.github.stream29.kodex.rpc.contract.http.BusinessRecovery
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests as B
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as R
import io.github.stream29.kodex.rpc.contract.http.StatelessSessionBusiness
import io.github.stream29.kodex.rpc.contract.http.TurnControlRoute
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests

public actual fun httpStatelessAgentBusiness(client: BusinessHttpClient): StatelessAgentBusiness =
    object : StatelessAgentBusiness {
        override suspend fun getHead(agentId: AgentId) = client.unary(R.head, P.Agent(agentId), Unit)
        override suspend fun getStateAt(position: AgentStatePosition) = client.unary(R.stateAt, position, Unit)
        override fun observeHead(agentId: AgentId) = client.snapshots(R.headChanges, P.Agent(agentId), Unit)
        override fun observeTurnState(agentId: AgentId) = client.snapshots(R.turnState, P.Agent(agentId), Unit)
        override fun observeControlsSnapshot(agentId: AgentId) = client.snapshots(R.controlsSnapshot, P.Agent(agentId), Unit)
        override fun observeStreamingContent(agentId: AgentId, cursor: StreamingCursor) =
            client.snapshots(R.streamingContent, P.Agent(agentId), cursor)
        override fun observeAcpConfigOptions(agentId: AgentId) =
            client.snapshots(AgentBusinessRoutes.getAcpConfigOptionsFlow, P.Agent(agentId), Unit)

        override suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit) =
            client.accept(R.submit, P.Agent(agentId), request, request.commandId)
        override suspend fun submitAskUserAnswer(agentId: AgentId, askId: AskId, request: B.SubmitAnswer) =
            client.unary(R.submitAskUserAnswer, P.Ask(agentId, askId), request)
        override suspend fun resume(agentId: AgentId, request: TurnControlRequests.AtEpoch) =
            client.accept(R.resume, P.Agent(agentId), request, request.commandId)
        override suspend fun compact(agentId: AgentId, request: TurnControlRequests.AtEpoch) =
            client.accept(R.compact, P.Agent(agentId), request, request.commandId)
        override suspend fun switchLlm(agentId: AgentId, request: TurnControlRequests.SwitchLlm) =
            client.accept(R.switchLlm, P.Agent(agentId), request, request.commandId)
        override suspend fun revertTo(agentId: AgentId, request: TurnControlRequests.RevertTo) =
            client.accept(R.revertTo, P.Agent(agentId), request, request.commandId)
        override suspend fun clearPending(agentId: AgentId, request: TurnControlRequests.AtEpoch) =
            client.accept(R.clearPending, P.Agent(agentId), request, request.commandId)
        override suspend fun stop(agentId: AgentId, request: AgentControlStopRequest) =
            client.unary(R.stop, P.Agent(agentId), request)

        override suspend fun spawnSubagent(request: SubagentSpawnRequest): Nothing =
            throw UnsupportedOperationException("Subagent creation is available through POST /api/cli.")
        override suspend fun completeAgent(agentId: AgentId, request: B.CompleteAgent) =
            client.unary(R.completeAgent, P.Agent(agentId), request)

        override suspend fun reopenAgent(agentId: AgentId) = client.unary(R.reopenAgent, P.Agent(agentId), Unit)
        override suspend fun createAskUser(agentId: AgentId, request: B.CreateAsk): Nothing =
            throw UnsupportedOperationException("AskUser creation is available through POST /api/cli.")
    }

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

private suspend fun <P, B> BusinessHttpClient.accept(
    route: TurnControlRoute<P, B>, parameters: P, body: B, commandId: String,
): TurnControlAccepted {
    val http = BusinessHttpRoute(
        route.family, route.id, route.method, route.relativePath, route.url, route.requestSerializer,
        route.responseSerializer, BusinessHttpResponse.Json, route.businessMethod, null, route.scope,
        requiresBearer = false, budget = route.budget, recovery = BusinessRecovery.TurnControl,
        domainErrors = route.domainErrors, successStatus = route.status,
    )
    val receipt = unary(http, parameters, body)
    if (receipt.commandId != commandId) {
        throw BusinessCallException(BusinessCallFailure.Unconfirmed, route.id, "Accepted a different command ID")
    }
    return receipt
}
