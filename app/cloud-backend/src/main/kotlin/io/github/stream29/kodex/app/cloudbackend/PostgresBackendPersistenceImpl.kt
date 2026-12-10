@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpClientConfigStore
import io.github.stream29.kodex.acp.backend.PostgresAcpClientConfigStore
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserver
import io.github.stream29.kodex.agentruntime.contract.AwaitLifecycleObserverContext
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleRepository
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.getAgentAncestry
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentsession.postgres.SessionGroupNonces
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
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
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Creates a PostgreSQL-backed [BackendPersistence] borrowing caller-owned [database]. */
public suspend fun createPostgresBackendPersistence(
    owner: CoroutineScope,
    database: PostgresDatabase,
    dependencies: KodexAgentDependencies,
    checkAdmission: () -> Unit = {},
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    environmentHub: EnvironmentConnectionHub? = null,
    environmentBridge: CloudEnvironmentRuntimeBridge? = null,
    acpConfigStore: AcpClientConfigStore = PostgresAcpClientConfigStore(database.jdbcDataSource),
    injectKodexSystemPromptForAcp: Boolean = true,
    emitCompletionInTransaction: (org.jetbrains.exposed.v1.jdbc.JdbcTransaction.(String, kotlinx.serialization.json.JsonElement) -> Unit)? = null,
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
            AwaitLifecycleObserverContext(lifecycle) + (CloudTelemetry.active()?.turnObserver ?: kotlin.coroutines.EmptyCoroutineContext),
    )
    val acpEnvironments = HubAcpEnvironmentBridgeProvider(activeBridge) { id ->
        sessions.openSessions.value[id]?.runtime?.invocationId
    }
    val acpClientConfigService = AcpClientConfigService(persistenceScope, acpConfigStore, acpEnvironments)
    val effectiveDependencies = activeBridge.wrapDependencies(
        dependencies, acpClientConfigService, acpEnvironments, injectKodexSystemPromptForAcp,
    ) { agentId ->
        val agent = checkNotNull(sessions.getAgentRecord(agentId)) { "Missing ACP agent $agentId." }
        sessions.getAgentAncestry(agent).map { it.value }
    }
    lateinit var schedules: PostgresScheduleRepository
    sessions = try {
        persistenceScope.PostgresKodexSessionRepository(
            database = database,
            dependencies = effectiveDependencies,
            dispatcher = dispatcher,
            catalogNotifier = SessionGroupNonces(activeBridge.terminalRedis),
            emitCompletionInTransaction = emitCompletionInTransaction,
            onDeleteInTransaction = { _, _ ->
                { schedules.refreshNextTriggerAt() }
            },
        )
    } catch (failure: Throwable) {
        withContext(NonCancellable) { persistenceScope.cancelAndJoin() }
        throw failure
    }
    activeBridge.isSessionManuallyRenamed = { id -> sessions.isManuallyRenamed(id) }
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
        acpClientConfigService = acpClientConfigService,
    )
}

