@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.postgres

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.UndeliveredAskUserAnswer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.StateFlow
import kotlin.time.Instant

/**
 * PostgreSQL-backed [MutableObservableKodexAgentStorage] for one [agentId].
 *
 * Every write transaction (`commit`, `commitIfAt`, `revert`, `revertIfAt`) starts with
 * `SELECT cache_nonce, parent_agent_id FROM agents WHERE agent_id = ? FOR UPDATE`
 * to serialize concurrent writers across connections and backend instances.
 *
 * [onHistoryChanged] runs after commit and after publishing observable state, for appends and
 * reverts that actually changed history. It receives changed types or `null` for a revert.
 * [onSessionGroupsChanged] has the same after-commit boundary and is called only for roots
 * with a catalog change; the map reports affected `(environmentId, cwd)` group keys and whether each still exists.
 */
public expect class PostgresAgentStorage(
    database: PostgresDatabase,
    agentId: AgentId,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    requireAccess: () -> Unit = {},
    onHistoryChanged: ((Set<AgentCommitType>?) -> Unit)? = null,
    onSessionGroupsChanged: ((Map<SessionCatalogGroup, Boolean>) -> Unit)? = null,
) : MutableObservableKodexAgentStorage {
    override val agentId: AgentId
    override val cacheNonce: StateFlow<Long>
    override val latestIndexFlow: StateFlow<Int>

    override suspend fun latestIndex(): Int
    override suspend fun cacheNonce(): Long
    override suspend fun currentFrontier(): StorageFrontier
    override suspend fun listUndeliveredAskUserAnswers(): List<UndeliveredAskUserAnswer>
    override suspend fun countCommitsIn(range: IntRange, types: Set<AgentCommitType>): Int
    override suspend fun getFirstCommitsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int): List<IndexedAgentCommit>
    override suspend fun getLastCommitsIn(range: IntRange, types: Set<AgentCommitType>, limit: Int): List<IndexedAgentCommit>
    override suspend fun commit(commits: List<AgentCommit>): Int
    override suspend fun commit(commits: List<AgentCommit>, timestamp: Instant): Int
    override suspend fun commitIfAt(expected: StorageFrontier, commits: List<AgentCommit>): Int
    override suspend fun commitIfAt(expected: StorageFrontier, commits: List<AgentCommit>, timestamp: Instant): Int
    override suspend fun revert(untilExclusive: Int)
    override suspend fun revertIfAt(expectedEpoch: Long, untilExclusive: Int): Long

    /** Refreshes the published tail and nonce from PostgreSQL without emitting a timeline callback. */
    public suspend fun refreshObservableState()
}
