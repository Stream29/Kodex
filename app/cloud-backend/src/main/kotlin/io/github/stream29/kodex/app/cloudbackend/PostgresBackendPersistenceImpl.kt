@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpClientConfigStore
import io.github.stream29.kodex.acp.backend.DefaultAcpBridgeRegistry
import io.github.stream29.kodex.acp.backend.PostgresAcpClientConfigStore
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agenteventbus.postgresAskUserAnswerTransaction
import io.github.stream29.kodex.agentruntime.impl.TurnStreamPublisher
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.FireScheduleJob
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleRepository
import io.github.stream29.kodex.agentschedule.postgres.bindScheduleJob
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.getAgentAncestry
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentsession.postgres.SessionGroupNonces
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.PostgresListenHub
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.bindDynamicEventJobs
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.defaultAcpControlEncoder
import io.github.stream29.kodex.agentstorage.postgres.eventrouter.ensureCollectEventsJobScheduled
import io.github.stream29.kodex.agentstorage.postgres.suspendTransactionRetryingDrift
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.server.BackendAgentSqlService
import io.github.stream29.kodex.rpc.server.BackendEnvironmentShells
import io.github.stream29.kodex.rpc.server.BackendPersistence
import io.github.stream29.kodex.rpc.server.BackendSessionGroupPage
import io.github.stream29.kodex.rpc.server.BackendSessionGroupSummary
import io.github.stream29.kodex.rpc.server.AgentInvocationVerifier
import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.SchedulerEngine
import io.github.stream29.kodex.scheduler.postgres.PgTransactionRunner
import io.github.stream29.kodex.scheduler.postgres.SchedulerDiagnostic
import io.github.stream29.kodex.scheduler.postgres.postgresScheduler
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin as cancelJobAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

private val persistenceLogger = KotlinLogging.logger {}

private val DefaultSchedulerEngineOptions: EngineOptions = EngineOptions(
    capacity = 16,
    lease = 30.seconds,
    heartbeat = 10.seconds,
    rescan = 2.seconds,
)

private val persistenceBySessionRepo: ConcurrentHashMap<KodexSessionRepository, PostgresBackendPersistence> =
    ConcurrentHashMap()

