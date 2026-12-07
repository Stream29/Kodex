package io.github.stream29.kodex.app.agent.contract

import io.github.stream29.kodex.tool.unifiedexec.ExecCommandArguments
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Observable process handle safe for frontend presentation and cancellation.
 *
 * Borrowed from the exact Agent registry; unmounting a row/hover/menu does not close it.
 * Render [arguments] without consuming process output. [completed] hides an ongoing row
 * and dismisses its menu, but does not remove the raw registry entry.
 */
public interface AgentShellSession : AutoCloseable {
    public val sessionId: Int
    public val arguments: ExecCommandArguments
    public val exitCode: StateFlow<Int?>
    public val completed: StateFlow<Boolean>

    /** Non-destructively reads this registration, in the caller's scope, without keeping it alive. */
    public suspend fun readOutput(offset: ULong, limit: UInt): StdoutSlice

    /** Explicitly closes this captured process, never a newly selected Agent's process. */
    override fun close(): Unit
}

/** Auxiliary loading state for an Agent's terminal list; unknown/failed reads are never shown as empty. */
public sealed interface AgentShellSessionsLoadState {
    public data object Loading : AgentShellSessionsLoadState
    public data object Ready : AgentShellSessionsLoadState
    public data class Failed(public val detail: String) : AgentShellSessionsLoadState {
        init {
            require(detail.isNotBlank()) { "A shell sessions failure detail must not be blank." }
        }
    }
}

private val DefaultReadyShellSessionsLoadState: StateFlow<AgentShellSessionsLoadState> =
    MutableStateFlow<AgentShellSessionsLoadState>(AgentShellSessionsLoadState.Ready).asStateFlow()

/**
 * Stable handle exposing only the process sessions owned by one Agent.
 *
 * The underlying shell client and its execution methods remain private.
 * History and both sidebars borrow this same handle; each renderer may keep its own
 * focus/scroll/hover state, not another process registry. Ongoing lists filter completed
 * entries and sort by [AgentShellSession.sessionId].
 */
public interface AgentShellSessionRegistry {
    /**
     * Raw active-session registry, including completed sessions retained by the
     * execution layer for final output reads.
     */
    public val activeSessions: StateFlow<Map<Int, AgentShellSession>>

    /** Auxiliary loading state for [activeSessions]; defaults to [AgentShellSessionsLoadState.Ready]. */
    public val loadState: StateFlow<AgentShellSessionsLoadState>
        get() = DefaultReadyShellSessionsLoadState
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
        public val untilExclusive: Int,
        public val expectedGeneration: Long,
    ) : AgentHistoryActionState {
        init {
            require(requestId > 0) { "An Agent history request id must be positive." }
        }
    }
}

/**
 * Synchronization status for an Agent's background workspace observation (`A35` / `G39`).
 *
 * When [Unsynced], the last confirmed workspace snapshot is retained for viewing only and must not
 * be treated as a fresh baseline for workspace edits until synchronization is re-confirmed.
 */
public sealed interface AgentWorkspaceSyncState {
    /** Workspace observation and change notifications are healthy and up to date. */
    public data object Synced : AgentWorkspaceSyncState

    /** A workspace refresh or recovery attempt is currently in progress. */
    public data object Refreshing : AgentWorkspaceSyncState

    /**
     * Background workspace refresh or group-change notification failed; the last confirmed
     * workspace snapshot is retained for viewing until re-confirmed.
     *
     * @property detail Safe diagnostic summary without raw sensitive payloads.
     * @property errorCode Optional machine-readable error code when reported.
     * @property requestId Optional backend request correlation ID when reported.
     * @throws IllegalArgumentException when [detail] is blank.
     */
    public data class Unsynced(
        public val detail: String,
        public val errorCode: String? = null,
        public val requestId: String? = null,
    ) : AgentWorkspaceSyncState {
        init {
            require(detail.isNotBlank()) { "A workspace sync failure detail must not be blank." }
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
