package io.github.stream29.kodex.rpc.client

import io.github.stream29.kodex.acp.contract.AcpConfigOption
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlQueueSnapshot
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.SearchCommands
import io.github.stream29.kodex.openai.SearchResponse
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import io.github.stream29.kodex.rpc.models.AgentControlLease
import io.github.stream29.kodex.rpc.models.AgentControlStopResult
import io.github.stream29.kodex.rpc.models.AgentStateValue
import io.github.stream29.kodex.rpc.models.GeneratedImagePayload
import io.github.stream29.kodex.rpc.models.ImageGenToolArguments
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionRequest
import io.github.stream29.kodex.rpc.models.ReconfigureAgentExecutionResult
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import io.github.stream29.kodex.utils.rpcexception.SessionNotActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlinx.rpc.withService
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

internal abstract class StubAgentRuntimeRpc : AgentRuntimeRpc {
    override suspend fun keepAgentAlive(agentId: AgentId): Unit = error("Unexpected activation in timeline probe")
    override suspend fun spawnSubagent(
        request: io.github.stream29.kodex.rpc.models.SubagentSpawnRequest,
    ): io.github.stream29.kodex.rpc.models.SubagentSpawnResult = error("Unexpected spawn in timeline probe")
    override suspend fun completeAgent(agentId: AgentId, expectedInvocationId: String?): Unit =
        error("Unexpected completion in timeline probe")
    override suspend fun submitControl(agentId: AgentId, command: TurnControl, expectedInvocationId: String?): ControlAdmission =
        throw UnsupportedOperationException()
    override fun observeControls(agentId: AgentId): Flow<ControlQueueSnapshot> = throw UnsupportedOperationException()
    override suspend fun getControlResult(agentId: AgentId, commandId: String): ControlResult? =
        throw UnsupportedOperationException()
    override suspend fun getControlLease(agentId: AgentId): AgentControlLease? = throw UnsupportedOperationException()
    override fun observeControlLease(agentId: AgentId): Flow<AgentControlLease?> = throw UnsupportedOperationException()
    override suspend fun stopTurn(agentId: AgentId, expectedLeaseId: TurnLeaseId?): AgentControlStopResult =
        throw UnsupportedOperationException()
    override suspend fun getState(agentId: AgentId): AgentStateValue = throw UnsupportedOperationException()
    override fun getStateFlow(agentId: AgentId): Flow<AgentStateValue> = throw UnsupportedOperationException()
    override fun currentFlow(agentId: AgentId, nonce: Long): Flow<AgentStreamEvent> =
        throw UnsupportedOperationException()
    override suspend fun submit(agentId: AgentId, content: List<ContentItem>, expectedInvocationId: String?) =
        throw UnsupportedOperationException()
    override suspend fun submitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
    ) = throw UnsupportedOperationException()
    override suspend fun getPendingSteer(agentId: AgentId): List<AgentCommit.Steerable> =
        throw UnsupportedOperationException()
    override fun getPendingSteerFlow(agentId: AgentId): Flow<List<AgentCommit.Steerable>> =
        throw UnsupportedOperationException()
    override suspend fun createAskUser(
        agentId: AgentId,
        arguments: RequestUserInputArgs,
        deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry = throw UnsupportedOperationException()
    override suspend fun awaitAskUserAnswer(
        agentId: AgentId,
        askId: AskId,
    ): RequestUserInputResponse = throw UnsupportedOperationException()
    override suspend fun summarizeWorkIntervals(
        agentId: AgentId,
        cacheNonce: Long,
        ranges: List<WorkIntervalRange>,
    ): List<WorkIntervalSummary> = throw UnsupportedOperationException()
    override suspend fun reconfigureAgentExecution(
        agentId: AgentId,
        request: ReconfigureAgentExecutionRequest,
    ): ReconfigureAgentExecutionResult = throw UnsupportedOperationException()
    override suspend fun getAcpConfigOptions(agentId: AgentId): List<AcpConfigOption> =
        throw UnsupportedOperationException()
    override fun getAcpConfigOptionsFlow(agentId: AgentId): Flow<List<AcpConfigOption>> =
        throw UnsupportedOperationException()
    override suspend fun setAcpConfigOption(
        agentId: AgentId,
        configId: String,
        value: String,
    ): List<AcpConfigOption> = throw UnsupportedOperationException()
    override suspend fun renameSession(agentId: AgentId, name: String): Unit =
        throw UnsupportedOperationException()
    override suspend fun runWebSearch(
        agentId: AgentId,
        commands: SearchCommands,
    ): SearchResponse = throw UnsupportedOperationException()
    override suspend fun generateImage(
        agentId: AgentId,
        arguments: ImageGenToolArguments,
    ): GeneratedImagePayload = throw UnsupportedOperationException()
    override suspend fun resume(agentId: AgentId) = throw UnsupportedOperationException()
    override suspend fun requestResume(agentId: AgentId): Boolean = throw UnsupportedOperationException()
    override suspend fun forcedCompact(agentId: AgentId): Int = throw UnsupportedOperationException()
    override suspend fun clearPending(agentId: AgentId): Int = throw UnsupportedOperationException()
    override suspend fun revertHistory(
        agentId: AgentId,
        untilExclusive: Int,
        expectedCacheNonce: Long,
    ) = throw UnsupportedOperationException()
    override suspend fun getRunningTurn(agentId: AgentId): Boolean = throw UnsupportedOperationException()
    override fun getRunningTurnFlow(agentId: AgentId): Flow<Boolean> = throw UnsupportedOperationException()
    override suspend fun cancelRunningTurn(agentId: AgentId) = throw UnsupportedOperationException()
}

