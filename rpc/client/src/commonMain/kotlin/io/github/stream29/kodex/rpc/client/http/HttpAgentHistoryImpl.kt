package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessCallFailure
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.rpc.client.AgentHistoryReads
import io.github.stream29.kodex.rpc.client.cachedAgentStorage
import io.github.stream29.kodex.utils.rpcexception.AgentNotFound
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

public actual fun CoroutineScope.httpCachedAgentStorage(
    agentId: AgentId, client: BusinessHttpClient, head: StateFlow<TimelineHead>, readEpoch: () -> Any?,
): ObservableKodexAgentStorage {
    val agent = httpAgentBusiness(client)
    return cachedAgentStorage(
        agentId,
        AgentHistoryReads(
            { head.value.revertClock.value },
            { head.map { it.revertClock.value } },
            { head.value.headIndex },
            { head.map { it.headIndex } },
            { n, from, to, types -> pageRead { agent.countCommitsIn(agentId, n, from, to, types) } },
            { n, from, to, types, limit -> pageRead { agent.getFirstCommitsIn(agentId, n, from, to, types, limit) } },
            { n, from, to, types, limit -> pageRead { agent.getLastCommitsIn(agentId, n, from, to, types, limit) } },
            { n, ranges -> pageRead { agent.summarizeWorkIntervals(agentId, n, ranges) } },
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

/** Translate only authoritative read failures and retain the HTTP diagnostics as the cause. */
internal fun BusinessCallException.asHistoryFailure(): Throwable =
    when ((failure as? BusinessCallFailure.Reported)?.error?.code) {
        BusinessErrorCode.AGENT_NOT_FOUND -> AgentNotFound(this)
        BusinessErrorCode.CACHE_NONCE_MISMATCH, BusinessErrorCode.REVERT_CLOCK_MISMATCH -> CacheNonceMismatch(this)
        else -> this
    }
