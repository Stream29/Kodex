package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryQuery
import io.github.stream29.kodex.agentstorage.contract.AgentHistoryResult
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailStreamStep
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentDetailWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateFrame
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamState
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateStreamStep
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateTargetBinding
import io.github.stream29.kodex.app.sessioncatalog.contract.AgentStateWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.reduceAgentDetailWireInput
import io.github.stream29.kodex.app.sessioncatalog.contract.reduceAgentStateWireInput
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters as P
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests as B
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesQuery
import io.github.stream29.kodex.rpc.contract.http.ContextSourcesResult
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as R
import io.github.stream29.kodex.rpc.models.AgentCommitsPage
import io.github.stream29.kodex.rpc.models.AgentCommitsQuery
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.AgentSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentSnapshotResult
import io.github.stream29.kodex.rpc.models.AgentStatusSnapshotProjection
import io.github.stream29.kodex.rpc.models.AgentStatusSnapshotQuery
import io.github.stream29.kodex.rpc.models.AgentTargetToken
import io.github.stream29.kodex.rpc.models.AskUserReceipt
import io.github.stream29.kodex.rpc.models.AuthSession
import io.github.stream29.kodex.rpc.models.CommitProgressRequest
import io.github.stream29.kodex.rpc.models.CompactResult
import io.github.stream29.kodex.rpc.models.CompactResultQuery
import io.github.stream29.kodex.rpc.models.CreateAskUserRequest
import io.github.stream29.kodex.rpc.models.ListAskUsersQuery
import io.github.stream29.kodex.rpc.models.StreamingContentFrame
import io.github.stream29.kodex.rpc.models.StreamingCursor
import io.github.stream29.kodex.rpc.models.ThrowTurnRequest
import io.github.stream29.kodex.rpc.models.TurnControlAccepted
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.withContext

public actual fun httpAgentBusiness(client: BusinessHttpClient): AgentBusiness =
    HttpAgentBusinessAdapter(client, ExpectedSubject(null))

public actual fun httpAgentBusiness(client: BusinessHttpClient, session: AuthSession): AgentBusiness =
    HttpAgentBusinessAdapter(client, expectedSubject(session))

