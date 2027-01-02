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
import io.github.stream29.kodex.agentstorage.postgres.PostgresTransactionIsolation
import io.github.stream29.kodex.agentstorage.postgres.isPrimaryStorageHandoff
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.JobKind
import io.github.stream29.kodex.scheduler.contract.SchedulerEngine
import io.github.stream29.kodex.scheduler.postgres.PgTransactionRunner
import io.github.stream29.kodex.scheduler.postgres.SchedulerDiagnostic
import io.github.stream29.kodex.scheduler.postgres.postgresScheduler
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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

/**
 * A standalone owner closes its own hint and projection write sink bindings on drain.
 * An assembly lends [sharedHints] and [sharedProjectionWriteSink].
 */
public suspend fun openCloudStorage(
    persistenceScope: CoroutineScope,
    database: PostgresDatabase,
    turnStore: TurnStore,
    clock: Clock,
    runtimeFactory: AgentRuntimeFactory?,
    checkAdmission: () -> Unit,
    redis: SharedRedisClient?,
    environments: () -> List<EnvironmentDescriptor>,
    acpClientConfigService: AcpClientConfigService,
    acpUsage: AcpAccountUsageStore,
    acpBridges: AcpBridgeRegistry,
    sharedHints: CloudCommitHints? = null,
    namespace: String = "",
    sharedProjectionWriteSink: AutoCloseable? = null,
    onStorageHandoff: () -> Unit = {},
): CloudStorage {
    val dispatcher = database.ioDispatcher
    var owned: CloudCommitHints? = null
    var ownedProjectionSink: AutoCloseable? = null
    var openedSessions: PostgresKodexSessionRepository? = null
    var openedSchedules: PostgresScheduleStore? = null
    var openedCatalog: PostgresUnifiedSessionCatalog? = null
    try {
        requireKodexPostgresSchema(database)
        if (sharedProjectionWriteSink != null) {
            require(areCloudProjectionWriteSinksBound(database)) {
                "Shared projection write sink handle is not bound to PostgresProjectionWriteSink and PostgresScheduleProjectionWriteSink for PostgresDatabase(schema=${database.schema})."
            }
        } else {
            ownedProjectionSink = bindCloudProjectionWriteSinks(database)
        }
        val hints = sharedHints ?: bindCloudCommitHints(
            database, redis, namespace, runsWorker = runtimeFactory != null, runsApi = true,
        ).also { owned = it }
        require(hints.database === database)
        val refresh = SessionGroupNonces(redis)
        lateinit var catalog: PostgresUnifiedSessionCatalog
        val sessions = persistenceScope.PostgresKodexSessionRepository(
            database = database,
            turnStore = turnStore,
            clock = clock,
            // The session repository shares its read/write model with execution. API processes
            // never call newRuntime; fail closed if a future caller crosses that boundary.
            runtimeFactory = runtimeFactory ?: AgentRuntimeFactory { _, _, _, _ ->
                error("Turn execution is unavailable on a query-only cloud backend.")
            },
            dispatcher = dispatcher,
            catalogNotifier = refresh,
            onDeleteInTransaction = { _, _ -> {} },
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
        ).also { openedSessions = it }
        val schedules = PostgresScheduleStore(
            scope = persistenceScope,
            database = database,
            dispatcher = dispatcher,
            requireAccess = {
                persistenceScope.ensureActive()
                checkAdmission()
            },
            scheduleWakeups = hints.scheduleWakeups,
        ).also { openedSchedules = it }
        catalog = PostgresUnifiedSessionCatalog(
            database = database,
            dispatcher = dispatcher,
            sessions = sessions,
            environments = environments,
        ).also { openedCatalog = it }

        val scheduleService = ScheduleService(
            store = schedules,
            targetGuard = PostgresScheduleTargetGuard(database, dispatcher, checkAdmission),
            wakeup = PostgresScheduleWakeupPort(),
            managedCatalog = object : ManagedScheduleCatalogPort {
                override suspend fun listAll(): List<ManagedScheduleEntry> = catalog.managedSchedules()
                override suspend fun listSummaries(): List<ScheduleSummary> = catalog.scheduleSummaries()
            },
            checkAdmission = checkAdmission,
        )
        val schedulerHandoffClosed = AtomicBoolean(false)
        val handleSchedulerHandoff: () -> Unit = {
            schedulerHandoffClosed.set(true)
            runCatching { onStorageHandoff() }
        }
        val schedulerEngine = if (runtimeFactory == null) null else postgresScheduler(
            transactions = object : PgTransactionRunner {
                override suspend fun <R> write(block: JdbcTransaction.() -> R): R =
                    database.suspendTransactionRetryingDrift(
                        dispatcher = dispatcher,
                        isolationSql = PostgresTransactionIsolation.ReadCommitted.sqlClause,
                        block = block,
                    )

                override suspend fun <R> read(block: JdbcTransaction.() -> R): R =
                    database.suspendTransaction(
                        isolation = PostgresTransactionIsolation.ReadCommittedReadOnly,
                        dispatcher = dispatcher,
                        block = block,
                    )

                override fun isStorageHandoff(error: Throwable): Boolean =
                    error is StorageHandoff || isPrimaryStorageHandoff(error)
            },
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
            externalWakeups = hints.schedulerWakeups,
            onStorageHandoff = handleSchedulerHandoff,
        ) {
            bindDynamicEventJobs()
            bindScheduleJob(service = scheduleService)
            bindDomainSettler(
                kind = JobKind.ScheduleFire,
                settler = scheduleFireDomainSettler(database),
            )
        }
        return CloudStorage(
            persistenceScope = persistenceScope,
            database = database,
            sessions = sessions,
            schedules = schedules,
            scheduleService = scheduleService,
            catalog = catalog,
            hints = hints,
            ownsHints = owned != null,
            schedulerEngine = schedulerEngine,
            checkAdmission = checkAdmission,
            dispatcher = dispatcher,
            acpClientConfigService = acpClientConfigService,
            acpAccountUsageStore = acpUsage,
            refresh = refresh,
            ownedProjectionSink = ownedProjectionSink,
            schedulerHandoffClosed = schedulerHandoffClosed,
            onStorageHandoff = handleSchedulerHandoff,
        )
    } catch (failure: Throwable) {
        closeBackendResources(
            failure,
            { openedCatalog?.closeAndJoin() },
            { openedSchedules?.closeAndJoin() },
            { openedSessions?.closeAndJoin() },
            { acpUsage.close() },
            { persistenceScope.cancelAndJoin() },
            { owned?.closeAndJoin() },
            { ownedProjectionSink?.close() },
        )
        throw failure
    }
}

