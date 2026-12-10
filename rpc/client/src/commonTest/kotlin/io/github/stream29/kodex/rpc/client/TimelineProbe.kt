package io.github.stream29.kodex.rpc.client

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

internal interface AgentHistoryFixture {
    suspend fun getCacheNonce(agentId: AgentId): Long
    fun getCacheNonceFlow(agentId: AgentId): Flow<Long>
    suspend fun getLatestIndex(agentId: AgentId): Int
    fun getLatestIndexFlow(agentId: AgentId): Flow<Int>

    suspend fun countCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
    ): Int

    suspend fun getFirstCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
        limit: Int = Int.MAX_VALUE,
    ): List<IndexedAgentCommit>

    suspend fun getLastCommitsIn(
        agentId: AgentId,
        cacheNonce: Long,
        fromInclusive: Int,
        toInclusive: Int,
        types: Set<AgentCommitType>,
        limit: Int,
    ): List<IndexedAgentCommit>
}

internal suspend fun CoroutineScope.rpcCachedAgentStorage(
    agentId: AgentId,
    fixture: AgentHistoryFixture,
    valueCacheSize: Int = 1_024,
    timeSource: TimeSource = TimeSource.Monotonic,
): ObservableKodexAgentStorage = cachedAgentStorage(
    agentId,
    AgentHistoryReads(
        getCacheNonce = { fixture.getCacheNonce(agentId) },
        getCacheNonceFlow = { fixture.getCacheNonceFlow(agentId) },
        getLatestIndex = { fixture.getLatestIndex(agentId) },
        getLatestIndexFlow = { fixture.getLatestIndexFlow(agentId) },
        countCommitsIn = { nonce, from, to, types -> fixture.countCommitsIn(agentId, nonce, from, to, types) },
        getFirstCommitsIn = { nonce, from, to, types, limit ->
            fixture.getFirstCommitsIn(agentId, nonce, from, to, types, limit)
        },
        getLastCommitsIn = { nonce, from, to, types, limit ->
            fixture.getLastCommitsIn(agentId, nonce, from, to, types, limit)
        },
    ),
    valueCacheSize,
    timeSource,
)

internal fun probeCommit(text: String): IndexCommit =
    StableUserMessage(listOf(ContentItem.InputText(text)))

internal class TimelineProbeImpl : AgentHistoryFixture {
    val nonce = MutableStateFlow(17L)
    val latest = MutableStateFlow(5)
    val entries = MutableStateFlow(
        mapOf(
            0 to listOf(probeCommit("zero")),
            2 to listOf(probeCommit("two")),
            5 to listOf(probeCommit("five")),
        ),
    )
    val exists = MutableStateFlow(true)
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
        if (!exists.value) throw AgentNotFound()
        return nonce.value
    }

    override suspend fun getLatestIndex(agentId: AgentId): Int {
        called("latest", agentId)
        beforeGet("latest")
        if (!exists.value) throw AgentNotFound()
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
            emitAll(combine(source, exists, metadataFailure) { value, exists, failure ->
                if (!exists) throw AgentNotFound()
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
        if (!exists.value) throw AgentNotFound()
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
            if (limit <= 0) return@read emptyList()
            snapshot.matchingGroups(fromInclusive..toInclusive, types).take(limit).flatten()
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
        if (limit <= 0) return@read emptyList()
        snapshot.matchingGroups(fromInclusive..toInclusive, types).takeLast(limit).flatten()
    }

    private fun Map<Int, List<AgentCommit>>.matchingGroups(
        range: IntRange,
        types: Set<AgentCommitType>,
    ): List<List<IndexedAgentCommit>> =
        this.entries.filter { it.key in range }.sortedBy { it.key }.mapNotNull { (index, commits) ->
            commits.mapIndexedNotNull { ordinal, commit ->
                if (commit.commitType in types) IndexedAgentCommit(index, commit, ordinal = ordinal) else null
            }.takeIf { it.isNotEmpty() }
        }
}

internal suspend fun withTimelineProbe(
    block: suspend CoroutineScope.(TimelineProbeImpl) -> Unit,
) {
    withTimeout(15.seconds) { block(TimelineProbeImpl()) }
}
