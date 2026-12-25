@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.backend.persistence

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.agentruntime.contract.AcpBridgeRegistry
import io.github.stream29.kodex.agentruntime.contract.AgentRuntimeFactory
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentschedule.ManagedScheduleCatalogPort
import io.github.stream29.kodex.agentschedule.ScheduleService
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleSummary
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleStore
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleTargetGuard
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleWakeupPort
import io.github.stream29.kodex.agentschedule.postgres.bindScheduleJob
import io.github.stream29.kodex.agentsession.BackendStopping
import io.github.stream29.kodex.agentsession.closeBackendResources
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentsession.postgres.SessionGroupNonces
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.app.backend.persistence.schema.ManagedPrivateTables
import io.github.stream29.kodex.app.backend.persistence.schema.requireKodexPostgresSchema
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.SchedulerEngine
import io.github.stream29.kodex.scheduler.postgres.PgTransactionRunner
import io.github.stream29.kodex.scheduler.postgres.SchedulerDiagnostic
import io.github.stream29.kodex.scheduler.postgres.postgresScheduler
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin as cancelJobAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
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
    turnStore: TurnStore,
    clock: Clock,
    runtimeFactory: AgentRuntimeFactory?,
    checkAdmission: () -> Unit,
    redis: SharedRedisClient?,
    environments: () -> List<EnvironmentDescriptor>,
    environmentChanges: Flow<List<EnvironmentDescriptor>>,
    acpClientConfigService: AcpClientConfigService,
    acpUsage: AcpAccountUsageStore,
    acpBridges: AcpBridgeRegistry,
): CloudStorage {
    requireKodexPostgresSchema(database)
    val dispatcher = database.ioDispatcher
    val listenHub = PostgresListenHub(database = database, scope = persistenceScope)
    val refresh = SessionGroupNonces(redis)
    lateinit var catalog: PostgresUnifiedSessionCatalog
    val sessions = try {
        persistenceScope.PostgresKodexSessionRepository(
            database = database,
            turnStore = turnStore,
            clock = clock,
            // The session repository shares its read/write model with execution. API processes
            // never call newRuntime; fail closed if a future caller crosses that boundary.
            runtimeFactory = runtimeFactory ?: AgentRuntimeFactory { _, _, _, _, _ ->
                error("Turn execution is unavailable on a query-only cloud backend.")
            },
            dispatcher = dispatcher,
            catalogNotifier = refresh,
            publishCatalogOnDelete = false,
            onDeleteInTransaction = { tx, _ ->
                tx.pgNotifyChannel(sessionCatalogChannel(database.config.schema))
                suspend { catalog.bumpChangesNonce() }
            },
            onTreeDeleted = { agentIds ->
                for (agentId in agentIds) {
                    val retirement = try {
                        withTimeout(2.seconds) { acpBridges.captureRetirement(agentId) }
                    } catch (failure: Exception) {
                        persistenceLogger.warn(failure) { "Could not capture bridge for deleted Agent $agentId." }
                        null
                    }
                    try {
                        withTimeout(2.seconds) {
                            (turnStore as? RedisTurnStoreHandle)?.clearDeletedAgentWork(agentId)
                        }
                    } catch (failure: Exception) {
                        persistenceLogger.warn(failure) { "Watchdog must clear deleted Agent $agentId." }
                    }
                    try {
                        withTimeout(2.seconds) { retirement?.retire() }
                    } catch (failure: Exception) {
                        persistenceLogger.warn(failure) { "Could not close bridge for deleted Agent $agentId." }
                    }
                }
            },
        )
    } catch (failure: Throwable) {
        closeBackendResources(failure, { listenHub.closeAndJoin() }, { persistenceScope.cancelAndJoin() })
        throw failure
    }
    val schedules = try {
        PostgresScheduleStore(
            scope = persistenceScope,
            database = database,
            dispatcher = dispatcher,
            requireAccess = {
                persistenceScope.ensureActive()
                checkAdmission()
            },
            scheduleWakeups = merge(listenHub.scheduleWakeups, listenHub.schedulerDeadLetters),
        )
    } catch (failure: Throwable) {
        closeBackendResources(failure, { sessions.closeAndJoin() }, { listenHub.closeAndJoin() }, { persistenceScope.cancelAndJoin() })
        throw failure
    }
    try {
        catalog = PostgresUnifiedSessionCatalog(
            database = database,
            dispatcher = dispatcher,
            sessions = sessions,
            environments = environments,
            scope = persistenceScope,
            catalogWakeups = listenHub.catalogWakeups,
        )
    } catch (failure: Throwable) {
        closeBackendResources(
            failure,
            { schedules.closeAndJoin() },
            { sessions.closeAndJoin() },
            { listenHub.closeAndJoin() },
            { persistenceScope.cancelAndJoin() },
        )
        throw failure
    }

    val scheduleService = ScheduleService(
        store = schedules,
        targetGuard = PostgresScheduleTargetGuard(database, dispatcher, checkAdmission),
        wakeup = PostgresScheduleWakeupPort(database),
        managedCatalog = object : ManagedScheduleCatalogPort {
            override suspend fun listAll(): List<ManagedScheduleEntry> = catalog.managedSchedules()
            override suspend fun listSummaries(): List<ScheduleSummary> = catalog.scheduleSummaries()
        },
        checkAdmission = checkAdmission,
    )
    val schedulerEngine = if (runtimeFactory == null) null else postgresScheduler(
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
        bindDynamicEventJobs(database.schema)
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
        schedulerEngine = schedulerEngine,
        checkAdmission = checkAdmission,
        dispatcher = dispatcher,
        environmentChanges = environmentChanges,
        acpClientConfigService = acpClientConfigService,
        acpAccountUsageStore = acpUsage,
        refresh = refresh,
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
    private val schedulerEngine: SchedulerEngine?,
    private val checkAdmission: () -> Unit,
    private val dispatcher: CoroutineDispatcher,
    environmentChanges: Flow<List<EnvironmentDescriptor>>,
    acpClientConfigService: AcpClientConfigService,
    private val acpAccountUsageStore: AcpAccountUsageStore,
    private val refresh: SessionGroupNonces,
) {
    private val schedulerStartLock = Any()
    private val drainMutex = Mutex()
    private var drainResult: Result<Unit>? = null

    @Volatile
    private var stopping: Boolean = false
    private var scheduleRunnerJob: Job? = null
    private val acpCatalogInvalidationJob: Job = persistenceScope.launch(
        CoroutineName("cloud-acp-catalog-invalidation"),
        start = CoroutineStart.UNDISPATCHED,
    ) {
        listenHub.acpConfigWakeups
            .collect {
                acpClientConfigService.notifyCatalogChanged()
                delay(25)
            }
    }

    public val runnerFailure: CompletableDeferred<Throwable> = CompletableDeferred()
    public val agentSql: PostgresAgentSql = PostgresAgentSql(
        managedPrivateTables = ManagedPrivateTables,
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
            .map { catalog.ownerSnapshot() }
            .distinctUntilChanged()
            .collect {
                emit(++nonce)
                delay(25) // Bound refresh frequency but retain the last invalidation of a burst.
            }
    }

    public fun ensureAdmission() {
        if (stopping || !persistenceScope.isActive) throw BackendStopping()
        checkAdmission()
    }

    /**
     * Publishes the new head and catalog/subagent invalidations after an out-of-repository turn
     * seal withdrew uncommitted ACP native asks. Lost notifications only trigger re-read refreshes.
     */
    public suspend fun notifyTurnAskWithdrawn(agentId: AgentId, head: TimelineHead) {
        try {
            sessions.turnStore.publishHead(agentId, head)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            persistenceLogger.warn(failure) {
                "Could not publish withdrawn-ask head $head for Agent ${agentId.value}."
            }
        }
        try {
            refresh.publishChange()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            persistenceLogger.warn(failure) {
                "Could not publish catalog refresh after ACP ask withdrawal for Agent ${agentId.value}."
            }
        }
        catalog.bumpChangesNonce()
    }

    public fun startScheduleRunner() {
        synchronized(schedulerStartLock) {
            if (stopping || scheduleRunnerJob != null) return
            val engine = checkNotNull(schedulerEngine) { "Cannot start a scheduler on a query-only cloud backend." }
            scheduleRunnerJob = persistenceScope.launch(CoroutineName("cloud-l0-scheduler")) {
                try {
                    database.suspendTransaction(dispatcher) {
                        ensureCollectEventsJobScheduled()
                    }
                    engine.run()
                    if (!stopping) error("Cloud scheduler exited unexpectedly.")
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
                closeBackendResources(null,
                    { shutdownSessions() }, { acpCatalogInvalidationJob.cancelJobAndJoin() }, { listenHub.closeAndJoin() }, { schedules.closeAndJoin() },
                    { catalog.closeAndJoin() }, { sessions.closeAndJoin() }, { acpAccountUsageStore.close() },
                    { persistenceScope.cancelAndJoin() },
                )
            }.also { drainResult = it }
            result.getOrThrow()
        }
    }
}