public class CloudStorage internal constructor(
    private val persistenceScope: CoroutineScope,
    private val database: PostgresDatabase,
    public val sessions: PostgresKodexSessionRepository,
    private val schedules: PostgresScheduleStore,
    public val scheduleService: ScheduleService,
    public val catalog: PostgresUnifiedSessionCatalog,
    public val hints: CloudCommitHints,
    private val ownsHints: Boolean,
    private val schedulerEngine: SchedulerEngine?,
    private val checkAdmission: () -> Unit,
    private val dispatcher: CoroutineDispatcher,
    private val acpClientConfigService: AcpClientConfigService,
    private val acpAccountUsageStore: AcpAccountUsageStore,
    private val refresh: SessionGroupNonces,
    ownedProjectionSink: AutoCloseable? = null,
    private val schedulerHandoffClosed: AtomicBoolean = AtomicBoolean(false),
    private val onStorageHandoff: () -> Unit = {},
) {
    private val projectionWriteSinkHandle: AtomicReference<AutoCloseable?> = AtomicReference(ownedProjectionSink)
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
        hints.acpConfigWakeups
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

    public fun ensureAdmission() {
        if (stopping || !persistenceScope.isActive) throw BackendStopping()
        checkAdmission()
    }

    /**
     * Publishes the new head and refresh after an out-of-repository turn seal withdrew
     * uncommitted ACP native asks. Lost notifications only trigger re-read refreshes.
     */
    public suspend fun notifyTurnAskWithdrawn(agentId: AgentId, head: TimelineHead) {
        try {
            sessions.turnStore.publishHead(agentId, head)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (handoff: StorageHandoff) {
            throw handoff
        } catch (failure: Exception) {
            persistenceLogger.warn(failure) {
                "Could not publish withdrawn-ask head $head for Agent ${agentId.value}."
            }
        }
        try {
            refresh.publishChange()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (handoff: StorageHandoff) {
            throw handoff
        } catch (failure: Exception) {
            persistenceLogger.warn(failure) {
                "Could not publish catalog refresh after ACP ask withdrawal for Agent ${agentId.value}."
            }
        }
    }

    /** Returned as a post-commit effect by member removal. Never skip local refresh or agent cleanup. */
    public suspend fun refreshAfterMemberRemoval() {
        try {
            refresh.publishChange()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (handoff: StorageHandoff) {
            throw handoff
        } catch (failure: Exception) {
            persistenceLogger.warn(failure) { "Could not publish catalog refresh after member removal." }
        }
    }

    public fun beginScheduleDrain() {
        synchronized(schedulerStartLock) {
            schedulerHandoffClosed.set(true)
        }
    }

    public fun startScheduleRunner() {
        synchronized(schedulerStartLock) {
            if (stopping || schedulerHandoffClosed.get() || scheduleRunnerJob != null) return
            val engine = checkNotNull(schedulerEngine) { "Cannot start a scheduler on a query-only cloud backend." }
            scheduleRunnerJob = persistenceScope.launch(CoroutineName("cloud-l0-scheduler")) {
                try {
                    if (stopping || schedulerHandoffClosed.get()) return@launch
                    database.suspendTransaction(dispatcher) {
                        ensureCollectEventsJobScheduled()
                    }
                    if (stopping || schedulerHandoffClosed.get()) return@launch
                    engine.run()
                    if (!stopping && !schedulerHandoffClosed.get()) error("Cloud scheduler exited unexpectedly.")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: StorageHandoff) {
                    schedulerHandoffClosed.set(true)
                    runCatching { onStorageHandoff() }
                } catch (failure: Throwable) {
                    if (!stopping && !schedulerHandoffClosed.get()) {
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
                stopping = true
                closeBackendResources(
                    null,
                    { shutdownSessions() },
                    { acpCatalogInvalidationJob.cancelJobAndJoin() },
                    { schedules.closeAndJoin() },
                    { catalog.closeAndJoin() },
                    { sessions.closeAndJoin() },
                    { acpAccountUsageStore.close() },
                    { persistenceScope.cancelAndJoin() },
                    { if (ownsHints) hints.closeAndJoin() },
                    { projectionWriteSinkHandle.getAndSet(null)?.close() },
                )
            }.also { drainResult = it }
            result.getOrThrow()
        }
    }
}
