package io.github.stream29.kodex.app.session.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId

/**
 * Owns one local tab per Agent ID. Every open path reuses that exact handle until release.
 *
 * Caller cancellation cancels local waiting, not accepted backend work. Failures
 * propagate; missing data is not synthesized and failed commands are not replayed.
 * [shutdown] ends the local registry, not the shared connection or Home scope.
 */
public interface AgentTabRegistry {
    /** Restored handles reported missing before their first successful activation. */
    public val initialNotFound: kotlinx.coroutines.flow.Flow<AgentTabViewModel>

    /** Local admission only. An inactive acquisition restores a tab without starting a binding. */
    public suspend fun acquire(
        agentId: AgentId, activate: Boolean = true, retainOnInitialFailure: Boolean = true,
    ): AgentTabViewModel

    /** Wait outside navigation admission. A role mismatch rejects only this waiter. */
    public suspend fun awaitReady(target: AgentTabViewModel, rootOnly: Boolean = false): Unit

    /** Detach this exact handle. The caller waits for shutdown outside navigation admission. */
    public suspend fun release(target: AgentTabViewModel): Unit

    /**
     * Detach each exact handle in [targets] order and close it, ignoring stale handles and
     * duplicate entries within the same batch.
     *
     * Does not refresh active queries when [targets] is empty or contains no currently registered
     * handles. If closing a handle or batch cleanup fails, remaining registered handles are still
     * closed and query state is updated once before propagating the first failure with subsequent
     * failures suppressed. Callers wait for each handle's shutdown outside navigation admission.
     */
    public suspend fun releaseAll(targets: List<AgentTabViewModel>): Unit
    public suspend fun renameAgent(agentId: AgentId, name: String): Unit

    /** Archives the exact persisted root Session without releasing its local tab. */
    public suspend fun archiveSession(rootAgentId: AgentId): Unit

    /** Unarchives the exact persisted root Session. */
    public suspend fun unarchiveSession(rootAgentId: AgentId): Unit

    /** Requests continuation of the exact subagent, independently of its local binding. */
    public suspend fun resumeAgent(agentId: AgentId): Unit

    /**
     * Deletes persisted data and invalidates matching local children on true.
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