internal fun lookupPostgresPersistence(sessionRepository: KodexSessionRepository): PostgresBackendPersistence? =
    persistenceBySessionRepo[sessionRepository]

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
    streamPublisher: TurnStreamPublisher? = null,
): BackendPersistence {
    val activeBridge = environmentBridge ?: CloudEnvironmentRuntimeBridge(
        dispatcher = dispatcher,
        initialHub = environmentHub,
    )
    if (environmentHub != null && environmentBridge != null) {
        activeBridge.attachHub(environmentHub)
    }
    lateinit var sessions: PostgresKodexSessionRepository
    val persistenceScope = CoroutineScope(
        owner.coroutineContext.minusKey(Job) + SupervisorJob() +
            (CloudTelemetry.active()?.turnObserver ?: kotlin.coroutines.EmptyCoroutineContext),
    )
    val acpEnvironments = HubAcpEnvironmentBridgeProvider(activeBridge)
    val acpUsage = AcpAccountUsageStore(persistenceScope, acpConfigStore::getClientConfig, HubAcpEnvironmentUsagePort(activeBridge))
    val acpClientConfigService = AcpClientConfigService(persistenceScope, acpConfigStore, acpEnvironments, acpUsage)
    val storageForAgent: suspend (AgentId) -> PostgresAgentStorage = { agentId ->
        sessions.openAgentStorage(agentId) {} ?: throw NoSuchElementException("Agent $agentId does not exist.")
    }
    val loadAgentPath: suspend (AgentId) -> List<Int> = { agentId ->
        val agent = checkNotNull(sessions.getAgentRecord(agentId)) { "Missing agent $agentId." }
        sessions.getAgentAncestry(agent).map { it.value }
    }
    val shellRepository = EnvironmentShellRepository(database, dependencies.clock)
    val acpBridges = DefaultAcpBridgeRegistry(
        persistenceScope, acpClientConfigService, acpEnvironments, storageForAgent,
        injectKodexSystemPrompt = injectKodexSystemPromptForAcp,
        loadAgentPath = loadAgentPath,
    )
    val effectiveDependencies = activeBridge.wrapDependencies(
        dependencies, acpBridges, loadAgentPath = loadAgentPath,
        readCompletionStatus = { sessions.getAgentRecord(it)?.completionStatus },
        shellRepository = shellRepository,
    )
    val listenHub = PostgresListenHub(database = database, scope = persistenceScope)
    lateinit var schedules: PostgresScheduleRepository
    sessions = try {
        persistenceScope.PostgresKodexSessionRepository(
            database = database,
            dependencies = effectiveDependencies,
            dispatcher = dispatcher,
            catalogNotifier = SessionGroupNonces(activeBridge.terminalRedis),
            acpBridgeRegistry = acpBridges,
            streamPublisher = streamPublisher,
            executionReconfigureHooks = CloudExecutionReconfigureHooks(
                CloudExecutionTargetValidator(
                    activeBridge, acpClientConfigService::getClientConfig,
                    resolveResponses = { previous, patch -> effectiveDependencies.resolveResponses?.invoke(previous, patch) },
                ),
                activeBridge,
                acpBridges,
            ),
            onDeleteInTransaction = { tx, _ ->
                schedules.notifyChangesInTransaction(tx)
                suspend { schedules.bumpChangesNonce() }
            },
        )
    } catch (failure: Throwable) {
        withContext(NonCancellable) {
            runCatching { listenHub.closeAndJoin() }.onFailure { failure.addSuppressed(it) }
            runCatching { persistenceScope.cancelAndJoin() }.onFailure { failure.addSuppressed(it) }
        }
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
            scheduleWakeups = listenHub.scheduleWakeups,
        )
    } catch (failure: Throwable) {
        withContext(NonCancellable) {
            runCatching { sessions.closeAndJoin() }.onFailure { failure.addSuppressed(it) }
            runCatching { listenHub.closeAndJoin() }.onFailure { failure.addSuppressed(it) }
            runCatching { persistenceScope.cancelAndJoin() }.onFailure { failure.addSuppressed(it) }
        }
        throw failure
    }
    val deadLetters = MutableSharedFlow<SchedulerDiagnostic.DeadLettered>(extraBufferCapacity = 64)
    val schedulerEngine = postgresScheduler(
        transactions = object : PgTransactionRunner {
            override suspend fun <R> write(block: JdbcTransaction.() -> R): R =
                database.suspendTransactionRetryingDrift(dispatcher, block = block)
        },
        connections = database.jdbcDataSource,
        schema = database.config.schema,
        options = DefaultSchedulerEngineOptions,
        diagnostics = { diagnostic ->
            when (diagnostic) {
                is SchedulerDiagnostic.DeadLettered -> {
                    if (!deadLetters.tryEmit(diagnostic)) {
                        persistenceScope.launch { deadLetters.emit(diagnostic) }
                    }
                    persistenceLogger.error {
                        "L0 scheduler job dead-lettered: kind=${diagnostic.record.id.kind.value}, " +
                            "key=${diagnostic.record.id.key.value}, fireSeq=${diagnostic.record.id.version.fireSeq}, " +
                            "attempt=${diagnostic.record.attempt}, error=${diagnostic.record.lastError}"
                    }
                    if (diagnostic.record.id.kind == FireScheduleJob.kind) {
                        schedules.bumpChangesNonce()
                    }
                }
                is SchedulerDiagnostic.ListenerStatusChanged -> {
                    persistenceLogger.debug { "L0 scheduler listener status changed: ${diagnostic.status}" }
                }
            }
        },
        externalWakeups = listenHub.schedulerWakeups,
    ) {
        bindDynamicEventJobs(schema = database.config.schema, acpControlEncoder = ::defaultAcpControlEncoder)
        bindScheduleJob(schema = database.config.schema)
    }
    return PostgresBackendPersistence(
        persistenceScope = persistenceScope,
        database = database,
        dependencies = effectiveDependencies,
        sessions = sessions,
        schedules = schedules,
        listenHub = listenHub,
        schedulerDeadLetters = deadLetters.asSharedFlow(),
        schedulerEngine = schedulerEngine,
        checkAdmission = checkAdmission,
        dispatcher = dispatcher,
        environmentBridge = activeBridge,
        acpClientConfigService = acpClientConfigService,
        acpAccountUsageStore = acpUsage,
        acpBridgeRegistry = acpBridges,
        shellRepository = shellRepository,
    )
}

