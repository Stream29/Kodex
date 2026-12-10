@file:Suppress("DEPRECATION")

package io.github.stream29.kodex.rpc.client

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.TokenCountDiagnostics
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrAfter
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getLlmRequestMetaAtOrNull
import io.github.stream29.kodex.openai.TokenUsage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

val tokenCountTimelineRpcTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("sparse traversal reads only the last matching history entry without gap probes") {
        withTimeout(15.seconds) {
            val backend = TokenCountTestService(
                listOf(0, 5, 10_000, 50_000).associateWith {
                    LlmRequestMeta.Usage(it.toLong())
                },
            )
            val ownerJob = Job(coroutineContext[Job])
            try {
                val view = CoroutineScope(coroutineContext + ownerJob).rpcCachedAgentStorage(AgentId(7), backend)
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

    test("frontend exact cache preserves the original token snapshots") {
        withTimeout(15.seconds) {
            val backend = TokenCountTestService()
            val agentId = AgentId(7)
            val types = AgentCommitType.LlmRequestMetaTypes
            val nonce = backend.getCacheNonce(agentId)
            assertEquals(5, backend.getLatestIndex(agentId))
            assertEquals(emptyList(), backend.getFirstCommitsIn(agentId, nonce, 4, 4, types))
            assertEquals(3, backend.countCommitsIn(agentId, nonce, 0, 5, types))
            assertEquals(
                backend.entries.map { IndexedAgentCommit(it.key, it.value) },
                backend.getFirstCommitsIn(agentId, nonce, 0, 5, types),
            )

            val ownerJob = Job(coroutineContext[Job])
            try {
                val view = CoroutineScope(coroutineContext + ownerJob).rpcCachedAgentStorage(agentId, backend)
                assertEquals(emptyList(), view.getCommitExact(4, types))
                val before = backend.exactReads
                for ((index, snapshot) in backend.entries) {
                    assertEquals(snapshot, view.getCommitExact(index, types).single().commit)
                    assertEquals(snapshot, view.getCommitExact(index, types).single().commit)
                }
                assertEquals(before + backend.entries.size, backend.exactReads)
                assertEquals(backend.entries.getValue(2), view.getLlmRequestMetaAtOrNull(4))
                assertEquals(2, view.getCommitAtOrBefore(4, types)?.index)
                assertEquals(5, view.getCommitAtOrAfter(4, types)?.index)
                assertEquals(nonce, view.cacheNonce.value)
                assertEquals(5, view.latestIndex())
            } finally {
                ownerJob.cancelAndJoin()
            }
            assertEquals(
                listOf(IndexedAgentCommit(5, backend.entries.getValue(5))),
                backend.getFirstCommitsIn(agentId, nonce, 5, 5, types),
            )
        }
    }
}

private class TokenCountTestService(
    val entries: Map<Int, LlmRequestMeta> = mapOf(
        0 to LlmRequestMeta.Usage(0),
        2 to LlmRequestMeta.Response(0, elapsedNanoseconds = 1_000_000L, outputTokens = 0, usage = TokenUsage(0, 0, 0)),
        5 to LlmRequestMeta.Response(
            totalTokens = 120,
            elapsedNanoseconds = 200_000_000L,
            outputTokens = 20,
            usage = TokenUsage(100, 20, 120),
            diagnostics = TokenCountDiagnostics(requestId = "request", turnStateReceived = true),
        ),
    ),
) : AgentHistoryFixture {
    var exactReads = 0
    var lastQueries = 0
    var countQueries = 0
    var valueQueries = 0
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
}