private class PostgresAwaitLifecycleObserver(
    private val terminals: () -> EnvironmentTerminalStore?,
    private val repository: () -> PostgresKodexSessionRepository,
    private val frontier: suspend (AgentId) -> StorageFrontier?,
) : AwaitLifecycleObserver {
    override suspend fun terminal(id: EnvironmentTerminalRef): AwaitLifecycleObserver.Terminal? =
        terminals()?.get(id)?.awaitState()

    override fun observeTerminal(id: EnvironmentTerminalRef): Flow<AwaitLifecycleObserver.Terminal?> =
        terminals()?.observe(id)?.map { it?.awaitState() } ?: flowOf(null)

    override suspend fun agent(id: AgentId): AwaitLifecycleObserver.Agent? {
        val nonce = frontier(id)?.epoch ?: return null
        return AwaitLifecycleObserver.Agent(repository().turnStore.getTurnState(id) is TurnState.Active, nonce)
    }

    override fun observeAgent(id: AgentId): Flow<AwaitLifecycleObserver.Agent?> =
        merge(
            repository().turnStore.subscribeTurnState(id).map { Unit },
            repository().turnStore.subscribeHead(id).map { Unit },
            repository().sessionCatalogNonce.map { Unit },
        )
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
    override val acpClientConfigService: AcpClientConfigService,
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
    override suspend fun onAgentEnvironmentChanged(
        agentId: AgentId,
        previousEnvironmentId: String,
        nextEnvironmentId: String,
    ) {
        val open = sessions.openSessions.value[agentId] ?: return
        runCatching {
            (open.runtime.unifiedExecToolClient as? RemoteUnifiedExecClient)
                ?.retireEnvironment(EnvironmentId(previousEnvironmentId))
        }
    }

    private val catalog = PostgresUnifiedSessionCatalog(database, dispatcher, sessions, environmentBridge)

    override val unifiedSessionCatalogNonce: Flow<Long> = flow {
        var nonce = 0L
        combine(
            sessions.sessionCatalogNonce,
            acpClientConfigService.streamCatalogNonce(),
            schedules.changesNonce,
            environmentBridge.getEnvironmentsFlow().map { environments ->
                environments.filter { it.status == EnvironmentStatus.Online }.map { it.environmentId }.toSet()
            }.distinctUntilChanged(),
        ) { _, _, _, _ -> }
            .conflate()
            .collect {
                emit(++nonce)
                delay(25) // Bound refresh frequency but retain the last invalidation of a burst.
            }
    }

    private fun ensureOpen() {
        persistenceScope.ensureActive()
        check(!stopping) { "Backend is stopping." }
    }

    override fun ensureAdmission() {
        ensureOpen()
        checkAdmission()
    }

    override suspend fun createChild(
        parentAgentId: AgentId,
        cwd: AgentCwd,
        providerConfig: AgentProviderConfig,
        expectedOwner: KodexAgentSession?,
    ): StoredAgent {
        ensureAdmission()
        return sessions.createChild(parentAgentId, cwd, providerConfig, expectedOwner)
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

    override fun sessionGroupNonce(cwd: AgentCwd): Flow<Long> = sessions.sessionGroupNonce(cwd)

    override suspend fun listSessionGroups(): List<BackendSessionGroupSummary> {
        ensureAdmission()
        return sessions.listSessionGroups().map { group ->
            BackendSessionGroupSummary(
                cwd = group.cwd,
                latestUpdatedAt = group.latestUpdatedAt,
                hasRunning = group.hasRunning,
                hasUnarchived = group.hasUnarchived,
            )
        }
    }

    override suspend fun listManagedSchedules() = admittedRead { catalog.managedSchedules() }
    override suspend fun listSessionGroupHeads() = admittedRead { catalog.groupHeads() }
    override suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery) = admittedRead {
        catalog.groupPage(query.copy(environmentId = query.environmentId.trim()))
    }
    override suspend fun listTaskSessions(query: UnifiedTasksQuery) = admittedRead { catalog.tasks(query) }
    override suspend fun listSubagents(agentId: AgentId) = admittedRead { catalog.subagents(agentId) }

    private suspend inline fun <T> admittedRead(read: () -> T): T {
        ensureAdmission()
        return read()
    }

    override suspend fun listSessionsInGroup(
        cwd: AgentCwd,
        includeArchived: Boolean,
        limit: Int?,
    ): BackendSessionGroupPage {
        ensureAdmission()
        val page = sessions.listSessionsInGroup(cwd, includeArchived, limit)
        return BackendSessionGroupPage(
            entries = page.entries,
            hiddenCount = page.hiddenCount,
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

    override suspend fun readAgentControlStorage(agentId: AgentId): KodexAgentStorage? {
        ensureAdmission()
        return sessions.openAgentStorage(agentId, ::ensureAdmission)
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
