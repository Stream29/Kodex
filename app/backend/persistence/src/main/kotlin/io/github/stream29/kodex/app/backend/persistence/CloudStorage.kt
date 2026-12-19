@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.acp.backend.DefaultAcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.composition.KodexAgentDependencies
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentruntime.contract.TurnStreamPublisher
import io.github.stream29.kodex.agentschedule.ManagedScheduleCatalogPort
import io.github.stream29.kodex.agentschedule.ScheduleService
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleStore
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleTargetGuard
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleWakeupPort
import io.github.stream29.kodex.agentschedule.postgres.bindScheduleJob
import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentsession.postgres.SessionGroupNonces
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.eventbus.contract.defaultAcpControlEncoder
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.SchedulerEngine
import io.github.stream29.kodex.scheduler.postgres.PgTransactionRunner
import io.github.stream29.kodex.scheduler.postgres.SchedulerDiagnostic
import io.github.stream29.kodex.scheduler.postgres.postgresScheduler
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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

private val persistenceLogger = KotlinLogging.logger {}

private val DefaultSchedulerEngineOptions: EngineOptions = EngineOptions(
    capacity = 16,
    lease = 30.seconds,
    heartbeat = 10.seconds,
    rescan = 2.seconds,
)

public suspend fun openCloudStorage(
    persistenceScope: CoroutineScope,
    database: PostgresDatabase,
    effectiveDependencies: KodexAgentDependencies,
    checkAdmission: () -> Unit,
    dispatcher: CoroutineDispatcher,
    redis: SharedRedisClient?,
    environments: () -> List<EnvironmentDescriptor>,
    environmentChanges: Flow<List<EnvironmentDescriptor>>,
    acpClientConfigService: AcpClientConfigService,
    acpUsage: AcpAccountUsageStore,
    acpBridges: DefaultAcpBridgeRegistry,
    executionReconfigureHooks: ExecutionReconfigureHooks,
    streamPublisher: TurnStreamPublisher?,
): CloudStorage {
    val listenHub = PostgresListenHub(database = database, scope = persistenceScope)
    val refresh = SessionGroupNonces(redis)
    lateinit var schedules: PostgresScheduleStore
    val sessions = try {
        persistenceScope.PostgresKodexSessionRepository(
            database = database,
            dependencies = effectiveDependencies,
            dispatcher = dispatcher,
            catalogNotifier = refresh,
            acpBridgeRegistry = acpBridges,
            streamPublisher = streamPublisher,
            executionReconfigureHooks = executionReconfigureHooks,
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
        environments = environments,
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
        environmentChanges = environmentChanges,
        acpClientConfigService = acpClientConfigService,
        acpAccountUsageStore = acpUsage,
    )
}

public class CloudStorage internal constructor(
    private val persistenceScope: CoroutineScope,
    private val database: PostgresDatabase,
    public val sessions: PostgresKodexSessionRepository,
    private val schedules: PostgresScheduleStore,
    public val scheduleService: ScheduleService,
    public val catalog: PostgresUnifiedSessionCatalog,
    public val listenHub: PostgresListenHub,
    public val schedulerDeadLetters: SharedFlow<SchedulerDiagnostic.DeadLettered>,
    private val schedulerEngine: SchedulerEngine,
    private val checkAdmission: () -> Unit,
    private val dispatcher: CoroutineDispatcher,
    environmentChanges: Flow<List<EnvironmentDescriptor>>,
    acpClientConfigService: AcpClientConfigService,
    private val acpAccountUsageStore: AcpAccountUsageStore,
) {
    private val schedulerStartLock = Any()
    private val drainMutex = Mutex()
    private var drainResult: Result<Unit>? = null

    @Volatile
    private var stopping: Boolean = false
    private var scheduleRunnerJob: Job? = null

    public val runnerFailure: CompletableDeferred<Throwable> = CompletableDeferred()
    public val agentSql: PostgresBackendAgentSqlService = PostgresBackendAgentSqlService(
        database = database,
        dispatcher = dispatcher,
    )
    public val unifiedSessionCatalogNonce: Flow<Long> = flow {
        var nonce = 0L
        combine(
            sessions.sessionCatalogNonce,
            acpClientConfigService.streamCatalogNonce(),
            schedules.changesNonce,
            catalog.changesNonce,
            environmentChanges.map { environments ->
                environments.filter { it.status == EnvironmentStatus.Online }.map { it.environmentId }.toSet()
            }.distinctUntilChanged(),
        ) { _, _, _, _, _ -> }
            .conflate()
            .collect {
                emit(++nonce)
                delay(25) // Bound refresh frequency but retain the last invalidation of a burst.
            }
    }

    public fun ensureAdmission() {
        if (stopping || !persistenceScope.isActive) throw BackendStopping()
        checkAdmission()
    }

    public fun startScheduleRunner() {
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

    public suspend fun shutdownSessions(): Unit = withContext(NonCancellable) {
        val schedJob = synchronized(schedulerStartLock) {
            stopping = true
            scheduleRunnerJob?.also { it.cancel() }
        }
        schedJob?.cancelJobAndJoin()
    }

    public suspend fun closeAndDrain(): Unit = withContext(NonCancellable) {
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
