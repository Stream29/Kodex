package io.github.stream29.kodex.auth

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.utils.rpcexception.AgentNotActive
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.withContext

/** Supplies the caller from a verified server principal, never from a serialized request. */
public suspend fun <T> withAuthenticatedAgentCaller(agentId: AgentId, invocationId: String, block: suspend () -> T): T =
    withContext(AuthenticatedAgentCaller(agentId, invocationId)) { block() }

public class AuthenticatedAgentCaller internal constructor(public val agentId: AgentId, public val invocationId: String) :
    AbstractCoroutineContextElement(Key) {
    public companion object Key : CoroutineContext.Key<AuthenticatedAgentCaller>
}

/** Checks a process invocation against the authority that issued it, not an Agent history ID. */
public fun interface AgentInvocationVerifier {
    public suspend fun isLive(agentId: AgentId, invocationId: String): Boolean
}

public suspend fun AgentInvocationVerifier.requireLive(agentId: AgentId, expected: String?) {
    if (expected != null && !isLive(agentId, expected)) throw AgentNotActive()
}
