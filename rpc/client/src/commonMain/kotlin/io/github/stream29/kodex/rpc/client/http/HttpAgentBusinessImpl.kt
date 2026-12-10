package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters as P
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests as B
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

public actual fun httpAgentBusiness(client: BusinessHttpClient, preview: HttpAgentPreview): AgentBusiness =
    HttpAgentBusinessAdapter(client, preview)

public actual fun builtInSessionObservations(runtime: AgentBusiness, onStreamHealthy: (String) -> Unit): AgentBusiness =
    (runtime as? HttpAgentBusinessAdapter)?.sessionObservations(onStreamHealthy) ?: runtime

private class HttpAgentBusinessAdapter(
    private val client: BusinessHttpClient,
    private val preview: HttpAgentPreview,
) : AgentBusiness {
    fun sessionObservations(onStreamHealthy: (String) -> Unit): AgentBusiness {
        val attempts = client as? SessionHttpAttempts ?: return this
        fun <T> observe(route: BusinessHttpRoute<P.Agent, Unit, T>, id: AgentId) =
            attempts.observeOnce(route, P.Agent(id), Unit) { onStreamHealthy(route.id) }
        return object : AgentBusiness by this {
            override suspend fun keepAgentAlive(agentId: AgentId) = attempts.unaryOnce(A.keepAgentAlive, P.Agent(agentId), Unit)
            override suspend fun getCacheNonce(agentId: AgentId) = attempts.unaryOnce(A.getCacheNonce, P.Agent(agentId), Unit)
            override fun getCacheNonceFlow(agentId: AgentId) = observe(A.getCacheNonceFlow, agentId)
            override fun getLatestIndexFlow(agentId: AgentId) = observe(A.getLatestIndexFlow, agentId)
            override fun getStateFlow(agentId: AgentId) = observe(A.getStateFlow, agentId)
            override fun observeControls(agentId: AgentId) = observe(A.observeControls, agentId)
            override fun getRunningTurnFlow(agentId: AgentId) = observe(A.getRunningTurnFlow, agentId)
            override fun getAcpConfigOptionsFlow(agentId: AgentId) = observe(A.getAcpConfigOptionsFlow, agentId)
            override suspend fun getLastCommitsIn(
                agentId: AgentId, cacheNonce: Long, fromInclusive: Int, toInclusive: Int,
                types: Set<AgentCommitType>, limit: Int,
            ) = attempts.unaryOnce(A.getLastCommitsIn, P.Agent(agentId), B.HistoryPage(cacheNonce, fromInclusive, toInclusive, types, limit))
            override suspend fun summarizeWorkIntervals(
                agentId: AgentId, cacheNonce: Long, ranges: List<WorkIntervalRange>,
            ) = attempts.unaryOnce(A.summarizeWorkIntervals, P.Agent(agentId), B.WorkIntervals(cacheNonce, ranges))
        }
    }

    override suspend fun submit(agentId: AgentId, content: List<ContentItem>, expectedInvocationId: String?) =
        client.unary(A.submit, P.Agent(agentId), B.Submit(content, expectedInvocationId))

    override suspend fun cancelRunningTurn(agentId: AgentId) =
        client.unary(A.cancelRunningTurn, P.Agent(agentId), Unit)

    override suspend fun submitControl(
        agentId: AgentId,
        command: TurnControl,
        expectedInvocationId: String?,
    ): ControlAdmission =
        client.unary(
            A.submitControl,
            P.Agent(agentId),
            B.ControlSubmission(command, expectedInvocationId),
        )

    override fun observeControls(agentId: AgentId): Flow<ControlQueueSnapshot> =
        client.snapshots(A.observeControls, P.Agent(agentId), Unit)

    override suspend fun getControlResult(agentId: AgentId, commandId: String): ControlResult? =
        client.unary(A.getControlResult, P.ControlResult(agentId, commandId), Unit)

    override suspend fun getControlLease(agentId: AgentId) =
        client.unary(A.getControlLease, P.Agent(agentId), Unit)

    override fun observeControlLease(agentId: AgentId) =
        client.snapshots(A.observeControlLease, P.Agent(agentId), Unit)

    override suspend fun stopTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId?) =
        client.unary(A.stopTurn, P.Agent(agentId), AgentControlStopRequest(expectedLeaseId))

    override suspend fun spawnSubagent(request: SubagentSpawnRequest) = client.unary(A.spawnSubagent, Unit, request)
    override suspend fun completeAgent(agentId: AgentId, expectedInvocationId: String?) =
        client.unary(A.completeAgent, P.Agent(agentId), B.CompleteAgent(expectedInvocationId))
    override suspend fun keepAgentAlive(agentId: AgentId) = client.unary(A.keepAgentAlive, P.Agent(agentId), Unit)

    override suspend fun getCacheNonce(agentId: AgentId) = client.unary(A.getCacheNonce, P.Agent(agentId), Unit)
    override fun getCacheNonceFlow(agentId: AgentId) = client.snapshots(A.getCacheNonceFlow, P.Agent(agentId), Unit)
    override suspend fun getLatestIndex(agentId: AgentId) = client.unary(A.getLatestIndex, P.Agent(agentId), Unit)
    override fun getLatestIndexFlow(agentId: AgentId) = client.snapshots(A.getLatestIndexFlow, P.Agent(agentId), Unit)
    override suspend fun countCommitsIn(
        agentId: AgentId, cacheNonce: Long, fromInclusive: Int, toInclusive: Int, types: Set<AgentCommitType>,
    ) = client.unary(A.countCommitsIn, P.Agent(agentId), B.HistoryCount(cacheNonce, fromInclusive, toInclusive, types))
    override suspend fun getFirstCommitsIn(
        agentId: AgentId, cacheNonce: Long, fromInclusive: Int, toInclusive: Int, types: Set<AgentCommitType>, limit: Int,
    ) = client.unary(A.getFirstCommitsIn, P.Agent(agentId), B.HistoryPage(cacheNonce, fromInclusive, toInclusive, types, limit))
    override suspend fun getLastCommitsIn(
        agentId: AgentId, cacheNonce: Long, fromInclusive: Int, toInclusive: Int, types: Set<AgentCommitType>, limit: Int,
    ) = client.unary(A.getLastCommitsIn, P.Agent(agentId), B.HistoryPage(cacheNonce, fromInclusive, toInclusive, types, limit))
    override suspend fun summarizeWorkIntervals(
        agentId: AgentId, cacheNonce: Long, ranges: List<WorkIntervalRange>,
    ): List<WorkIntervalSummary> =
        client.unary(A.summarizeWorkIntervals, P.Agent(agentId), B.WorkIntervals(cacheNonce, ranges))
    override suspend fun compareAndSetSettings(agentId: AgentId, expect: KodexAgentSettings, update: KodexAgentSettings) =
        client.unary(A.compareAndSetSettings, P.Agent(agentId), B.CompareAndSet(expect, update))
    override suspend fun getWorkspace(agentId: AgentId) =
        client.unary(A.getWorkspace, P.Agent(agentId), Unit)
    override suspend fun compareAndSetWorkspace(agentId: AgentId, expect: AgentCwd, update: AgentCwd) =
        client.unary(A.compareAndSetWorkspace, P.Agent(agentId), B.CompareAndSet(expect, update))
    override suspend fun reconfigureAgentExecution(agentId: AgentId, request: ReconfigureAgentExecutionRequest) =
        client.unary(A.reconfigureAgentExecution, P.Agent(agentId), request)
    override suspend fun renameSession(agentId: AgentId, name: String) =
        client.unary(A.renameSession, P.Agent(agentId), B.RenameSession(name))
    override suspend fun getAcpConfigOptions(agentId: AgentId): List<AcpConfigOption> =
        client.unary(A.getAcpConfigOptions, P.Agent(agentId), Unit)
    override fun getAcpConfigOptionsFlow(agentId: AgentId): Flow<List<AcpConfigOption>> =
        client.snapshots(A.getAcpConfigOptionsFlow, P.Agent(agentId), Unit)
    override suspend fun setAcpConfigOption(agentId: AgentId, configId: String, value: String): List<AcpConfigOption> =
        client.unary(A.setAcpConfigOption, P.Agent(agentId), B.SetAcpConfigOption(configId, value))
    override suspend fun revertHistory(agentId: AgentId, untilExclusive: Int, expectedCacheNonce: Long) =
        client.unary(A.revertHistory, P.Agent(agentId), B.HistoryBoundary(untilExclusive, expectedCacheNonce))

    override suspend fun getState(agentId: AgentId) = preview.getState(agentId)
    override fun getStateFlow(agentId: AgentId) = preview.getStateFlow(agentId)
    override fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt) =
        preview.followText(agentId, nonce, textKey, offset)

    override suspend fun submitAskUserAnswer(agentId: AgentId, askId: AskId, response: RequestUserInputResponse) =
        client.unary(A.submitAskUserAnswer, P.Ask(agentId, askId), B.SubmitAnswer(response))
    override suspend fun getPendingSteer(agentId: AgentId) = client.unary(A.getPendingSteer, P.Agent(agentId), Unit)
    override fun getPendingSteerFlow(agentId: AgentId) = client.snapshots(A.getPendingSteerFlow, P.Agent(agentId), Unit)
    override suspend fun createAskUser(agentId: AgentId, arguments: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode) =
        client.unary(A.createAskUser, P.Agent(agentId), B.CreateAsk(arguments, deliveryMode))
    override suspend fun awaitAskUserAnswer(agentId: AgentId, askId: AskId): RequestUserInputResponse =
        client.snapshots(A.awaitAskUserAnswer, P.Ask(agentId, askId), Unit).first()
    override suspend fun runWebSearch(agentId: AgentId, commands: SearchCommands) =
        client.unary(A.runWebSearch, P.Agent(agentId), B.WebSearch(commands))
    override suspend fun generateImage(agentId: AgentId, arguments: ImageGenToolArguments) =
        client.unary(A.generateImage, P.Agent(agentId), B.GenerateImage(arguments))

    override suspend fun resume(agentId: AgentId) = client.unary(A.resume, P.Agent(agentId), Unit)
    override suspend fun requestResume(agentId: AgentId) = client.unary(A.requestResume, P.Agent(agentId), Unit)
    override suspend fun forcedCompact(agentId: AgentId) = client.unary(A.forcedCompact, P.Agent(agentId), Unit)
    override suspend fun clearPending(agentId: AgentId) = client.unary(A.clearPending, P.Agent(agentId), Unit)
    override suspend fun getRunningTurn(agentId: AgentId) = client.unary(A.getRunningTurn, P.Agent(agentId), Unit)
    override fun getRunningTurnFlow(agentId: AgentId) = client.snapshots(A.getRunningTurnFlow, P.Agent(agentId), Unit)
}
