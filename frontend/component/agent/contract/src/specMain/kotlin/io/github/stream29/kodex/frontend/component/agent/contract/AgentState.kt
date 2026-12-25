package io.github.stream29.kodex.frontend.component.agent.contract

import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.time.Instant

/** A terminal borrowed from its owning Agent; observing it does not extend its lifetime. */
public interface AgentTerminal {
    public val id: EnvironmentTerminalRef
    public val environmentId: String
    public val environmentName: String
    public val name: String
    public val command: String
    public val cwd: String
    public val shell: String?
    public val createdAt: Instant
    public val hardDeadlineAt: Instant?
    public val lifecycle: StateFlow<TerminalLifecycle>

    /** One ordered stream attempt starting at logical byte [offset]. */
    public fun followOutput(offset: ULong = 0uL): Flow<EnvironmentTerminalOutputFrame>

    /** Requests termination of this terminal if it is still running. */
    public fun kill()
}

/** Auxiliary loading state for an Agent's terminal list; unknown/failed reads are never shown as empty. */
public sealed interface AgentTerminalsLoadState {
    public data object Loading : AgentTerminalsLoadState
    public data object Loaded : AgentTerminalsLoadState
    public data class Failed(public val detail: String) : AgentTerminalsLoadState {
        init {
            require(detail.isNotBlank()) { "A terminal list failure detail must not be blank." }
        }
    }
}

private val DefaultLoadedTerminalsState: StateFlow<AgentTerminalsLoadState> =
    MutableStateFlow<AgentTerminalsLoadState>(AgentTerminalsLoadState.Loaded).asStateFlow()

public interface AgentTerminalRegistry {
    /** Running and retained terminal entries for this Agent, keyed by global reference. */
    public val terminals: StateFlow<Map<EnvironmentTerminalRef, AgentTerminal>>

    public val loadState: StateFlow<AgentTerminalsLoadState>
        get() = DefaultLoadedTerminalsState
}

/**
 * Agent-owned confirmation state for a destructive history revert.
 *
 * Render no confirmation for [None]; [ConfirmRevert] binds its exact request id,
 * exclusive boundary and generation. A callback must not reconstruct those from
 * a newly selected row/Agent.
 */
public sealed interface AgentHistoryActionState {
    public data object None : AgentHistoryActionState

    /**
     * @throws IllegalArgumentException when [requestId] is not positive.
     */
    public data class ConfirmRevert(
        public val requestId: Long,
        public val untilExclusive: Long,
        public val expectedGeneration: Long,
    ) : AgentHistoryActionState {
        init {
            require(requestId > 0) { "An Agent history request id must be positive." }
        }
    }
}

/**
 * UI-facing lifetime of one materialized Agent ViewModel.
 *
 * [Open] permits commands subject to backend admission; [Closed] is not runnable.
 * Binding replacement publishes a different owner; a renderer must not retarget old callbacks.
 */
public sealed interface AgentLifecycleState {
    public data object Open : AgentLifecycleState
    public data object Closed : AgentLifecycleState
}
