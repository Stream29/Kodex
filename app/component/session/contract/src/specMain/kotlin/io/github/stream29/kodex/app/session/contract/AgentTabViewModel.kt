package io.github.stream29.kodex.app.session.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.app.agent.contract.AgentViewModel
import io.github.stream29.kodex.app.agent.contract.defaultAgentEnvironmentIdState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlin.time.Instant

/** Exact local page for one Agent in the selected Backend, stable across binding recovery. */
public interface AgentTabViewModel : AutoCloseable {
    public val agentId: AgentId
    public val name: StateFlow<String>
    public val agent: StateFlow<AgentViewModel?>
    public val lifecycle: StateFlow<PersistedSessionLifecycleState>
    /** Persisted root Session lifecycle (`Active | Scheduled | Archived(at)`), or null for subagents and before first metadata load. */
    public val sessionLifecycle: StateFlow<SessionLifecycle?> get() = noSessionLifecycle
    /** Persisted subagent completion (`null` for root Sessions and Open subagents), independent of local binding and runtime turn. */
    public val completionStatus: StateFlow<AgentCompletionOutcome?> get() = noCompletion
    /** Whether this Agent's current frontier holds an unresolved error, independent of completion/archive. */
    public val hasError: StateFlow<Boolean> get() = noError
    /** Live display name of the immediate parent, where applicable. */
    public val parentNameFlow: StateFlow<String?> get() = noParentName
    public suspend fun readCreatedAt(): Instant? = null
    public suspend fun readUpdatedAt(): Instant? = null
    /** Starts a new open attempt for a retryable failure; otherwise does nothing. */
    public fun retry(): Unit = Unit

    /** Marks whether this tab is currently foreground-active for background metadata throttling. */
    public fun setActive(active: Boolean): Unit = Unit

    /** Daemon binding of this tab's root Session, or empty until loaded. */
    public val environmentId: StateFlow<String>
        get() = defaultAgentEnvironmentIdState()

    /** Borrows this already-open page's current binding; never opens or renews another page. */
    public fun observeCompletionAnchor(childAgentId: AgentId): Flow<Boolean> = flowOf(false)

    /** Uses only [source]'s binding and rechecks [isCurrent] before publishing an exact scroll. */
    public suspend fun locateChildEvent(
        source: AgentViewModel, childAgentId: AgentId, anchor: AgentParentAnchor, isCurrent: () -> Boolean,
    ): Unit = Unit
}

private val noSessionLifecycle: StateFlow<SessionLifecycle?> = MutableStateFlow(null)
private val noCompletion: StateFlow<AgentCompletionOutcome?> = MutableStateFlow(null)
private val noError: StateFlow<Boolean> = MutableStateFlow(false)
private val noParentName: StateFlow<String?> = MutableStateFlow(null)
