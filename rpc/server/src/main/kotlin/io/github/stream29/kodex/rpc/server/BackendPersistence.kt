package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agenteventbus.AskUserAnswerTransaction
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlin.time.Instant

/** Summary of one session group keyed by `(environmentId, cwd)`. */
public data class BackendSessionGroupSummary(
    public val cwd: AgentCwd,
    public val latestUpdatedAt: Instant?,
    public val hasRunning: Boolean,
    public val hasUnarchived: Boolean,
)

/** One page of session entries in an `(environmentId, cwd)` group. */
public data class BackendSessionGroupPage(
    public val entries: List<KodexSessionEntry>,
    public val hiddenCount: Int,
)

/** Optional read-only SQL query service backed by the persistence layer. */
public interface BackendAgentSqlService {
    public suspend fun query(sql: String): AgentSqlQueryResult
    public suspend fun schema(): AgentSqlSchemaResult
}

/** Storage-agnostic persistence boundary owned by a stateless backend service graph. */
public interface BackendPersistence {
    public val sessionRepository: KodexSessionRepository
    public val scheduleRepository: ScheduleRepository
    public val runnerFailure: Deferred<Throwable>
    public val agentSql: BackendAgentSqlService?

    /** Stable for this persistence lifetime. Null denotes a host without ACP support. */
    public val acpClientConfigService: AcpClientConfigService? get() = null
    public val acpAccountUsageStore: AcpAccountUsageStore? get() = null

    /** Optional ACP bridge registry for live configOptions and child retirement. */
    public val acpBridgeRegistry: AcpBridgeRegistry? get() = null

    /** Persists the AskUser answer and any Turn wakeup atomically. Returns after commit. */
    public val answerTransaction: AskUserAnswerTransaction
        get() = AskUserAnswerTransaction { storage, askId, response, expectedRevertClock ->
            val mutable = checkNotNull(storage as? MutableKodexAgentStorage) {
                "Agent ${storage.agentId} storage is read-only."
            }
            mutable.answerAskUser(askId, response, expectedRevertClock = expectedRevertClock)
        }

    /** Live typed single-stream reader supplied by the hosting backend (e.g., RedisStreamingStore). */
    public val streamingContentReader: StreamingContentReader
        get() = StreamingContentReader { _, _ -> emptyFlow() }

    /** Verifies whether an Agent process invocation claim is currently live. */
    public val invocationVerifier: AgentInvocationVerifier
        get() = AgentInvocationVerifier { _, _ -> false }

    public fun ensureAdmission(): Unit
    public fun startScheduleRunner(eventBus: AgentEventBus): Unit

    public val sessionGroupsNonce: Flow<Long>
    public val unifiedSessionCatalogNonce: Flow<Long>
    public suspend fun listSessionGroupHeads(): List<UnifiedSessionGroupSummary>
    public suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage
    public suspend fun listTaskSessions(query: UnifiedTasksQuery): UnifiedTasksSnapshot
    public suspend fun listSubagents(agentId: AgentId, query: io.github.stream29.kodex.rpc.models.SubagentsQuery): SubagentsSnapshot? =
        throw UnsupportedOperationException("Subagent catalog is not available.")
    public fun sessionGroupNonce(cwd: AgentCwd): Flow<Long>
    public suspend fun listSessionGroups(): List<BackendSessionGroupSummary>
    public suspend fun listManagedSchedules(): List<ManagedScheduleEntry>
    public suspend fun listSessionsInGroup(
        cwd: AgentCwd,
        includeArchived: Boolean,
        limit: Int?,
    ): BackendSessionGroupPage

    public suspend fun getEnvironments(): List<EnvironmentDescriptor> = emptyList()

    public fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> = flow {
        emit(getEnvironments())
        awaitCancellation()
    }

    public suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean = false

    public suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor? = null

    public suspend fun validateEnvironmentDirectory(
        environmentId: String,
        query: DirectoryQuery,
    ): DirectoryValidationResult? = null

    public suspend fun listEnvironmentDirectories(
        environmentId: String,
        query: DirectoryQuery,
    ): DirectoryListResult? = null

    /** Live daemon operations supplied by the hosting backend; no local filesystem fallback. */
    public val workspaceFiles: BackendWorkspaceFiles? get() = null

    /** Per-environment shell catalog operations supplied by the hosting backend. */
    public val environmentShells: BackendEnvironmentShells? get() = null

    public suspend fun shutdownSessions(): Unit
    public suspend fun closeAndDrain(): Unit
}
