@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentruntime.contract.AcpAwaitRegistrarContext
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserver
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserverContext
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.ScheduleTarget
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleRepository
import io.github.stream29.kodex.agentschedule.postgres.decodeScheduleRow
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.SchedulesTable
import io.github.stream29.kodex.agentstorage.postgres.SessionCatalogViewTable
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalSummary
import io.github.stream29.kodex.rpc.server.BackendAgentSqlService
import io.github.stream29.kodex.rpc.server.BackendPersistence
import io.github.stream29.kodex.rpc.server.BackendSessionGroupPage
import io.github.stream29.kodex.rpc.server.BackendSessionGroupSummary
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.unifiedexec.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.jdbc.selectAll

/** Read-only projection; the ACP store owns this table and its migrations. */
private object AcpScheduleSessions : Table("acp_sessions") {
    val id = integer("acp_session_id")
    val title = text("title")
    val cwd = text("cwd")
    val clientConfigId = text("client_config_id")
}

private object AcpScheduleClients : Table("acp_client_configs") {
    val id = text("config_id")
    val environmentId = text("environment_id")
}

/** Creates a PostgreSQL-backed [BackendPersistence] borrowing caller-owned [database]. */
public suspend fun createPostgresBackendPersistence(
    owner: CoroutineScope,
    database: PostgresDatabase,
    dependencies: KodexAgentDependencies,
    checkAdmission: () -> Unit = {},
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    environmentHub: EnvironmentConnectionHub? = null,
    environmentBridge: CloudEnvironmentRuntimeBridge? = null,
): BackendPersistence {
    val activeBridge = environmentBridge ?: CloudEnvironmentRuntimeBridge(
        dispatcher = dispatcher,
        initialHub = environmentHub,
    )
    if (environmentHub != null && environmentBridge != null) {
        activeBridge.attachHub(environmentHub)
    }
    lateinit var sessions: PostgresKodexSessionRepository
    val lifecycle = PostgresAwaitLifecycleObserver(
        terminals = activeBridge::currentTerminalStore,
        repository = { sessions },
        frontier = { agentId -> readCloudAgentFrontier(database, dispatcher, agentId) },
    )
    val persistenceScope = CoroutineScope(
        owner.coroutineContext.minusKey(Job) + SupervisorJob() +
            AcpAwaitRegistrarContext(CloudAcpAwaitRegistrar { activeBridge.currentHub()?.acpSessions }) +
            AwaitLifecycleObserverContext(lifecycle),
    )
    val effectiveDependencies = activeBridge.wrapDependencies(dependencies)
    lateinit var schedules: PostgresScheduleRepository
    sessions = try {
        persistenceScope.PostgresKodexSessionRepository(
            database = database,
            dependencies = effectiveDependencies,
            dispatcher = dispatcher,
            onDeleteInTransaction = { tx, rootAgentId ->
                schedules.deleteForSessionInTransaction(tx, rootAgentId)
            },
        )
    } catch (failure: Throwable) {
        withContext(NonCancellable) { persistenceScope.cancelAndJoin() }
        throw failure
    }
    try {
        schedules = persistenceScope.PostgresScheduleRepository(
            database = database,
            dispatcher = dispatcher,
            requireAccess = {
                persistenceScope.ensureActive()
                checkAdmission()
            },
        )
    } catch (failure: Throwable) {
        withContext(NonCancellable) {
            runCatching { sessions.closeAndJoin() }.onFailure { failure.addSuppressed(it) }
            runCatching { persistenceScope.cancelAndJoin() }.onFailure { failure.addSuppressed(it) }
        }
        throw failure
    }
    return PostgresBackendPersistence(
        persistenceScope = persistenceScope,
        database = database,
        dependencies = effectiveDependencies,
        sessions = sessions,
        schedules = schedules,
        checkAdmission = checkAdmission,
        dispatcher = dispatcher,
        environmentBridge = activeBridge,
    )
}

private class PostgresAwaitLifecycleObserver(
    private val terminals: () -> EnvironmentTerminalStore?,
    private val repository: () -> KodexSessionRepository,
    private val frontier: suspend (AgentId) -> StorageFrontier?,
) : AwaitLifecycleObserver {
    override suspend fun terminal(id: EnvironmentTerminalRef): AwaitLifecycleObserver.Terminal? =
        terminals()?.get(id)?.awaitState()

    override fun observeTerminal(id: EnvironmentTerminalRef): Flow<AwaitLifecycleObserver.Terminal?> =
        terminals()?.observe(id)?.map { it?.awaitState() } ?: flowOf(null)

    override suspend fun agent(id: AgentId): AwaitLifecycleObserver.Agent? {
        val nonce = frontier(id)?.epoch ?: return null
        return AwaitLifecycleObserver.Agent(repository().isAwaitTargetRunning(id), nonce)
    }

    override fun observeAgent(id: AgentId): Flow<AwaitLifecycleObserver.Agent?> =
        repository().observeAwaitAgentChanges(id)
            .map { agent(id) }
            .distinctUntilChanged()
}