internal fun probeCommit(text: String): IndexCommit =
    StableUserMessage(listOf(ContentItem.InputText(text)))

internal class TimelineProbeImpl : StubAgentRuntimeRpc() {
    val nonce = MutableStateFlow(17L)
    val latest = MutableStateFlow(5)
    val entries = MutableStateFlow(
        mapOf(
            0 to listOf(probeCommit("zero")),
            2 to listOf(probeCommit("two")),
            5 to listOf(probeCommit("five")),
        ),
    )
    val active = MutableStateFlow(true)
    val metadataFailure = MutableStateFlow<Throwable?>(null)
    val subscriptions = MutableStateFlow(0)
    val calls = MutableStateFlow(emptyMap<String, Int>())
    var beforeGet: suspend (String) -> Unit = {}
    var beforeReturn: suspend (String) -> Unit = {}

    fun count(method: String): Int = calls.value[method] ?: 0

    private fun called(method: String, agentId: AgentId) {
        assertEquals(AgentId(7), agentId)
        calls.update { it + (method to ((it[method] ?: 0) + 1)) }
    }

    override suspend fun getCacheNonce(agentId: AgentId): Long {
        called("nonce", agentId)
        beforeGet("nonce")
        if (!active.value) throw SessionNotActive()
        return nonce.value
    }

    override suspend fun getLatestIndex(agentId: AgentId): Int {
        called("latest", agentId)
        beforeGet("latest")
        if (!active.value) throw SessionNotActive()
        return latest.value
    }

    override fun getCacheNonceFlow(agentId: AgentId): Flow<Long> {
        assertEquals(AgentId(7), agentId)
        return observe(nonce)
    }

    override fun getLatestIndexFlow(agentId: AgentId): Flow<Int> {
        assertEquals(AgentId(7), agentId)
        return observe(latest)
    }

    private fun <T> observe(source: Flow<T>): Flow<T> = flow {
        subscriptions.update { it + 1 }
        try {
            emitAll(combine(source, active, metadataFailure) { value, active, failure ->
                if (!active) throw SessionNotActive()
                failure?.let { throw it }
                value
            })
        } finally {
            subscriptions.update { it - 1 }
        }
    }

    private suspend fun <T> read(
        method: String,
        agentId: AgentId,
        nonce: Long,
        block: (Map<Int, List<AgentCommit>>) -> T,
    ): T {
        called(method, agentId)
        if (!active.value) throw SessionNotActive()
        if (nonce != this.nonce.value) throw CacheNonceMismatch()
        val result = block(entries.value)
        beforeReturn(method)
        return result
    }

    override suspend fun countCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
    ): Int = read("count", agentId, cacheNonce) { snapshot ->
        if (fromInclusive > toInclusive || types.isEmpty()) return@read 0
        snapshot.entries
            .filter { it.key in fromInclusive..toInclusive }
            .sumOf { (_, commits) -> commits.count { it.commitType in types } }
    }

    override suspend fun getFirstCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> {
        val method = when {
            fromInclusive == toInclusive -> "exact"
            limit == Int.MAX_VALUE -> "values"
            else -> "first"
        }
        return read(method, agentId, cacheNonce) { snapshot ->
            if (fromInclusive > toInclusive || types.isEmpty() || limit <= 0) return@read emptyList()
            snapshot.entries
                .filter { it.key in fromInclusive..toInclusive }
                .sortedBy { it.key }
                .flatMap { (index, commits) ->
                    commits.filter { it.commitType in types }.map { IndexedAgentCommit(index, it) }
                }
                .take(limit)
        }
    }

    override suspend fun getLastCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> = read("last", agentId, cacheNonce) { snapshot ->
        if (fromInclusive > toInclusive || types.isEmpty() || limit <= 0) return@read emptyList()
        snapshot.entries
            .filter { it.key in fromInclusive..toInclusive }
            .sortedBy { it.key }
            .flatMap { (index, commits) ->
                commits.filter { it.commitType in types }.map { IndexedAgentCommit(index, it) }
            }
            .takeLast(limit)
    }

    override suspend fun compareAndSetSettings(
        agentId: AgentId,
        expect: KodexAgentSettings,
        update: KodexAgentSettings,
    ): Boolean = false
}

internal suspend fun withTimelineProbe(
    block: suspend CoroutineScope.(AgentRuntimeRpc, TimelineProbeImpl) -> Unit,
) {
    withTimeout(15.seconds) {
        val backend = TimelineProbeImpl()
        withInMemoryRpc(
            registerServices = { registerService(AgentRuntimeRpc::class) { backend } },
        ) { client ->
            block(RestoringRpcClient(client).withService<AgentRuntimeRpc>(), backend)
        }
    }
}
