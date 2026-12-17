package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters as P
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests as B
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as R
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentControlThrowRequest
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests

public actual fun httpAgentBusiness(client: BusinessHttpClient): AgentBusiness = HttpAgentBusinessAdapter(client)

private class HttpAgentBusinessAdapter(
    private val client: BusinessHttpClient,
) : AgentBusiness {
    override suspend fun snapshot(agentId: AgentId, query: AgentSnapshotQuery) =
        client.unary(A.snapshot, P.Agent(agentId), query)
    override suspend fun history(agentId: AgentId, query: AgentHistoryQuery) =
        client.unary(A.history, P.Agent(agentId), query)
    override fun observeHead(agentId: AgentId) = client.snapshots(R.headChanges, P.Agent(agentId), Unit)
    override fun observeTurnState(agentId: AgentId) = client.snapshots(R.turnState, P.Agent(agentId), Unit)
    override fun observeControlsSnapshot(agentId: AgentId) = client.snapshots(R.controlsSnapshot, P.Agent(agentId), Unit)
    override fun observeStreamingContent(agentId: AgentId, cursor: StreamingCursor) =
        client.snapshots(R.streamingContent, P.Agent(agentId), cursor)
    override fun observeAcpConfigOptions(agentId: AgentId) =
        client.snapshots(A.getAcpConfigOptionsFlow, P.Agent(agentId), Unit)

    override suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit) =
        accept(R.submit, agentId, request, request.commandId)
    override suspend fun submitAskUserAnswer(agentId: AgentId, askId: AskId, request: B.SubmitAnswer) =
        client.unary(R.submitAskUserAnswer, P.Ask(agentId, askId), request)
    override suspend fun resume(agentId: AgentId, request: TurnControlRequests.AtEpoch) =
        accept(R.resume, agentId, request, request.commandId)
    override suspend fun compact(agentId: AgentId, request: TurnControlRequests.Compact) =
        accept(R.compact, agentId, request, request.commandId)
    override suspend fun switchLlm(agentId: AgentId, request: TurnControlRequests.SwitchLlm) =
        accept(R.switchLlm, agentId, request, request.commandId)
    override suspend fun revertTo(agentId: AgentId, request: TurnControlRequests.RevertTo) =
        accept(R.revertTo, agentId, request, request.commandId)
    override suspend fun clearPending(agentId: AgentId, request: TurnControlRequests.ClearPending) =
        accept(R.clearPending, agentId, request, request.commandId)
    override suspend fun stop(agentId: AgentId, request: AgentControlStopRequest) =
        client.unary(R.stop, P.Agent(agentId), request)

    override suspend fun completeAgent(agentId: AgentId, request: B.CompleteAgent) =
        client.unary(R.completeAgent, P.Agent(agentId), request)
    override suspend fun throwTurn(agentId: AgentId, request: AgentControlThrowRequest) =
        client.unary(R.throwTurn, P.Agent(agentId), request)

    override suspend fun compareAndSetSettings(agentId: AgentId, expect: KodexAgentSettings, update: KodexAgentSettings) =
        client.unary(A.compareAndSetSettings, P.Agent(agentId), B.CompareAndSet(expect, update))
    override suspend fun renameSession(agentId: AgentId, name: String) =
        client.unary(A.renameSession, P.Agent(agentId), B.RenameSession(name))

    private suspend fun <T> accept(
        route: BusinessHttpRoute<P.Agent, T, TurnControlAccepted>,
        agentId: AgentId,
        body: T,
        commandId: String,
    ): TurnControlAccepted {
        val receipt = client.unary(route, P.Agent(agentId), body)
        if (receipt.commandId != commandId) {
            throw BusinessCallException(BusinessCallFailure.Unconfirmed, route.id, "Accepted a different command ID")
        }
        return receipt
    }
}