private class HttpAgentBusinessAdapter(
    private val client: BusinessHttpClient,
    private val subject: ExpectedSubject,
) : AgentBusiness {
    override suspend fun snapshot(agentId: AgentId, query: AgentSnapshotQuery): AgentSnapshotResult =
        withContext(subject) { client.unary(A.snapshot, P.Agent(agentId), query) }

    override suspend fun history(agentId: AgentId, query: AgentHistoryQuery): AgentHistoryResult =
        withContext(subject) {
            client.unary(A.history, P.Agent(agentId), query, mayRetry = { query !is AgentHistoryQuery.ContextAxis })
        }

    override suspend fun contextSources(agentId: AgentId, query: ContextSourcesQuery): ContextSourcesResult =
        withContext(subject) {
            client.unary(A.contextSources, P.Agent(agentId), query, mayRetry = { false })
        }

    override suspend fun renameAgent(agentId: AgentId, name: String): Unit =
        client.unary(A.renameAgent, P.Agent(agentId), B.RenameAgent(name), mayRetry = { false })

    override suspend fun renameSession(rootAgentId: AgentId, name: String): Unit =
        client.unary(
            A.renameAgent,
            P.Agent(rootAgentId),
            B.RenameAgent(name, requireRoot = true),
            mayRetry = { false },
        )

    override suspend fun readCommits(agentId: AgentId, query: AgentCommitsQuery): AgentCommitsPage =
        client.unary(A.readCommits, P.Agent(agentId), query)

    override suspend fun statusSnapshot(query: AgentStatusSnapshotQuery): AgentStatusSnapshotProjection {
        val result = client.unary(A.statusSnapshot, Unit, query)
        if (query.agentId != null && result.agentId != query.agentId) {
            throw BusinessCallException(
                BusinessCallFailure.Unconfirmed,
                A.statusSnapshot.id,
                "Returned status snapshot for a different agent ID",
            )
        }
        return result
    }

    override fun observeControlsSnapshot(agentId: AgentId): Flow<AgentDetailFrame> = flow {
        var state: AgentDetailStreamState = AgentDetailStreamState.AwaitingFirstFrame(observationRoundToken = 0L)
        client.snapshots(R.controlsSnapshot, P.Agent(agentId), Unit).collect { frame ->
            state = when (val step = reduceAgentDetailWireInput(state, AgentDetailWireInput.Frame(frame))) {
                is AgentDetailStreamStep.ReadyEstablished -> step.state
                is AgentDetailStreamStep.Updated -> step.state
                is AgentDetailStreamStep.KeepaliveIgnored -> step.state
                is AgentDetailStreamStep.Closed -> step.state
                is AgentDetailStreamStep.Rejected -> throw BusinessCallException(
                    BusinessCallFailure.Unconfirmed,
                    R.controlsSnapshot.id,
                    "A52 detail stream frame rejected: ${step.reason}",
                )
            }
            emit(frame)
        }
        when (val end = reduceAgentDetailWireInput(state, AgentDetailWireInput.EndOfStream)) {
            is AgentDetailStreamStep.Closed -> Unit
            is AgentDetailStreamStep.Rejected -> throw BusinessCallException(
                BusinessCallFailure.Unconfirmed,
                R.controlsSnapshot.id,
                "A52 detail stream ended illegally: ${end.reason}",
            )
            else -> throw BusinessCallException(
                BusinessCallFailure.Unconfirmed,
                R.controlsSnapshot.id,
                "Unexpected A52 detail stream end step: $end",
            )
        }
    }

    override fun observeAgentState(agentId: AgentId): Flow<AgentStateFrame> = flow {
        var state: AgentStateStreamState = AgentStateStreamState.AwaitingSnapshot(
            binding = AgentStateTargetBinding(targetAgentId = agentId),
        )
        client.snapshots(R.agentState, P.Agent(agentId), Unit).collect { frame ->
            state = when (val step = reduceAgentStateWireInput(state, AgentStateWireInput.Frame(frame))) {
                is AgentStateStreamStep.ReadyEstablished -> step.state
                is AgentStateStreamStep.Updated -> step.state
                is AgentStateStreamStep.ChildrenInvalidated -> step.state
                is AgentStateStreamStep.Deleted -> step.state
                is AgentStateStreamStep.KeepaliveIgnored -> step.state
                is AgentStateStreamStep.Closed -> step.state
                is AgentStateStreamStep.Rejected -> throw BusinessCallException(
                    BusinessCallFailure.Unconfirmed,
                    R.agentState.id,
                    "A72 stream frame rejected: ${step.reason}",
                )
            }
            emit(frame)
        }
        when (val end = reduceAgentStateWireInput(state, AgentStateWireInput.EndOfStream)) {
            is AgentStateStreamStep.Closed -> Unit
            is AgentStateStreamStep.Rejected -> throw BusinessCallException(
                BusinessCallFailure.Unconfirmed,
                R.agentState.id,
                "A72 stream ended illegally: ${end.reason}",
            )
            else -> throw BusinessCallException(
                BusinessCallFailure.Unconfirmed,
                R.agentState.id,
                "Unexpected A72 stream end step: $end",
            )
        }
    }

    override fun observeStreamingContent(agentId: AgentId, cursor: StreamingCursor): Flow<StreamingContentFrame> =
        client.snapshots(R.streamingContent, P.Agent(agentId), cursor)

    override suspend fun submit(agentId: AgentId, request: TurnControlRequests.Submit): TurnControlAccepted =
        accept(R.submit, P.Agent(agentId), request, request.commandId)

    override suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        request: B.SubmitAnswer,
    ): AskUserEntry {
        val entry = client.unary(R.submitAskUserAnswer, P.Ask(agentId, askId), request, mayRetry = { false })
        if (entry.askId != askId) {
            throw BusinessCallException(
                BusinessCallFailure.Unconfirmed,
                R.submitAskUserAnswer.id,
                "Returned a different ask ID",
            )
        }
        return entry
    }

    override suspend fun resume(agentId: AgentId, request: TurnControlRequests.AtRevertClock): TurnControlAccepted =
        accept(R.resume, P.Agent(agentId), request, request.commandId)

    override suspend fun compact(agentId: AgentId, request: TurnControlRequests.Compact): TurnControlAccepted =
        accept(R.compact, P.Agent(agentId), request, request.commandId)

    override suspend fun compactResult(agentId: AgentId, request: CompactResultQuery): CompactResult {
        val result = client.unary(
            R.compactResult,
            P.Agent(agentId),
            request,
            mayRetry = { request.targetRevertClock != null },
        )
        if (result.commandId != request.commandId) {
            throw BusinessCallException(
                BusinessCallFailure.Unconfirmed, R.compactResult.id, "Returned a different command ID",
            )
        }
        if (request.targetRevertClock != null && result.targetRevertClock != null &&
            result.targetRevertClock != request.targetRevertClock
        ) {
            throw BusinessCallException(
                BusinessCallFailure.Unconfirmed, R.compactResult.id, "Returned a different target revert clock",
            )
        }
        return result
    }

    override suspend fun switchLlm(agentId: AgentId, request: TurnControlRequests.SwitchLlm): TurnControlAccepted =
        switchLlmTarget(AgentTargetToken.of(agentId), request)

    override suspend fun switchLlmTarget(
        target: AgentTargetToken,
        request: TurnControlRequests.SwitchLlm,
    ): TurnControlAccepted = accept(R.switchLlm, P.AgentOrSelf(target), request, request.commandId)

    override suspend fun revertTo(agentId: AgentId, request: TurnControlRequests.RevertTo): TurnControlAccepted =
        accept(R.revertTo, P.Agent(agentId), request, request.commandId)

    override suspend fun stop(agentId: AgentId, request: AgentControlStopRequest): StopResult =
        client.unary(R.stop, P.Agent(agentId), request, mayRetry = { false })

    override suspend fun commitProgress(request: CommitProgressRequest): TurnControlAccepted =
        accept(R.commitProgress, Unit, request, request.commandId)

    override suspend fun throwTurn(request: ThrowTurnRequest): StopResult =
        client.unary(R.throwTurn, Unit, request, mayRetry = { false })

    override suspend fun createAskUser(request: CreateAskUserRequest): AskUserReceipt {
        val receipt = client.unary(A.createAskUser, Unit, request, mayRetry = { false })
        if (request.agentId != null && receipt.agentId != request.agentId) {
            throw BusinessCallException(
                BusinessCallFailure.Unconfirmed,
                A.createAskUser.id,
                "Created ask user entry for a different agent ID",
            )
        }
        return receipt
    }

    override suspend fun createAskAndWait(request: CreateAskUserRequest): RequestUserInputResponse =
        client.unary(A.createAskAndWait, Unit, request, mayRetry = { false })

    override suspend fun readAskUser(agentId: AgentId, askId: AskId): AskUserReceipt? {
        val receipt = client.unary(A.readAskUser, P.Ask(agentId, askId), Unit)
        if (receipt != null && (receipt.agentId != agentId || receipt.entry.askId != askId)) {
            throw BusinessCallException(
                BusinessCallFailure.Unconfirmed,
                A.readAskUser.id,
                "Returned a different ask user target",
            )
        }
        return receipt
    }

    override suspend fun listAskUsers(query: ListAskUsersQuery): List<AskUserReceipt> {
        val receipts = client.unary(A.listAskUsers, Unit, query)
        if (query.agentId != null && receipts.any { it.agentId != query.agentId }) {
            throw BusinessCallException(
                BusinessCallFailure.Unconfirmed,
                A.listAskUsers.id,
                "Returned ask user entries for a different agent ID",
            )
        }
        return receipts
    }

    override fun awaitAskUserAnswer(agentId: AgentId, askId: AskId): Flow<RequestUserInputResponse> = flow {
        var received = false
        client.snapshots(A.awaitAskUserAnswer, P.Ask(agentId, askId), Unit)
            .take(1)
            .collect { response ->
                received = true
                emit(response)
            }
        if (!received) {
            throw BusinessCallException(
                BusinessCallFailure.Transient,
                A.awaitAskUserAnswer.id,
                "Ask user answer stream ended before delivering an answer",
            )
        }
    }

    private suspend fun <Params, Body> accept(
        route: BusinessHttpRoute<Params, Body, TurnControlAccepted>,
        parameters: Params,
        body: Body,
        commandId: String,
    ): TurnControlAccepted {
        val receipt = client.unary(route, parameters, body, mayRetry = { false })
        if (receipt.commandId != commandId) {
            throw BusinessCallException(BusinessCallFailure.Unconfirmed, route.id, "Accepted a different command ID")
        }
        return receipt
    }
}
