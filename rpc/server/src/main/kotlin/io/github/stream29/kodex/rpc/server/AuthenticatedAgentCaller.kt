package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlinx.coroutines.withContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Supplies the caller from a verified server principal, never from a serialized request. */
public suspend fun <T> withAuthenticatedAgentCaller(agentId: AgentId, invocationId: String, block: suspend () -> T): T =
    withContext(AuthenticatedAgentCaller(agentId, invocationId)) { block() }

internal class AuthenticatedAgentCaller(val agentId: AgentId, val invocationId: String) :
    AbstractCoroutineContextElement(Key) {
    companion object Key : CoroutineContext.Key<AuthenticatedAgentCaller>
}
