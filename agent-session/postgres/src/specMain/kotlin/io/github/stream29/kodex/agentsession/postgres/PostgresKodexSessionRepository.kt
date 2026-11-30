@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentsession.postgres

import io.github.stream29.kodex.agentruntime.contract.PendingAwaitDeadline
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.DefaultKodexSessionRenewalInterval
import io.github.stream29.kodex.agentsession.contract.DefaultKodexSessionTtl
import io.github.stream29.kodex.agentsession.contract.IndexedAgentStopEvent
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.UndeliveredAskUserAnswer
import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSqlSession
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.utils.coroutines.CoroutineCloseable
import io.github.stream29.kodex.utils.mq.MqBroker
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.time.TimeSource

public data class StoredSessionGroup(
    public val cwd: String?,
    public val groupNonce: Long,
    public val latestUpdatedAt: Instant?,
    public val hasRunning: Boolean,
    public val hasUnarchived: Boolean,
    public val environmentId: String = DefaultSessionEnvironmentId,
)

public data class StoredSessionGroupPage(
    public val groupNonce: Long,
    public val entries: List<KodexSessionEntry>,
    public val hiddenCount: Int,
)

public expect class PostgresKodexSessionRepository : KodexSessionRepository, CoroutineCloseable {
    /** Opens an existing Agent only if it still has the expected armed deadline. */
    override suspend fun openForAwaitDeadline(agentId: AgentId, expected: PendingAwaitDeadline): KodexAgentSession?

    /** Exact persisted Agent lookup; does not start or renew an owner. */
    override suspend fun getAgentRecord(agentId: AgentId): StoredAgent?

    /** Returns `true` if [agentId] exists and is a root Session Agent (`parent_agent_id IS NULL`). */
    public suspend fun isRootAgent(agentId: AgentId): Boolean

    override suspend fun openAgent(agentId: AgentId): KodexAgentSession?

    /** Allocates an empty child in the persisted parent's Session without opening it. */
    public suspend fun createChild(parentAgentId: AgentId, expectedOwner: KodexAgentSession? = null): StoredAgent

    /** Deletes only an uninitialized child with no commits or children, after failed creation. */
    public suspend fun discardUninitializedChild(agentId: AgentId): Boolean

    /** Marks an existing child completed; returns its direct parent only if the marker changed. */
    public suspend fun markChildCompleted(agentId: AgentId): AgentId?

    override val coroutineContext: CoroutineContext
    override val turnStore: TurnStore
    override val entries: StateFlow<List<AgentId>>
    override val openSessions: StateFlow<Map<AgentId, KodexAgentSession>>
    override val pendingAwaitDeadlines: StateFlow<Map<AgentId, PendingAwaitDeadline>>
    override val stopEvents: Flow<IndexedAgentStopEvent>

    override suspend fun list(): List<AgentId>
    override suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry>

    public val sessionGroupsNonce: Flow<Long>
    public fun sessionGroupNonce(
        cwd: String?,
        environmentId: String = DefaultSessionEnvironmentId,
    ): Flow<Long>
    public suspend fun listSessionGroups(): List<StoredSessionGroup>
    public suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String = DefaultSessionEnvironmentId,
    ): StoredSessionGroupPage

    override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry
    override suspend fun create(): AgentId
    override suspend fun create(environmentId: String?): AgentId
    override suspend fun getSessionEnvironmentId(agentId: AgentId): String?
    override suspend fun createFork(sourceRootAgentId: AgentId): AgentId
    override suspend fun createAgentFork(
        sourceAgentId: AgentId,
        expectedOwner: KodexAgentSession?,
        untilExclusive: Int?,
    ): AgentForkCopy?

    override suspend fun open(rootAgentId: AgentId): KodexAgentSession
    override suspend fun closeSession(rootAgentId: AgentId)
    override suspend fun closeAllSessions()
    override suspend fun delete(rootAgentId: AgentId)
    override suspend fun listUndeliveredAskUserAnswers(limit: Int): List<UndeliveredAskUserAnswer>
    override suspend fun close()
    public suspend fun closeAndJoin()
}

/**
 * Opens a [PostgresKodexSessionRepository] borrowing caller-owned [database] (whose schema must
 * already be initialized and verified); closing this repository drains all open sessions without
 * closing [database].
 */
public expect suspend fun CoroutineScope.PostgresKodexSessionRepository(
    database: PostgresDatabase,
    dependencies: KodexAgentDependencies,
    broker: MqBroker,
    environmentId: String = DefaultSessionEnvironmentId,
    sessionTtl: Duration = DefaultKodexSessionTtl,
    timeSource: TimeSource = TimeSource.Monotonic,
    onTurnActiveRenewal: suspend () -> Unit = {},
    turnRenewalInterval: () -> Duration = { DefaultKodexSessionRenewalInterval },
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    onDeleteInTransaction: (tx: PostgresSqlSession, rootAgentId: AgentId) -> () -> Unit = { _, _ -> {} },
): PostgresKodexSessionRepository
