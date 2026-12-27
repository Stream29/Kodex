package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.identity.AgentAction
import io.github.stream29.kodex.identity.UserContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Reviews one target against the authenticated original caller, never a client-supplied role. */
public fun interface AgentAccessReviewer {
    /** A failed fact lookup propagates as a storage failure, not as a missing target. */
    public suspend fun review(agentId: AgentId, action: AgentAction): AgentAccessDecision
}

/** A point-in-time decision, not permission to commit or enqueue later. */
public sealed interface AgentAccessDecision {
    public data class Allowed(public val caller: UserContext, public val owner: UserContext) : AgentAccessDecision

    /** Internal only: callers must not distinguish inaccessible targets from missing ones. */
    public enum class Denied : AgentAccessDecision { MissingTarget, CallerChanged, OutsideScope }
}

/** The transaction refused a timeline write before applying any effects. */
public class AgentWriteDenied : NoSuchElementException("Agent not found.")

/** The optional source of inherited root settings must still be accessible at allocation. */
public class AgentDerivationSource(public val agentId: AgentId) : AbstractCoroutineContextElement(Key) {
    public companion object Key : CoroutineContext.Key<AgentDerivationSource>
}

/** Revalidates the request credential and host after a wait, outside storage locks. */
public class AgentCallerVerifier(public val verify: suspend () -> Unit) : AbstractCoroutineContextElement(Key) {
    public companion object Key : CoroutineContext.Key<AgentCallerVerifier>
}
