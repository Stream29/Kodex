package io.github.stream29.kodex.app.session.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome

/**
 * Application-facing registry for persisted Session ViewModels.
 *
 * This is an ownership port rather than a frontend state projection. It keeps
 * repository and concrete ViewModel-store details outside parent ViewModels
 * while centralizing stable-handle reuse and disposal. A local tab borrows its
 * Agent from a v0.15 subscription binding; no backend keepalive is needed.
 * Management operations retain the original persisted-index RPC meaning.
 *
 * Caller cancellation cancels local waiting, not accepted backend work. Failures
 * propagate; missing data is not synthesized and failed commands are not replayed.
 * [shutdown] ends the local registry, not the shared connection or Home scope.
 */
public interface PersistedSessionViewModelRegistry {
    /**
     * Opens/reuses one local Session view without changing persisted completion.
     * @throws IllegalStateException if the registry is closed.
     * @throws Exception if initial activation or reads fail.
     * @throws kotlinx.coroutines.CancellationException if caller waiting or owner is cancelled.
     */
    public suspend fun open(rootAgentId: AgentId): PersistedSessionViewModel

    /** Opens one exact Agent without changing persisted Session state. */
    public suspend fun openAgent(agentId: AgentId): AgentTabViewModel

    /** Releases only the captured local Agent page. */
    public suspend fun releaseAgent(target: AgentTabViewModel): Unit

    /**
     * Releases the current opened child without deleting data or stopping backend work.
     * A late release must not close a different view opened after that child was removed.
     * @throws kotlinx.coroutines.CancellationException if caller cleanup waiting is cancelled.
     */
    public suspend fun release(rootAgentId: AgentId): Unit

    /** Archives the exact persisted root Session without altering Agent completion or releasing its local tab. */
    public suspend fun archiveSession(rootAgentId: AgentId): Unit

    /** Unarchives the exact persisted root Session without altering Agent completion. */
    public suspend fun unarchiveSession(rootAgentId: AgentId): Unit

    /** Completes the exact persisted Agent without altering Session archive state or releasing its local tab. */
    public suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome): Unit

    /** Explicitly returns the exact Agent to Open, independently of its local binding and Session archive state. */
    public suspend fun reopenAgent(agentId: AgentId): Unit

    /**
     * Forks root storage without changing source navigation or archived state.
     * @throws Exception if source/running admission/storage/transport fails.
     * @throws kotlinx.coroutines.CancellationException if caller waiting is cancelled.
     */

    /**
     * Deletes persisted data and releases a matching local child on true.
     * False means data was absent; errors are not converted to false.
     * @throws Exception if deletion/storage/transport fails.
     * @throws kotlinx.coroutines.CancellationException if caller waiting is cancelled;
     * accepted backend deletion is not undone.
     */
    public suspend fun delete(rootAgentId: AgentId): Boolean

    /**
     * Idempotently closes every local child and rejects further opens.
     * Cleanup after acceptance must complete even in a cancelled caller's scope.
     * @throws kotlinx.coroutines.CancellationException if cancelled before admission;
     * the host supplies its cleanup scope to ensure shutdown is admitted.
     */
    public suspend fun shutdown(): Unit
}
