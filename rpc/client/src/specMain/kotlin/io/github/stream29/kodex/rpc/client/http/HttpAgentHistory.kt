package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow

/** The page's atomic [head] fences reads to its revert clock. [readEpoch] is null while reads
 * are unavailable. An old epoch cannot populate this cache even when the revert clock is unchanged. */
public expect fun CoroutineScope.httpCachedAgentStorage(
    agentId: AgentId, client: BusinessHttpClient, head: StateFlow<TimelineHead>, readEpoch: () -> Any?,
): ObservableKodexAgentStorage
