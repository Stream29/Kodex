package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** Binds the existing history cache to HTTP committed storage, never to active preview. */
public expect suspend fun CoroutineScope.httpCachedAgentStorage(
    agentId: AgentId, runtime: AgentBusiness,
): ObservableKodexAgentStorage

/** One cache for an open page, using metadata published by its own observation coordinator.
 * [readEpoch] is a local identity, null while reads are unavailable. Results from an old identity
 * cannot enter the cache, even when the server cache nonce remains equal. */
public expect fun CoroutineScope.httpCachedAgentStorage(
    agentId: AgentId, runtime: AgentBusiness, nonce: StateFlow<Long>, latestIndex: StateFlow<Int>,
    readEpoch: () -> Any?,
): ObservableKodexAgentStorage

/** Uses the page's atomic Head; history reads remain fenced to its revert clock. */
public expect fun CoroutineScope.httpCachedAgentStorage(
    agentId: AgentId, client: BusinessHttpClient, head: StateFlow<TimelineHead>, readEpoch: () -> Any?,
): ObservableKodexAgentStorage
