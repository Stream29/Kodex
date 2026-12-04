package io.github.stream29.kodex.rpc.client.http

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.ObservableKodexAgentStorage
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import kotlinx.coroutines.CoroutineScope

/** Binds the existing history cache to HTTP committed storage, never to active preview. */
public expect suspend fun CoroutineScope.httpCachedAgentStorage(
    agentId: AgentId, runtime: AgentBusiness,
): ObservableKodexAgentStorage