internal class PostgresBackendPersistence(
    private val persistenceScope: CoroutineScope,
    private val database: PostgresDatabase,
    private val dependencies: KodexAgentDependencies,
    private val sessions: PostgresKodexSessionRepository,
    private val schedules: PostgresScheduleRepository,
    internal val listenHub: PostgresListenHub,
    internal val schedulerDeadLetters: SharedFlow<SchedulerDiagnostic.DeadLettered>,
    private val schedulerEngine: SchedulerEngine,
    private val checkAdmission: () -> Unit,
    private val dispatcher: CoroutineDispatcher,
    private val environmentBridge: CloudEnvironmentRuntimeBridge,
    override val acpClientConfigService: AcpClientConfigService,
    override val acpAccountUsageStore: AcpAccountUsageStore,
    override val acpBridgeRegistry: DefaultAcpBridgeRegistry,
    private val shellRepository: EnvironmentShellRepository,
) : BackendPersistence {
    private val schedulerStartLock = Any()
    private val drainMutex = Mutex()
    private var drainResult: Result<Unit>? = null

    @Volatile
    private var stopping: Boolean = false
    private var scheduleRunnerJob: Job? = null

    init {
        persistenceBySessionRepo[sessions] = this
    }

    override val sessionRepository: KodexSessionRepository = sessions
    override val scheduleRepository: ScheduleRepository = schedules
    override val runnerFailure: CompletableDeferred<Throwable> = CompletableDeferred()
    override val answerTransaction = postgresAskUserAnswerTransaction(clock = dependencies.clock)
    override val invocationVerifier = AgentInvocationVerifier { agentId, invocationId ->
        val hub = environmentBridge.currentHub() ?: return@AgentInvocationVerifier false
        val liveness = AgentCliHostLiveness(
            database, hub, sessions.turnStore, acpBridgeRegistry, environmentBridge.currentTerminalStore(),
        )
        hub.agentCliRegistry.hasLiveInvocation(agentId, invocationId, liveness::isLiveHost)
    }
    override val agentSql: BackendAgentSqlService = PostgresBackendAgentSqlService(
        database = database,
        dispatcher = dispatcher,
    )
    private val catalog = PostgresUnifiedSessionCatalog(
        database = database,
        dispatcher = dispatcher,
        sessions = sessions,
        bridge = environmentBridge,
        scope = persistenceScope,
        catalogWakeups = listenHub.catalogWakeups,
    )

    override val unifiedSessionCatalogNonce: Flow<Long> = flow {
        var nonce = 0L
        combine(
            sessions.sessionCatalogNonce,
            acpClientConfigService.streamCatalogNonce(),
            schedules.changesNonce,
            catalog.changesNonce,
            environmentBridge.getEnvironmentsFlow().map { environments ->
                environments.filter { it.status == EnvironmentStatus.Online }.map { it.environmentId }.toSet()
            }.distinctUntilChanged(),
        ) { _, _, _, _, _ -> }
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
    override suspend fun listSubagents(agentId: AgentId, query: io.github.stream29.kodex.rpc.models.SubagentsQuery) =
        admittedRead { catalog.subagents(agentId, query) }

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

    override val workspaceFiles = CloudWorkspaceFiles(environmentBridge::currentHub)
    override val environmentShells: BackendEnvironmentShells = CloudEnvironmentShells(
        repository = shellRepository,
        currentHub = environmentBridge::currentHub,
    )

    override fun startScheduleRunner(eventBus: AgentEventBus) {
        synchronized(schedulerStartLock) {
            if (stopping || scheduleRunnerJob != null) return
            scheduleRunnerJob = persistenceScope.launch(CoroutineName("cloud-l0-scheduler")) {
                try {
                    database.suspendTransaction(dispatcher) {
                        ensureCollectEventsJobScheduled()
                    }
                    schedulerEngine.run()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    if (!stopping) {
                        runnerFailure.complete(failure)
                    }
                    throw failure
                }
            }
        }
    }

    override suspend fun shutdownSessions(): Unit = withContext(NonCancellable) {
        val schedJob = synchronized(schedulerStartLock) {
            stopping = true
            scheduleRunnerJob?.also { it.cancel() }
        }
        schedJob?.cancelJobAndJoin()
        sessions.closeAllSessions()
    }

    override suspend fun closeAndDrain(): Unit = withContext(NonCancellable) {
        drainMutex.withLock {
            val result = drainResult ?: runCatching {
                val schedJob = synchronized(schedulerStartLock) {
                    stopping = true
                    scheduleRunnerJob?.also { it.cancel() }
                }
                var firstError: Throwable? = null
                suspend fun runStep(step: suspend () -> Unit) {
                    try {
                        step()
                    } catch (error: Throwable) {
                        if (firstError == null) firstError = error else firstError.addSuppressed(error)
                    }
                }
                runStep { schedJob?.cancelJobAndJoin() }
                runStep { listenHub.closeAndJoin() }
                runStep { schedules.closeAndJoin() }
                runStep { catalog.closeAndJoin() }
                runStep { sessions.closeAndJoin() }
                runStep { acpAccountUsageStore.close() }
                runStep { persistenceScope.cancelAndJoin() }
                persistenceBySessionRepo.remove(sessions, this@PostgresBackendPersistence)
                firstError?.let { throw it }
                Unit
            }.also { drainResult = it }
            result.getOrThrow()
        }
    }
}
