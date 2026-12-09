package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.client.AgentHistoryReads
import io.github.stream29.kodex.rpc.client.cachedAgentStorage
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch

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

private inline fun <T> pageRead(read: () -> T): T = try {
    read()
} catch (failure: BusinessCallException) {
    if ((failure.failure as? BusinessCallFailure.Reported)?.error?.code == BusinessErrorCode.CACHE_NONCE_MISMATCH) {
        throw CacheNonceMismatch()
    }
    throw failure
}

private suspend inline fun <T> historyRead(read: () -> T): T = try {
    read()
} catch (failure: BusinessCallException) {
    throw failure.asHistoryFailure()
}

/** Compatibility with the existing cache's *read-only* invalidation and window recovery.
 * Command errors retain BusinessCallFailure (including the precise effect). */
private fun Throwable.asHistoryFailure(): Throwable =
    when (((this as? BusinessCallException)?.failure as? BusinessCallFailure.Reported)?.error?.code) {
        BusinessErrorCode.AGENT_NOT_FOUND -> AgentNotFound()
        BusinessErrorCode.AGENT_NOT_ACTIVE -> AgentNotActive()
        BusinessErrorCode.CACHE_NONCE_MISMATCH -> CacheNonceMismatch()
        else -> this
    }
