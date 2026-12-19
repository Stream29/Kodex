@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.shell.ShellCatalogService
import io.github.stream29.kodex.auth.AgentInvocationVerifier
import io.github.oshai.kotlinlogging.KotlinLogging

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.AcpClientConfigStore
import io.github.stream29.kodex.acp.backend.DefaultAcpBridgeRegistry
import io.github.stream29.kodex.acp.backend.HubAcpEnvironmentBridgeProvider
import io.github.stream29.kodex.acp.backend.HubAcpEnvironmentUsagePort
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublisher
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.agentschedule.ScheduleService
import io.github.stream29.kodex.agentschedule.ManagedScheduleCatalogPort
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleStore
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleTargetGuard
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleWakeupPort
import io.github.stream29.kodex.agentschedule.postgres.bindScheduleJob
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.getAgentAncestry
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentsession.postgres.SessionGroupNonces
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.eventbus.contract.defaultAcpControlEncoder
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.agentsession.BackendStopping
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import kotlin.time.Duration.Companion.seconds

private val persistenceLogger = KotlinLogging.logger {}

private val DefaultSchedulerEngineOptions: EngineOptions = EngineOptions(
    capacity = 16,
    lease = 30.seconds,
    heartbeat = 10.seconds,
    rescan = 2.seconds,
)

