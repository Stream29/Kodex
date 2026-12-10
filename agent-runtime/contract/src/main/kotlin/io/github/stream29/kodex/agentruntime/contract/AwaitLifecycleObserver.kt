package io.github.stream29.kodex.agentruntime.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import kotlinx.coroutines.flow.Flow
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Host views of opaque environment terminals and other stored Agents, without opening the targets. */
public interface AwaitLifecycleObserver {
    public suspend fun terminal(id: EnvironmentTerminalRef): Terminal?
    public suspend fun agent(id: AgentId): Agent?

    /** The first value is read after observation is established; null means the target is missing. */
    public fun observeTerminal(id: EnvironmentTerminalRef): Flow<Terminal?>
    public fun observeAgent(id: AgentId): Flow<Agent?>

    public data class Terminal(
        public val state: TerminalState,
        public val exitCode: Int? = null,
    )

    public enum class TerminalState { Running, Exited, Disconnected }

    public data class Agent(
        public val running: Boolean,
        public val revertClock: RevertClock,
        /** Latest durable turn; stop events must be keyed on this clock, not on revertClock. */
        public val turnClock: TurnClock,
    ) {
        /** A supplied previous nonce requires the target to stop on a newer history. */
        public fun hasStopped(expectedCacheNonce: Long?): Boolean =
            !running && (expectedCacheNonce == null || revertClock.value > expectedCacheNonce)
    }
}

/** Supplies the lifecycle views through the repository-owned session scope. */
public class AwaitLifecycleObserverContext(public val observer: AwaitLifecycleObserver) :
    AbstractCoroutineContextElement(Key) {
    public companion object Key : CoroutineContext.Key<AwaitLifecycleObserverContext>
}
