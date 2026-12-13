package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessSseMaxConsecutiveFailures
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.AgentStatePosition
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpResponse
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters as P
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests as B
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentBusiness
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as R
import io.github.stream29.kodex.rpc.contract.http.StatelessSessionBusiness
import io.github.stream29.kodex.rpc.contract.http.TurnControlRoute
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow

public actual fun httpStatelessAgentBusiness(client: BusinessHttpClient): StatelessAgentBusiness =
    object : StatelessAgentBusiness {
        override suspend fun getHead(agentId: AgentId) = client.unary(R.head, P.Agent(agentId), Unit)
        override suspend fun getStateAt(position: AgentStatePosition) = client.unary(R.stateAt, position, Unit)
        override fun observeHead(agentId: AgentId) = client.snapshots(R.headChanges, P.Agent(agentId), Unit)
        override fun observeTurnState(agentId: AgentId) = client.snapshots(R.turnState, P.Agent(agentId), Unit)
        override fun observeControlsSnapshot(agentId: AgentId) = client.snapshots(R.controlsSnapshot, P.Agent(agentId), Unit)
        override fun observeStreamingContent(agentId: AgentId, cursor: StreamingCursor) =
            client.snapshots(R.streamingContent, P.Agent(agentId), cursor)
        override fun observeTurnErrors(agentId: AgentId) = client.snapshots(R.turnErrors, P.Agent(agentId), Unit)
        override fun observeAcpConfigOptions(agentId: AgentId) =
            client.snapshots(AgentBusinessRoutes.getAcpConfigOptionsFlow, P.Agent(agentId), Unit)

        override suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit) =
            client.accept(R.submit, P.Agent(agentId), request, request.commandId)
        override suspend fun submitAskUserAnswer(agentId: AgentId, askId: AskId, request: TurnControlRequests.SubmitAskUserAnswer) =
            client.accept(R.submitAskUserAnswer, P.Ask(agentId, askId), request, request.commandId)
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
        requiresBearer = false, budget = route.budget, domainErrors = route.domainErrors, successStatus = route.status,
    )
    val receipt = unary(http, parameters, body)
    if (receipt.commandId != commandId) {
        throw BusinessCallException(BusinessCallFailure.Unconfirmed, route.id, "Accepted a different command ID")
    }
    return receipt
}

public actual fun StatelessAgentBusiness.followStreamingContent(
    agentId: AgentId, start: StreamingCursor,
): Flow<StreamingContentFrame.Delta> = flow {
    var next = start
    var failures = 0
    while (true) {
        val requested = next
        var replayUntil: ULong? = null
        var retry: BusinessCallException? = null
        try {
            observeStreamingContent(agentId, requested).catch { cause ->
                val failure = cause as? BusinessCallException ?: throw cause
                if (failure.failure != BusinessCallFailure.Transient &&
                    failure.reportedError?.code != BusinessErrorCode.UNAVAILABLE
                ) throw failure
                retry = failure
            }.collect { frame ->
                when (frame) {
                    is StreamingContentFrame.Snapshot -> {
                        if (replayUntil != null || frame.cursor != requested) invalidStreamingFrame("Unexpected snapshot cursor")
                        replayUntil = frame.liveFromOffset
                    }
                    is StreamingContentFrame.Delta -> {
                        if (replayUntil == null || frame.cursor.copy(offset = next.offset) != next) {
                            invalidStreamingFrame("Delta does not belong to the requested flow")
                        }
                        if (frame.cursor.offset > next.offset) throw StreamingGap()
                        if (frame.cursor.offset == next.offset) {
                            emit(frame)
                            next = next.copy(offset = next.offset + 1uL)
                            failures = 0
                        }
                    }
                }
            }
        } catch (_: StreamingGap) {
            retry = BusinessCallException(BusinessCallFailure.Transient, R.streamingContent.id, "Gap at offset ${next.offset}")
        }
        // A clean end before the advertised replay is drained can be a disconnect between frames.
        // Otherwise the finite attempt completed; do not start another subscription at the tail.
        val replayEnd = replayUntil
        if (retry == null && replayEnd != null && next.offset >= replayEnd) return@flow
        if (++failures >= BusinessSseMaxConsecutiveFailures) {
            throw retry ?: BusinessCallException(
                BusinessCallFailure.Transient, R.streamingContent.id, "Stream ended at offset ${next.offset}",
            )
        }
        delay(backoff(failures))
    }
}

private class StreamingGap : Exception()

private fun invalidStreamingFrame(detail: String): Nothing =
    throw BusinessCallException(BusinessCallFailure.Unconfirmed, R.streamingContent.id, detail)