internal suspend fun openCloudStorage(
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
): CloudStorage {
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
    val acpEnvironments = HubAcpEnvironmentBridgeProvider(activeBridge::currentMount)
    val acpUsage = AcpAccountUsageStore(persistenceScope, acpConfigStore::getClientConfig, HubAcpEnvironmentUsagePort(
        activeBridge.getEnvironmentsFlow(), activeBridge::currentMount, { activeBridge.currentHub()?.usageProbe },
    ))
    val acpClientConfigService = AcpClientConfigService(persistenceScope, acpConfigStore, acpEnvironments, acpUsage)
    val storageForAgent: suspend (AgentId) -> PostgresAgentStorage = { agentId ->
        sessions.openAgentStorage(agentId) {} ?: throw NoSuchElementException("Agent $agentId does not exist.")
    }
    val loadAgentPath: suspend (AgentId) -> List<Int> = { agentId ->
        val agent = checkNotNull(sessions.getAgentRecord(agentId)) { "Missing agent $agentId." }
        sessions.getAgentAncestry(agent).map { it.value }
    }
    val shellCatalog = ShellCatalogService(EnvironmentShellRepository(database, dependencies.clock), shellProbe(activeBridge::currentHub))
    val acpBridges = DefaultAcpBridgeRegistry(
        persistenceScope, acpClientConfigService, acpEnvironments, storageForAgent,
        injectKodexSystemPrompt = injectKodexSystemPromptForAcp,
        loadAgentPath = loadAgentPath,
    )
    val effectiveDependencies = activeBridge.wrapDependencies(
        dependencies, acpBridges, loadAgentPath = loadAgentPath,
        readAgentState = { sessions.readAgentState(it) },
        shellCatalog = shellCatalog,
    )
    val listenHub = PostgresListenHub(database = database, scope = persistenceScope)
    val refresh = SessionGroupNonces(activeBridge.terminalRedis)
    lateinit var schedules: PostgresScheduleStore
    sessions = try {
        persistenceScope.PostgresKodexSessionRepository(
            database = database,
            dependencies = effectiveDependencies,
            dispatcher = dispatcher,
            catalogNotifier = refresh,
            acpBridgeRegistry = acpBridges,
            streamPublisher = streamPublisher,
            executionReconfigureHooks = CloudExecutionReconfigureHooks(
                CloudExecutionTargetValidator(
                    activeBridge, acpClientConfigService::getClientConfig,
                    resolveResponses = { previous, patch -> effectiveDependencies.resolveResponses?.invoke(previous, patch) },
                    resolveGemini = { config ->
                        config.takeIf {
                            effectiveDependencies.geminiProviderResolver?.invoke(it.providerId)
                                ?.baseModels?.any { model -> model.slug == it.model } == true
                        }
                    },
                ),
                activeBridge,
                acpBridges,
            ),
            onDeleteInTransaction = { tx, _ ->
                schedules.notifyChangesInTransaction(tx)
                suspend { schedules.bumpChangesNonce() }
            },
            onTreeDeleted = { agentIds ->
                for (agentId in agentIds) {
                    try {
                        withTimeout(2.seconds) {
                            (effectiveDependencies.turnStore as? RedisTurnStoreHandle)?.clearDeletedAgentWork(agentId)
                        }
                    } catch (failure: Exception) {
                        persistenceLogger.warn(failure) { "Watchdog must clear deleted Agent $agentId." }
                    }
                    try {
                        withTimeout(2.seconds) { acpBridges.closeAgent(agentId) }
                    } catch (failure: Exception) {
                        persistenceLogger.warn(failure) { "Could not close bridge for deleted Agent $agentId." }
                    }
                }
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
        schedules = PostgresScheduleStore(
            scope = persistenceScope,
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
    val catalog = PostgresUnifiedSessionCatalog(
        database = database,
        dispatcher = dispatcher,
        sessions = sessions,
        bridge = activeBridge,
        scope = persistenceScope,
        catalogWakeups = listenHub.catalogWakeups,
    )

    val scheduleService = ScheduleService(
        store = schedules,
        targetGuard = PostgresScheduleTargetGuard(database, dispatcher, checkAdmission),
        wakeup = PostgresScheduleWakeupPort(database),
        catalogRefresh = refresh,
        managedCatalog = ManagedScheduleCatalogPort(catalog::managedSchedules),
        checkAdmission = checkAdmission,
    )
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
        bindDynamicEventJobs(agents = database.agentLocks, schema = database.config.schema, acpControlEncoder = ::defaultAcpControlEncoder)
        bindScheduleJob(service = scheduleService, schema = database.config.schema)
    }
    return CloudStorage(
        persistenceScope = persistenceScope,
        database = database,
        sessions = sessions,
        schedules = schedules,
        scheduleService = scheduleService,
        catalog = catalog,
        listenHub = listenHub,
        schedulerDeadLetters = deadLetters.asSharedFlow(),
        schedulerEngine = schedulerEngine,
        checkAdmission = checkAdmission,
        dispatcher = dispatcher,
        environmentBridge = activeBridge,
        acpClientConfigService = acpClientConfigService,
        acpAccountUsageStore = acpUsage,
        acpBridgeRegistry = acpBridges,
        environmentShells = shellCatalog,
    )
}

internal class CloudStorage(
    private val persistenceScope: CoroutineScope,
    private val database: PostgresDatabase,
    private val sessions: PostgresKodexSessionRepository,
    private val schedules: PostgresScheduleStore,
    val scheduleService: ScheduleService,
    val catalog: PostgresUnifiedSessionCatalog,
    internal val listenHub: PostgresListenHub,
    internal val schedulerDeadLetters: SharedFlow<SchedulerDiagnostic.DeadLettered>,
    private val schedulerEngine: SchedulerEngine,
    private val checkAdmission: () -> Unit,
    private val dispatcher: CoroutineDispatcher,
    private val environmentBridge: CloudEnvironmentRuntimeBridge,
    val acpClientConfigService: AcpClientConfigService,
    val acpAccountUsageStore: AcpAccountUsageStore,
    val acpBridgeRegistry: DefaultAcpBridgeRegistry,
    val environmentShells: ShellCatalogService,
) {
    private val schedulerStartLock = Any()
    private val drainMutex = Mutex()
    private var drainResult: Result<Unit>? = null

    @Volatile
    private var stopping: Boolean = false
    private var scheduleRunnerJob: Job? = null

    val sessionRepository: KodexSessionRepository = sessions
    val runnerFailure: CompletableDeferred<Throwable> = CompletableDeferred()
    val invocationVerifier = AgentInvocationVerifier { agentId, invocationId ->
        val hub = environmentBridge.currentHub() ?: return@AgentInvocationVerifier false
        val liveness = CloudAgentCliHostLiveness(
            database, hub, sessions.turnStore, acpBridgeRegistry, environmentBridge.currentTerminalStore(),
        )
        hub.agentCliRegistry.hasLiveInvocation(agentId, invocationId, liveness)
    }
    val agentSql = PostgresBackendAgentSqlService(
        database = database,
        dispatcher = dispatcher,
    )
    val unifiedSessionCatalogNonce: Flow<Long> = flow {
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

    fun ensureAdmission() {
        if (stopping || !persistenceScope.isActive) throw BackendStopping()
        checkAdmission()
    }

    fun startScheduleRunner() {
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

    suspend fun shutdownSessions(): Unit = withContext(NonCancellable) {
        val schedJob = synchronized(schedulerStartLock) {
            stopping = true
            scheduleRunnerJob?.also { it.cancel() }
        }
        schedJob?.cancelJobAndJoin()
    }

    suspend fun closeAndDrain(): Unit = withContext(NonCancellable) {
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
                firstError?.let { throw it }
                Unit
            }.also { drainResult = it }
            result.getOrThrow()
        }
    }
}
