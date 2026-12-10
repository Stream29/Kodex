@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.inmemory

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.ControlCommandStorage
import io.github.stream29.kodex.agentstorage.contract.ControlSettlementWrite
import io.github.stream29.kodex.agentstorage.contract.StorageOwnerFence
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

/**
 * Process-local mutable storage for tests and transient agent sessions.
 */
public expect class InMemoryKodexAgentStorage(
    initialSettings: KodexAgentSettings,
    agentId: AgentId? = null,
) : MutableObservableKodexAgentStorage, ControlCommandStorage {
    override val agentId: AgentId?
    override val cacheNonce: StateFlow<Long>
    override val latestIndexFlow: StateFlow<Int>

    override suspend fun latestIndex(): Int
    override suspend fun cacheNonce(): Long
    override suspend fun currentFrontier(): StorageFrontier
    public suspend fun getWorkspace(): AgentCwd
    public suspend fun getExecutionBinding(): Pair<AgentCwd, AgentProviderConfig>
    public suspend fun compareAndSetWorkspace(expected: AgentCwd, updated: AgentCwd, timestamp: Instant): Boolean
    override suspend fun countCommitsIn(range: IntRange, types: Set<AgentCommitType>): Int
    override suspend fun getFirstCommitsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int): List<IndexedAgentCommit>
    override suspend fun getLastCommitsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int): List<IndexedAgentCommit>
    override suspend fun commit(commits: List<AgentCommit>): Int
    override suspend fun commit(commits: List<AgentCommit>, timestamp: Instant): Int
    override suspend fun commitIfAt(expected: StorageFrontier, commits: List<AgentCommit>): Int
    override suspend fun commitIfAt(expected: StorageFrontier, commits: List<AgentCommit>, timestamp: Instant): Int
    override suspend fun revert(untilExclusive: Int)
    override suspend fun revertIfAt(expectedEpoch: Long, untilExclusive: Int): Long
    override suspend fun currentOwnerFence(): StorageOwnerFence
    override suspend fun compareAndSetOwnerFence(expected: StorageOwnerFence, leaseId: TurnLeaseId?): StorageOwnerFence?
    override suspend fun getControlResult(commandId: String): ControlResult?
    override suspend fun getControlAdmission(command: TurnControl): ControlAdmission?
    override suspend fun commitIfAt(
        expected: StorageFrontier,
        owner: StorageOwnerFence,
        command: TurnControl,
        batches: List<List<AgentCommit>>,
        timestamp: Instant,
    ): ControlSettlementWrite
    override suspend fun revertIfAt(
        expected: StorageFrontier,
        owner: StorageOwnerFence,
        command: TurnControl.Revert,
    ): ControlSettlementWrite
    override suspend fun settleControl(
        expected: StorageFrontier,
        owner: StorageOwnerFence,
        command: TurnControl,
        result: ControlResult,
    ): ControlSettlementWrite

    /**
     * Opens a handle sharing this timeline, nonce and tail, with an additional access guard.
     * [onUnstableChanged] runs under the storage lock after a write affecting the visible
     * unstable snapshot. It must not throw or reenter storage.
     */
    public fun withAccess(
        requireAccess: () -> Unit,
        onUnstableChanged: (IndexedAgentCommit?) -> Unit = {},
    ): InMemoryKodexAgentStorage

    public companion object {
        /** Creates the uninitialized storage backing a freshly spawned AgentSession. */
        public fun empty(agentId: AgentId? = null): InMemoryKodexAgentStorage
        public fun empty(agentId: AgentId?, cwd: AgentCwd, providerConfig: AgentProviderConfig): InMemoryKodexAgentStorage

        /** Creates storage from existing batches, preserving their original sparse indices. */
        public fun importCommits(agentId: AgentId?, commits: List<IndexedAgentCommit>): InMemoryKodexAgentStorage
    }
}
