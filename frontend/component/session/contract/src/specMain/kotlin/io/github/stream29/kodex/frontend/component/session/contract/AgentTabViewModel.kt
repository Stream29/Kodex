package io.github.stream29.kodex.frontend.component.session.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.ChildKind
import io.github.stream29.kodex.frontend.component.agent.contract.AgentViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOf
import kotlin.time.Instant

/**
 * One stable local handle per Agent across activation and binding recovery.
 * Renderers borrow [agent] and never close it. Cached settings and names may outlive a binding;
 * commands must recheck the captured handle, its role and the current ready binding.
 * Cancellation stops waiting without undoing or replaying accepted backend work.
 */
public interface AgentTabViewModel : AutoCloseable {
    public val agentId: AgentId
    /** Null until a binding is ready and while it is being replaced. */
    public val agent: StateFlow<AgentViewModel?>
    public val lifecycle: StateFlow<PersistedSessionLifecycleState>
    public suspend fun readCreatedAt(): Instant? = null
    public suspend fun readUpdatedAt(): Instant? = null
    /** Starts a new open attempt for a retryable failure; otherwise does nothing. */
    public fun retry(): Unit = Unit

    /** Once activated, a background tab keeps its live binding and receives turn errors. */
    public val activated: Boolean
    public fun activate(): Unit

    /** Idempotently withdraws the local binding without stopping backend work or closing shared transport. */
    override fun close(): Unit

    /** Closes this handle and waits for its local resources to be released. */
    public suspend fun shutdown(): Unit

    /** Borrows this already-open page's current binding; never opens or renews another page. */
    public fun observeCompletionAnchor(childAgentId: AgentId): Flow<Boolean> = flowOf(false)

    /**
     * Uses only [source]'s binding and rechecks [isCurrent] before publishing an exact scroll.
     *
     * @throws kotlinx.coroutines.CancellationException if a locating implementation checks and
     * observes caller cancellation before requesting the scroll; the default no-op implementation
     * is not required to throw.
     */
    public suspend fun locateChildEvent(
        source: AgentViewModel, childAgentId: AgentId, anchor: ChildKind, isCurrent: () -> Boolean,
    ): Unit = Unit
}
