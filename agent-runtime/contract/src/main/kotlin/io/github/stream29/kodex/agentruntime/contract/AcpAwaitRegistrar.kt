package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Host port for a level-triggered await on an external ACP turn. */
public interface AcpAwaitRegistrar {
    public suspend fun state(sessionId: Int): State

    /** Returns true if [turnId] is no longer running, including a stop racing registration. */
    public suspend fun registerOrCheckReady(sessionId: Int, turnId: String, agentId: AgentId): Boolean

    public sealed interface State {
        public data object Missing : State
        public data object Stopped : State
        public data class Running(public val turnId: String) : State
    }
}

/** Carries the optional host port through repository-owned session scopes. */
public class AcpAwaitRegistrarContext(public val registrar: AcpAwaitRegistrar) :
    AbstractCoroutineContextElement(Key) {
    public companion object Key : CoroutineContext.Key<AcpAwaitRegistrarContext>
}