private fun EnvironmentTerminalSummary.awaitState(): AwaitLifecycleObserver.Terminal =
    AwaitLifecycleObserver.Terminal(
        when (status) {
            EnvironmentTerminalStatus.Running -> AwaitLifecycleObserver.TerminalState.Running
            EnvironmentTerminalStatus.Exited -> AwaitLifecycleObserver.TerminalState.Exited
            EnvironmentTerminalStatus.Disconnected -> AwaitLifecycleObserver.TerminalState.Disconnected
        },
        exitCode,
    )

internal class PostgresBackendPersistence(
    private val persistenceScope: CoroutineScope,
    private val database: PostgresDatabase,
    private val dependencies: KodexAgentDependencies,
    private val sessions: PostgresKodexSessionRepository,
    private val schedules: PostgresScheduleRepository,
    private val checkAdmission: () -> Unit,
    private val dispatcher: CoroutineDispatcher,
    private val environmentBridge: CloudEnvironmentRuntimeBridge,
) : BackendPersistence {
    private val runnerMutex = Mutex()
    private val drainMutex = Mutex()
    private var drainResult: Result<Unit>? = null

    @Volatile
    private var stopping: Boolean = false
    private var scheduleRunnerJob: Job? = null
    private var awaitDeadlineRunnerJob: Job? = null

    override val sessionRepository: KodexSessionRepository = sessions
    override val scheduleRepository: ScheduleRepository = schedules
    override val runnerFailure: CompletableDeferred<Throwable> = CompletableDeferred()
    override val agentSql: BackendAgentSqlService = PostgresBackendAgentSqlService(
        database = database,
        dispatcher = dispatcher,
    )

    private fun ensureOpen() {
        persistenceScope.ensureActive()
        check(!stopping) { "Backend is stopping." }
    }

    override fun ensureAdmission() {
        ensureOpen()
        checkAdmission()
    }

    override suspend fun createChild(parentAgentId: AgentId, expectedOwner: KodexAgentSession?): StoredAgent {
        ensureAdmission()
        return sessions.createChild(parentAgentId, expectedOwner)
    }

    override suspend fun discardUninitializedChild(agentId: AgentId): Boolean {
        ensureAdmission()
        return sessions.discardUninitializedChild(agentId)
    }

    override suspend fun markChildCompleted(agentId: AgentId): AgentId? {
        ensureAdmission()
        return sessions.markChildCompleted(agentId)
    }

    override val sessionGroupsNonce: Flow<Long> get() = sessions.sessionGroupsNonce

    override fun sessionGroupNonce(cwd: String?, environmentId: String): Flow<Long> =
        sessions.sessionGroupNonce(cwd, environmentId)

    override suspend fun listSessionGroups(): List<BackendSessionGroupSummary> {
        ensureAdmission()
        return sessions.listSessionGroups().map { group ->
            BackendSessionGroupSummary(
                cwd = group.cwd,
                latestUpdatedAt = group.latestUpdatedAt,
                hasRunning = group.hasRunning,
                hasUnarchived = group.hasUnarchived,
                environmentId = group.environmentId,
            )
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override val scheduleSessionMetadataChanges: Flow<Unit>
        get() = combine(
            sessionGroupsNonce,
            environmentBridge.hubs.flatMapLatest { hub -> hub?.acpSessions?.streamCatalogNonce() ?: flowOf(0L) },
        ) { _, _ -> }

    override suspend fun listManagedSchedules(): List<ManagedScheduleEntry> {
        ensureAdmission()
        return database.suspendTransaction(dispatcher) {
            val builtInJoin = SchedulesTable
                .join(AgentsTable, JoinType.LEFT, SchedulesTable.agentId, AgentsTable.agentId)
                .join(SessionCatalogViewTable, JoinType.LEFT, AgentsTable.rootAgentId, SessionCatalogViewTable.rootAgentId)
            // Persistence is also used without the cloud ACP service, which owns schema initialization.
            val acpTablePresent = exec("SELECT to_regclass('acp_sessions') IS NOT NULL") { rows ->
                rows.next() && rows.getBoolean(1)
            } == true
            val catalog = if (acpTablePresent) {
                builtInJoin.join(AcpScheduleSessions, JoinType.LEFT, SchedulesTable.acpSessionId, AcpScheduleSessions.id)
                    .join(AcpScheduleClients, JoinType.LEFT, AcpScheduleSessions.clientConfigId, AcpScheduleClients.id)
            } else {
                builtInJoin
            }
            catalog
                .selectAll()
                .orderBy(SchedulesTable.triggerAt to SortOrder.ASC_NULLS_LAST, SchedulesTable.scheduleId to SortOrder.ASC)
                .map { row ->
                    val record = decodeScheduleRow(row)
                    when (val target = record.target) {
                        is ScheduleTarget.BuiltInAgent -> {
                            val rootId = row.getOrNull(AgentsTable.rootAgentId)?.let(::AgentId) ?: target.agentId
                            ManagedScheduleEntry(
                                record = record,
                                rootAgentId = rootId,
                                sessionName = row.getOrNull(SessionCatalogViewTable.name),
                                cwd = row.getOrNull(SessionCatalogViewTable.cwd),
                                environmentId = row.getOrNull(SessionCatalogViewTable.environmentId).orEmpty(),
                                isSubagent = rootId != target.agentId,
                            )
                        }
                        is ScheduleTarget.AcpSession -> ManagedScheduleEntry(
                            record = record,
                            sessionName = row.getOrNull(AcpScheduleSessions.title),
                            cwd = row.getOrNull(AcpScheduleSessions.cwd),
                            environmentId = row.getOrNull(AcpScheduleClients.environmentId).orEmpty(),
                        )
                    }
                }
        }
    }

    override suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String,
    ): BackendSessionGroupPage {
        ensureAdmission()
        val page = sessions.listSessionsInGroup(cwd, includeArchived, limit, environmentId)
        return BackendSessionGroupPage(
            entries = page.entries,
            hiddenCount = page.hiddenCount,
            environmentId = environmentId,
        )
    }

    override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
        ensureAdmission()
        return environmentBridge.getEnvironments()
    }

    override fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> =
        environmentBridge.getEnvironmentsFlow()

    override suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        ensureAdmission()
        return environmentBridge.revokeEnvironment(environmentId)
    }

    override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor? {
        ensureAdmission()
        return environmentBridge.renameEnvironment(environmentId, displayName)
    }

    override suspend fun readAgentFrontier(agentId: AgentId): StorageFrontier? {
        ensureAdmission()
        return readCloudAgentFrontier(database, dispatcher, agentId)
    }

    override suspend fun validateEnvironmentDirectory(
        environmentId: String,
        query: DirectoryQuery,
    ): DirectoryValidationResult? {
        ensureAdmission()
        return environmentBridge.validateEnvironmentDirectory(environmentId, query)
    }

    override suspend fun listEnvironmentDirectories(
        environmentId: String,
        query: DirectoryQuery,
    ): DirectoryListResult? {
        ensureAdmission()
        return environmentBridge.listEnvironmentDirectories(environmentId, query)
    }

    override fun startScheduleRunner(eventBus: AgentEventBus) {
        scheduleRunnerJob = launchCloudScheduleRunner(
            scope = persistenceScope,
            schedules = schedules,
            sessions = sessions,
            acpSessions = { environmentBridge.currentHub()?.acpSessions },
            clock = dependencies.clock,
            isStopping = { stopping },
            ensureOpen = ::ensureOpen,
            admissionOpen = ::admissionOpen,
            fatal = runnerFailure,
        )
    }

    override fun startAwaitDeadlineRunner(eventBus: AgentEventBus) {
        environmentBridge.agentEventBus = eventBus
        awaitDeadlineRunnerJob = launchCloudAwaitDeadlineRunner(
            scope = persistenceScope,
            sessions = sessions,
            eventBus = eventBus,
            clock = dependencies.clock,
            isStopping = { stopping },
            ensureAdmission = ::ensureAdmission,
            fatal = runnerFailure,
        )
    }

    private fun admissionOpen(): Boolean = try {
        checkAdmission()
        true
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: IllegalStateException) {
        false
    }

    override suspend fun shutdownSessions(): Unit = withContext(NonCancellable) {
        val (schedJob, awaitJob) = runnerMutex.withLock {
            stopping = true
            scheduleRunnerJob?.cancel()
            awaitDeadlineRunnerJob?.cancel()
            scheduleRunnerJob to awaitDeadlineRunnerJob
        }
        schedJob?.join()
        awaitJob?.join()
        sessions.closeAllSessions()
    }

    override suspend fun closeAndDrain(): Unit = withContext(NonCancellable) {
        drainMutex.withLock {
            val result = drainResult ?: runCatching {
                val (schedJob, awaitJob) = runnerMutex.withLock {
                    stopping = true
                    scheduleRunnerJob?.cancel()
                    awaitDeadlineRunnerJob?.cancel()
                    scheduleRunnerJob to awaitDeadlineRunnerJob
                }
                var firstError: Throwable? = null
                suspend fun runStep(step: suspend () -> Unit) {
                    try {
                        step()
                    } catch (error: Throwable) {
                        if (firstError == null) firstError = error else firstError.addSuppressed(error)
                    }
                }
                runStep { schedJob?.join() }
                runStep { awaitJob?.join() }
                runStep { sessions.closeAndJoin() }
                runStep { persistenceScope.cancelAndJoin() }
                environmentBridge.agentEventBus = null
                firstError?.let { throw it }
                Unit
            }.also { drainResult = it }
            result.getOrThrow()
        }
    }
}
