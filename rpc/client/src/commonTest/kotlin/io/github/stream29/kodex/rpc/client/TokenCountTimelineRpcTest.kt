@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.rpc.client

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TokenCountDiagnostics
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrAfter
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.rpc.contract.AgentRuntimeRpc
import io.github.stream29.kodex.rpc.inmemory.withInMemoryRpc
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlinx.rpc.withService
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

val tokenCountTimelineRpcTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("sparse traversal crosses generated RPC without gap probes or extra values") {
        withTimeout(15.seconds) {
            val backend = TokenCountTestService(
                listOf(0, 5, 10_000, 50_000).associateWith {
                    LlmRequestMeta.Legacy(it.toLong())
                },
            )
            withInMemoryRpc(
                registerServices = { registerService(AgentRuntimeRpc::class) { backend } },
            ) { client ->
                val rpc = RestoringRpcClient(client).withService<AgentRuntimeRpc>()
                val ownerJob = Job(coroutineContext[Job])
                try {
                    val view = CoroutineScope(coroutineContext + ownerJob).rpcCachedAgentStorage(AgentId(7), rpc)
                    val last = view.getLastCommitsIn(0..49_999, AgentCommitType.LlmRequestMetaTypes, limit = 1).single()
                    assertEquals(10_000, last.index)
                    assertEquals(1, backend.lastQueries)
                    assertEquals(0, backend.countQueries)
                    assertEquals(0, backend.valueQueries)
                } finally {
                    ownerJob.cancelAndJoin()
                }
            }
        }
    }

    test("original token snapshots cross the generated service and frontend exact cache") {
        withTimeout(15.seconds) {
            val backend = TokenCountTestService()
            withInMemoryRpc(
                registerServices = { registerService(AgentRuntimeRpc::class) { backend } },
            ) { client ->
                val rpc = RestoringRpcClient(client).withService<AgentRuntimeRpc>()
                val nonce = rpc.getCacheNonce(AgentId(7))
                assertEquals(5, rpc.getLatestIndex(AgentId(7)))
                assertEquals(emptyList(), rpc.getFirstCommitsIn(AgentId(7), nonce, 4, 4, AgentCommitType.LlmRequestMetaTypes))
                assertEquals(3, rpc.countCommitsIn(AgentId(7), nonce, 0, 5, AgentCommitType.LlmRequestMetaTypes))
                assertEquals(
                    backend.entries.map { IndexedAgentCommit(it.key, it.value) },
                    rpc.getFirstCommitsIn(AgentId(7), nonce, 0, 5, AgentCommitType.LlmRequestMetaTypes),
                )

                val ownerJob = Job(coroutineContext[Job])
                try {
                    val view = CoroutineScope(coroutineContext + ownerJob).rpcCachedAgentStorage(AgentId(7), rpc)
                    assertEquals(null, view.getCommitExact(4, AgentCommitType.LlmRequestMetaTypes)?.commit)
                    val before = backend.exactReads
                    for ((index, snapshot) in backend.entries) {
                        assertEquals(snapshot, view.getCommitExact(index, AgentCommitType.LlmRequestMetaTypes)?.commit)
                        assertEquals(snapshot, view.getCommitExact(index, AgentCommitType.LlmRequestMetaTypes)?.commit)
                    }
                    assertEquals(before + backend.entries.size, backend.exactReads)
                    assertEquals<AgentCommit?>(backend.entries.getValue(2), view.getLlmRequestMetaAtOrNull(4))
                    assertEquals(2, view.getCommitAtOrBefore(4, AgentCommitType.LlmRequestMetaTypes)?.index)
                    assertEquals(5, view.getCommitAtOrAfter(4, AgentCommitType.LlmRequestMetaTypes)?.index)
                    assertEquals(nonce, view.cacheNonce.value)
                    assertEquals(5, view.latestIndex())
                } finally {
                    ownerJob.cancelAndJoin()
                }
                assertEquals(
                    listOf(IndexedAgentCommit(5, backend.entries.getValue(5))),
                    rpc.getFirstCommitsIn(AgentId(7), nonce, 5, 5, AgentCommitType.LlmRequestMetaTypes),
                )
            }
        }
    }
}

private class TokenCountTestService(
    val entries: Map<Int, LlmRequestMeta> = mapOf(
        0 to LlmRequestMeta.Legacy(0),
        2 to LlmRequestMeta.Response(0, elapsedNanoseconds = 1_000_000L, outputTokens = 0, usage = TokenUsage(0, 0, 0)),
        5 to LlmRequestMeta.Response(
            totalTokens = 120,
            elapsedNanoseconds = 200_000_000L,
            outputTokens = 20,
            usage = TokenUsage(100, 20, 120),
            diagnostics = TokenCountDiagnostics(requestId = "request", turnStateReceived = true),
        ),
    ),
) : StubAgentRuntimeRpc() {
    var exactReads = 0
    var lastQueries = 0
    var countQueries = 0
    var valueQueries = 0
    var returnedValues = 0
    private val nonce = MutableStateFlow(17L)
    private val latest = MutableStateFlow(entries.keys.maxOrNull() ?: -1)

    override suspend fun getCacheNonce(agentId: AgentId): Long = nonce.value
    override fun getCacheNonceFlow(agentId: AgentId): Flow<Long> = nonce
    override suspend fun getLatestIndex(agentId: AgentId): Int = latest.value
    override fun getLatestIndexFlow(agentId: AgentId): Flow<Int> = latest

    override suspend fun countCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
    ): Int {
        countQueries++
        return entries.count { (index, commit) -> index in fromInclusive..toInclusive && commit.commitType in types }
    }

    override suspend fun getFirstCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> {
        if (fromInclusive == toInclusive) {
            exactReads++
        } else if (limit == Int.MAX_VALUE) {
            valueQueries++
        }
        return entries
            .filter { (index, commit) -> index in fromInclusive..toInclusive && commit.commitType in types }
            .map { IndexedAgentCommit(it.key, it.value) }
            .take(limit)
            .also { if (fromInclusive != toInclusive && limit == Int.MAX_VALUE) returnedValues += it.size }
    }

    override suspend fun getLastCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit> {
        lastQueries++
        return entries
            .filter { (index, commit) -> index in fromInclusive..toInclusive && commit.commitType in types }
            .map { IndexedAgentCommit(it.key, it.value) }
            .takeLast(limit)
    }

    override suspend fun compareAndSetSettings(
        agentId: AgentId,
        expect: KodexAgentSettings,
        update: KodexAgentSettings,
    ): Boolean = false
}
