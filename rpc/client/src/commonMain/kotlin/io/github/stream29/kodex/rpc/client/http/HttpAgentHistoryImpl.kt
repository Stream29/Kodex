package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.client.AgentHistoryReads
import io.github.stream29.kodex.rpc.client.cachedAgentStorage
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusinessRoutes as A
import io.github.stream29.kodex.rpc.contract.http.BusinessParameters
import io.github.stream29.kodex.rpc.contract.http.BusinessRequests
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

public actual suspend fun CoroutineScope.httpCachedAgentStorage(
    agentId: AgentId, runtime: AgentBusiness,
): ObservableKodexAgentStorage = cachedAgentStorage(
    agentId,
    AgentHistoryReads(
        { historyRead { runtime.getCacheNonce(agentId) } },
        { runtime.getCacheNonceFlow(agentId).catch { throw it.asHistoryFailure() } },
        { historyRead { runtime.getLatestIndex(agentId) } },
        { runtime.getLatestIndexFlow(agentId).catch { throw it.asHistoryFailure() } },
        { nonce, from, to, types -> historyRead { runtime.countCommitsIn(agentId, nonce, from, to, types) } },
        { nonce, from, to, types, limit -> historyRead { runtime.getFirstCommitsIn(agentId, nonce, from, to, types, limit) } },
        { nonce, from, to, types, limit -> historyRead { runtime.getLastCommitsIn(agentId, nonce, from, to, types, limit) } },
        { nonce, ranges -> historyRead { runtime.summarizeWorkIntervals(agentId, nonce, ranges) } },
    ),
)

public actual fun CoroutineScope.httpCachedAgentStorage(
    agentId: AgentId, runtime: AgentBusiness, nonce: StateFlow<Long>, latestIndex: StateFlow<Int>,
    readEpoch: () -> Any?,
): ObservableKodexAgentStorage = cachedAgentStorage(
    agentId,
    AgentHistoryReads(
        { error("Page supplies its own cache nonce") },
        { error("Page supplies its own cache nonce") },
        { error("Page supplies its own history tail") },
        { error("Page supplies its own history tail") },
        { n, from, to, types -> pageRead { runtime.countCommitsIn(agentId, n, from, to, types) } },
        { n, from, to, types, limit -> pageRead { runtime.getFirstCommitsIn(agentId, n, from, to, types, limit) } },
        { n, from, to, types, limit -> pageRead { runtime.getLastCommitsIn(agentId, n, from, to, types, limit) } },
        { n, ranges -> pageRead { runtime.summarizeWorkIntervals(agentId, n, ranges) } },
    ),
    nonce, latestIndex, readEpoch = readEpoch,
)

public actual fun CoroutineScope.httpCachedAgentStorage(
    agentId: AgentId, client: BusinessHttpClient, head: StateFlow<TimelineHead>, readEpoch: () -> Any?,
): ObservableKodexAgentStorage {
    val agent = BusinessParameters.Agent(agentId)
    return cachedAgentStorage(
        agentId,
        AgentHistoryReads(
            { head.value.revertClock.value },
            { head.map { it.revertClock.value } },
            { head.value.headIndex },
            { head.map { it.headIndex } },
            { n, from, to, types -> pageRead { client.unary(A.countCommitsIn, agent, BusinessRequests.HistoryCount(n, from, to, types)) } },
            { n, from, to, types, limit ->
                pageRead { client.unary(A.getFirstCommitsIn, agent, BusinessRequests.HistoryPage(n, from, to, types, limit)) }
            },
            { n, from, to, types, limit ->
                pageRead { client.unary(A.getLastCommitsIn, agent, BusinessRequests.HistoryPage(n, from, to, types, limit)) }
            },
            { n, ranges -> pageRead { client.unary(A.summarizeWorkIntervals, agent, BusinessRequests.WorkIntervals(n, ranges)) } },
        ),
        head.project { it.revertClock.value }, head.project { it.headIndex },
        readEpoch = readEpoch, atomicHead = { head.value },
    )
}

@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
private fun <T, R> StateFlow<T>.project(transform: (T) -> R): StateFlow<R> = object : StateFlow<R> {
    override val value: R get() = transform(this@project.value)
    override val replayCache: List<R> get() = listOf(value)
    override suspend fun collect(collector: FlowCollector<R>): Nothing {
        this@project.map(transform).distinctUntilChanged().collect(collector)
        error("StateFlow completed")
    }
}

private inline fun <T> pageRead(read: () -> T): T = try {
    read()
} catch (failure: BusinessCallException) {
    throw failure.asHistoryFailure()
}

private suspend inline fun <T> historyRead(read: () -> T): T = try {
    read()
} catch (failure: BusinessCallException) {
    throw failure.asHistoryFailure()
}

/**
 * Keep the existing cache invalidation types. The legacy RemoteException classes cannot take a
 * cause; preserve the original call failure as suppressed instead of replacing its diagnostics.
 * Command errors retain BusinessCallFailure (including the precise effect).
 */
internal fun Throwable.asHistoryFailure(): Throwable {
    val failure = this as? BusinessCallException ?: return this
    val translated = when ((failure.failure as? BusinessCallFailure.Reported)?.error?.code) {
        BusinessErrorCode.AGENT_NOT_FOUND -> AgentNotFound()
        BusinessErrorCode.CACHE_NONCE_MISMATCH, BusinessErrorCode.REVERT_CLOCK_MISMATCH -> CacheNonceMismatch()
        else -> this
    }
    return translated.also { if (it !== this) it.addSuppressed(failure) }
}
