package io.github.stream29.kodex.app.session.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome

/**
 * Owns one local tab per Agent ID. Every open path reuses that exact handle until release.
 *
 * Caller cancellation cancels local waiting, not accepted backend work. Failures
 * propagate; missing data is not synthesized and failed commands are not replayed.
 * [shutdown] ends the local registry, not the shared connection or Home scope.
 */
public interface AgentTabRegistry {
    /**
     * Opens/reuses one local Session view without changing persisted completion.
     * @throws IllegalStateException if the registry is closed.
     * @throws Exception if initial activation or reads fail.
     * @throws kotlinx.coroutines.CancellationException if caller waiting or owner is cancelled.
     */
    public suspend fun open(rootAgentId: AgentId): AgentTabViewModel

    /** Opens one exact Agent without changing persisted Session state. */
    public suspend fun openAgent(agentId: AgentId): AgentTabViewModel

    /** Starts opening an exact Agent and returns the handle without waiting for its binding. */
    public suspend fun openImmediate(agentId: AgentId): AgentTabViewModel

    /** Creates a placeholder without starting tasks, subscriptions or reads. Never deactivates an existing tab. */
    public suspend fun dormant(agentId: AgentId): AgentTabViewModel

    /**
     * Refreshes dormant metadata in one batch. Apply results only to the same still-dormant handles.
     * Returns only those handles authoritatively reported missing; transport failure is not absence.
     */
    public suspend fun refreshDormant(tabs: List<AgentTabViewModel>): List<AgentTabViewModel>

    /** Releases only the captured local Agent page. */
    public suspend fun releaseAgent(target: AgentTabViewModel): Unit

    /**
     * Releases the current opened child without deleting data or stopping backend work.
     * A late release must not close a different view opened after that child was removed.
     * @throws kotlinx.coroutines.CancellationException if caller cleanup waiting is cancelled.
     */
    public suspend fun release(rootAgentId: AgentId): Unit

    /** Archives the exact persisted root Session without releasing its local tab. */
    public suspend fun archiveSession(rootAgentId: AgentId): Unit

    /** Unarchives the exact persisted root Session. */
    public suspend fun unarchiveSession(rootAgentId: AgentId): Unit

    /** Completes the exact persisted subagent without releasing its local tab. */
    public suspend fun completeAgent(agentId: AgentId, outcome: AgentCompletionOutcome): Unit

    /** Explicitly returns the exact subagent to Open, independently of its local binding. */
    public suspend fun resumeAgent(agentId: AgentId): Unit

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
