@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentsession.inmemory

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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.TimeSource

/** Process-local root session repository for tests and transient hosts. */
public expect class InMemoryKodexSessionRepository : KodexSessionRepository {
    override val coroutineContext: CoroutineContext
    override val entries: StateFlow<List<AgentId>>
    override val openSessions: StateFlow<Map<AgentId, KodexAgentSession>>
    override val pendingAwaitDeadlines: StateFlow<Map<AgentId, PendingAwaitDeadline>>
    override val stopEvents: Flow<IndexedAgentStopEvent>
    override suspend fun list(): List<AgentId>
    override suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry>
    override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry
    override suspend fun create(): AgentId
    override suspend fun createFork(sourceRootAgentId: AgentId): AgentId
    override suspend fun createAgentFork(sourceAgentId: AgentId, expectedOwner: KodexAgentSession?, untilExclusive: Int?): AgentForkCopy?
    override suspend fun open(rootAgentId: AgentId): KodexAgentSession
    override suspend fun openAgent(agentId: AgentId): KodexAgentSession?
    override suspend fun openForAwaitDeadline(agentId: AgentId, expected: PendingAwaitDeadline): KodexAgentSession?
    override suspend fun getAgentRecord(agentId: AgentId): StoredAgent?
    override suspend fun closeSession(rootAgentId: AgentId)
    override suspend fun closeAllSessions()
    override suspend fun delete(rootAgentId: AgentId)
}

/** Creates an in-memory session repository owned by this scope. */
public expect fun CoroutineScope.InMemoryKodexSessionRepository(
    dependencies: KodexAgentDependencies,
    sessionTtl: Duration = DefaultKodexSessionTtl,
    timeSource: TimeSource = TimeSource.Monotonic,
    onTurnActiveRenewal: suspend () -> Unit = {},
    turnRenewalInterval: () -> Duration = { DefaultKodexSessionRenewalInterval },
): InMemoryKodexSessionRepository
