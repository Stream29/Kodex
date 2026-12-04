package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters as P
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests as B
import io.github.stream29.kodex.rpc.models.AgentWorkspaceSnapshot
import io.github.stream29.kodex.rpc.models.AgentWorkspaceUpdateResult
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.SubagentSpawnRequest
import io.github.stream29.kodex.rpc.models.TextKey
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse

public actual fun httpAgentBusiness(client: BusinessHttpClient, preview: HttpAgentPreview): AgentBusiness =
    HttpAgentBusinessAdapter(client, preview)

private class HttpAgentBusinessAdapter(
    private val client: BusinessHttpClient,
    private val preview: HttpAgentPreview,
) : AgentBusiness {
    override suspend fun submit(agentId: AgentId, content: List<ContentItem>, expectedInvocationId: String?) =
        client.unary(A.submit, P.Agent(agentId), B.Submit(content, expectedInvocationId))

    override suspend fun cancelRunningTurn(agentId: AgentId) =
        client.unary(A.cancelRunningTurn, P.Agent(agentId), Unit)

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
    override suspend fun compareAndSetSettings(agentId: AgentId, expect: KodexAgentSettings, update: KodexAgentSettings) =
        client.unary(A.compareAndSetSettings, P.Agent(agentId), B.CompareAndSet(expect, update))
    override suspend fun getWorkspace(agentId: AgentId) =
        client.unary(A.getWorkspace, P.Agent(agentId), Unit)
    override suspend fun compareAndSetWorkspace(agentId: AgentId, expect: AgentWorkspaceSnapshot, update: AgentWorkspaceSnapshot) =
        client.unary(A.compareAndSetWorkspace, P.Agent(agentId), B.CompareAndSet(expect, update))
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
    override suspend fun createAskUser(agentId: AgentId, arguments: RequestUserInputArgs) =
        client.unary(A.createAskUser, P.Agent(agentId), B.CreateAsk(arguments))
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

    override suspend fun getShellSessions(agentId: AgentId) = client.unary(A.getShellSessions, P.Agent(agentId), Unit)
    override fun getShellSessionsFlow(agentId: AgentId) = client.snapshots(A.getShellSessionsFlow, P.Agent(agentId), Unit)
    override suspend fun readShellSessionOutput(
        agentId: AgentId, shellSessionId: Int, offset: ULong, limit: UInt, expectedRegistrationNonce: String?,
    ) = client.unary(A.readShellSessionOutput, P.Shell(agentId, shellSessionId), B.ReadShell(offset, limit, expectedRegistrationNonce))
    override suspend fun writeShellSessionStdin(agentId: AgentId, shellSessionId: Int, chars: String, closeInput: Boolean) =
        client.unary(A.writeShellSessionStdin, P.Shell(agentId, shellSessionId), B.WriteShell(chars, closeInput))
    override suspend fun closeShellSession(agentId: AgentId, shellSessionId: Int, expectedRegistrationNonce: String?) =
        client.unary(A.closeShellSession, P.Shell(agentId, shellSessionId), B.CloseShell(expectedRegistrationNonce))
}
