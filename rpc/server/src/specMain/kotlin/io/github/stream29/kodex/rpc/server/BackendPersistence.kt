package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agenteventbus.AgentNotificationSignal
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.createBuiltInLocalEnvironmentDescriptor
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlin.time.Instant

/** Summary of one session group keyed by `(environmentId, cwd)`. */
public data class BackendSessionGroupSummary(
    public val cwd: String?,
    public val groupNonce: Long,
    public val latestUpdatedAt: Instant?,
    public val hasRunning: Boolean,
    public val hasUnarchived: Boolean,
    public val environmentId: String = BuiltInLocalEnvironmentIdValue,
)

/** One page of session entries in an `(environmentId, cwd)` group. */
public data class BackendSessionGroupPage(
    public val groupNonce: Long,
    public val entries: List<KodexSessionEntry>,
    public val hiddenCount: Int,
    public val environmentId: String = BuiltInLocalEnvironmentIdValue,
)

/** Optional read-only SQL query service backed by the persistence layer. */
public interface BackendAgentSqlService {
    public suspend fun query(sql: String): AgentSqlQueryResult
    public suspend fun schema(): AgentSqlSchemaResult
}

/** Storage-agnostic persistence boundary owned by a backend service graph. */
public interface BackendPersistence {
    public val sessionRepository: KodexSessionRepository
    public val scheduleRepository: ScheduleRepository
    public val runnerFailure: Deferred<Throwable>
    public val agentSql: BackendAgentSqlService?

    public fun ensureAdmission(): Unit
    public fun startScheduleRunner(eventBus: AgentEventBus): Unit
    public fun startAwaitDeadlineRunner(eventBus: AgentEventBus): Unit

    public suspend fun createChild(
        parentAgentId: AgentId,
        expectedOwner: KodexAgentSession? = null,
    ): StoredAgent

    public suspend fun discardUninitializedChild(agentId: AgentId): Boolean
    public suspend fun markChildCompleted(agentId: AgentId): AgentId?

    public val sessionGroupsNonce: Flow<Long>
    public fun sessionGroupNonce(
        cwd: String?,
        environmentId: String = BuiltInLocalEnvironmentIdValue,
    ): Flow<Long>
    public suspend fun listSessionGroups(): List<BackendSessionGroupSummary>
    public suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String = BuiltInLocalEnvironmentIdValue,
    ): BackendSessionGroupPage

    public suspend fun getEnvironments(): List<EnvironmentDescriptor> =
        listOf(createBuiltInLocalEnvironmentDescriptor(OsPlatform.Linux, "localhost"))

    public fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> = flow {
        emit(getEnvironments())
        awaitCancellation()
    }

    public suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean = false

    public suspend fun projectNotification(signal: AgentNotificationSignal): Notification?
    public suspend fun readAgentFrontier(agentId: AgentId): StorageFrontier? = null
    public suspend fun answerAskUserDirect(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
    ): Pair<AskUserEntry, StorageFrontier>? = null
    public suspend fun revertHistoryDirect(
        agentId: AgentId,
        untilExclusive: Int,
        expectedCacheNonce: Long,
    ): Long? = null
    public suspend fun clearPendingDirect(agentId: AgentId): Int? = null
    public suspend fun validateEnvironmentDirectory(
        environmentId: String,
        query: DirectoryQuery,
    ): DirectoryValidationResult? = null
    public suspend fun listEnvironmentDirectories(
        environmentId: String,
        query: DirectoryQuery,
    ): DirectoryListResult? = null
    public suspend fun shutdownSessions(): Unit
    public suspend fun closeAndDrain(): Unit
}
