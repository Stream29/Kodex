package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentturn.contract.ControlsSnapshot
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessHttpRoute
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters as P
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests as B
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes as S
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlin.uuid.Uuid

public actual fun httpAgentBusiness(client: BusinessHttpClient, preview: HttpAgentPreview): AgentBusiness =
    HttpAgentBusinessAdapter(client, preview)

public actual fun builtInSessionObservations(runtime: AgentBusiness, onStreamHealthy: (String) -> Unit): AgentBusiness =
    (runtime as? HttpAgentBusinessAdapter)?.sessionObservations(onStreamHealthy) ?: runtime

private class HttpAgentBusinessAdapter(
    private val client: BusinessHttpClient,
    private val preview: HttpAgentPreview,
) : AgentBusiness {
    private val kernel = httpStatelessAgentBusiness(client)

    fun sessionObservations(onStreamHealthy: (String) -> Unit): AgentBusiness {
        val attempts = client as? SessionHttpAttempts ?: return this
        fun <T> observe(route: BusinessHttpRoute<P.Agent, Unit, T>, id: AgentId) =
            attempts.observeOnce(route, P.Agent(id), Unit) { onStreamHealthy(route.id) }
        return object : AgentBusiness by this {
            override suspend fun getCacheNonce(agentId: AgentId) =
                attempts.unaryOnce(S.head, P.Agent(agentId), Unit).revertClock.value
            override fun getCacheNonceFlow(agentId: AgentId) =
                observe(S.headChanges, agentId).map { it.revertClock.value }.distinctUntilChanged()
            override fun getLatestIndexFlow(agentId: AgentId) =
                observe(S.headChanges, agentId).map { it.headIndex }.distinctUntilChanged()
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

    override suspend fun cancelRunningTurn(agentId: AgentId) =
        client.unary(A.cancelRunningTurn, P.Agent(agentId), Unit)

    override fun observeControls(agentId: AgentId): Flow<ControlsSnapshot> =
        kernel.observeControlsSnapshot(agentId)

    override suspend fun completeAgent(agentId: AgentId, expectedInvocationId: String?) {
        kernel.completeAgent(agentId, B.CompleteAgent(expectedInvocationId))
    }

    override suspend fun getCacheNonce(agentId: AgentId) = kernel.getHead(agentId).revertClock.value
    override fun getCacheNonceFlow(agentId: AgentId) =
        kernel.observeHead(agentId).map { it.revertClock.value }.distinctUntilChanged()
    override suspend fun getLatestIndex(agentId: AgentId) = kernel.getHead(agentId).headIndex
    override fun getLatestIndexFlow(agentId: AgentId) =
        kernel.observeHead(agentId).map { it.headIndex }.distinctUntilChanged()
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
    override suspend fun renameSession(agentId: AgentId, name: String) =
        client.unary(A.renameSession, P.Agent(agentId), B.RenameSession(name))
    override suspend fun getAcpConfigOptions(agentId: AgentId): List<AcpConfigOption> =
        client.unary(A.getAcpConfigOptions, P.Agent(agentId), Unit)
    override fun getAcpConfigOptionsFlow(agentId: AgentId): Flow<List<AcpConfigOption>> =
        client.snapshots(A.getAcpConfigOptionsFlow, P.Agent(agentId), Unit)
    override suspend fun setAcpConfigOption(agentId: AgentId, configId: String, value: String): List<AcpConfigOption> =
        client.unary(A.setAcpConfigOption, P.Agent(agentId), B.SetAcpConfigOption(configId, value))
    override suspend fun getState(agentId: AgentId) = preview.getState(agentId)
    override fun getStateFlow(agentId: AgentId) = preview.getStateFlow(agentId)
    override fun followText(agentId: AgentId, nonce: Long, textKey: TextKey, offset: UInt) =
        preview.followText(agentId, nonce, textKey, offset)

    override suspend fun submitAskUserAnswer(agentId: AgentId, askId: AskId, response: RequestUserInputResponse) {
        kernel.submitAskUserAnswer(agentId, askId, TurnControlRequests.SubmitAskUserAnswer(Uuid.random().toString(), response))
    }
}

internal fun retiredAgentHttpMethod(replacement: String): Nothing =
    throw UnsupportedOperationException("Retired Agent HTTP method; use $replacement.")
