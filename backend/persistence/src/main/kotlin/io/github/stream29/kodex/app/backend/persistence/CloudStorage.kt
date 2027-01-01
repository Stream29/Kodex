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
import io.github.stream29.kodex.agentstorage.postgres.PostgresErrorKind
import io.github.stream29.kodex.agentstorage.postgres.PostgresFailure
import io.github.stream29.kodex.agentstorage.postgres.isPrimaryStorageHandoff
import io.github.stream29.kodex.utils.coroutines.StorageHandoff
import io.github.stream29.kodex.agentturn.redis.RedisTurnStoreHandle
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogInvalidation
import io.github.stream29.kodex.app.sessioncatalog.contract.MaxCatalogHintKeys
import io.github.stream29.kodex.app.sessioncatalog.contract.mergePendingCatalogInvalidation
import io.github.stream29.kodex.agentstorage.postgres.CatalogHintKeys
import io.github.stream29.kodex.scheduler.postgres.BoundedKeyHints
import io.github.stream29.kodex.scheduler.postgres.MaxBoundedHintKeys
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.eventbus.postgres.*
import io.github.stream29.kodex.identity.ResourceOwner
import io.github.stream29.kodex.identity.TenantId
import io.github.stream29.kodex.identity.UserContext
import io.github.stream29.kodex.identity.UserId
import io.github.stream29.kodex.identity.currentUser
import io.github.stream29.kodex.identity.isVisibleTo
import io.github.stream29.kodex.identity.userContextElement
import io.github.stream29.kodex.scheduler.contract.EngineOptions
import io.github.stream29.kodex.scheduler.contract.SchedulerEngine
import io.github.stream29.kodex.scheduler.postgres.PgTransactionRunner
import io.github.stream29.kodex.scheduler.postgres.SchedulerDiagnostic
import io.github.stream29.kodex.scheduler.postgres.beginDrain
import io.github.stream29.kodex.scheduler.postgres.isRunning
import io.github.stream29.kodex.scheduler.postgres.postgresScheduler
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin as cancelJobAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

private val persistenceLogger = KotlinLogging.logger {}

private val DefaultSchedulerEngineOptions: EngineOptions = EngineOptions(
    capacity = 16,
    lease = 30.seconds,
    heartbeat = 10.seconds,
    rescan = 2.seconds,
)

/** A standalone owner closes its own hint binding on drain. An assembly lends [sharedHints]. */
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
    sharedHints: CloudCommitHints? = null,
    namespace: String = "",
    onStorageHandoff: () -> Unit = {},
): CloudStorage {
    val dispatcher = database.ioDispatcher
    var owned: CloudCommitHints? = null
    var openedSessions: PostgresKodexSessionRepository? = null
    var openedSchedules: PostgresScheduleStore? = null
    var openedCatalog: PostgresUnifiedSessionCatalog? = null
    try {
        requireKodexPostgresSchema(database)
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
            onDeleteInTransaction = { _, _ ->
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
        val schedulerEngine = if (runtimeFactory == null) null else postgresScheduler(
            transactions = object : PgTransactionRunner {
                override suspend fun <R> write(block: JdbcTransaction.() -> R): R =
                    database.suspendTransactionRetryingDrift(dispatcher, block = block)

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
            onStorageHandoff = onStorageHandoff,
        ) {
            bindDynamicEventJobs()
            bindScheduleJob(service = scheduleService)
        }
        return CloudStorage(
            persistenceScope = persistenceScope,
            database = database,
            turnStore = turnStore,
            sessions = sessions,
            schedules = schedules,
            scheduleService = scheduleService,
            catalog = catalog,
            hints = hints,
            ownsHints = owned != null,
            schedulerEngine = schedulerEngine,
            checkAdmission = checkAdmission,
            dispatcher = dispatcher,
            environments = environments,
            environmentChanges = environmentChanges,
            acpClientConfigService = acpClientConfigService,
            acpAccountUsageStore = acpUsage,
            refresh = refresh,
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
        )
        throw failure
    }
}

public class CloudStorage internal constructor(
    private val persistenceScope: CoroutineScope,
    private val database: PostgresDatabase,
    private val turnStore: TurnStore,
    public val sessions: PostgresKodexSessionRepository,
    private val schedules: PostgresScheduleStore,
    public val scheduleService: ScheduleService,
    public val catalog: PostgresUnifiedSessionCatalog,
    public val hints: CloudCommitHints,
    private val ownsHints: Boolean,
    private val schedulerEngine: SchedulerEngine?,
    private val checkAdmission: () -> Unit,
    private val dispatcher: CoroutineDispatcher,
    private val environments: () -> List<EnvironmentDescriptor>,
    private val environmentChanges: Flow<List<EnvironmentDescriptor>>,
    private val acpClientConfigService: AcpClientConfigService,
    private val acpAccountUsageStore: AcpAccountUsageStore,
    private val refresh: SessionGroupNonces,
    private val minSampleInterval: Duration = DefaultMinCatalogSampleInterval,
    private val calibrationInterval: Duration = DefaultCatalogCalibrationInterval,
    private val sampleTimeout: Duration = DefaultCatalogSampleTimeout,
) {
    private data class OwnerKey(val tenantId: TenantId, val userId: UserId)

    private sealed interface ObserverState {
        data object Initializing : ObserverState
        data class Ready(val generation: Long) : ObserverState
        data object Deleted : ObserverState
        data class Failed(val cause: Throwable) : ObserverState
    }

    private object OwnerDeletedSignal : CancellationException("Catalog owner no longer exists.")

    private class OwnerObserver(
        val key: OwnerKey,
        var refCount: Int,
    ) {
        val state = MutableStateFlow<ObserverState>(ObserverState.Initializing)
        val finished = CompletableDeferred<Unit>()
        var closing: Boolean = false
        var job: Job? = null
    }

    private val observerLock = Any()
    private val observers = HashMap<OwnerKey, OwnerObserver>()
    private val liveObservers = HashSet<OwnerObserver>()
    private val scopeLock = Any()
    private val scopeObservers = HashMap<CatalogOwnerKey, ScopeObserver>()
    private val liveScopeObservers = HashSet<ScopeObserver>()
    private var scopeCoordinatorJob: Job? = null
    private var scopeCoordinatorReady: Boolean = false
    private val schedulerStartLock = Any()
    private val drainMutex = Mutex()
    private var drainResult: Result<Unit>? = null

    @Volatile
    private var stopping: Boolean = false
    @Volatile
    private var schedulerDraining: Boolean = false
    @Volatile
    private var schedulerInitialized: Boolean = false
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
    public val unifiedSessionCatalogNonce: Flow<Long> = flow {
        emitAll(observeOwnerCatalog(currentUser()))
    }

    /**
     * Shares one bounded serial producer per `(tenantId, userId)` across all collectors in this process.
     * Each collector receives a per-connection sequence starting at `1`; late joiners atomically observe
     * the latest valid generation and continue receiving subsequent changes.
     */
    public fun observeOwnerCatalog(owner: UserContext): Flow<Long> = flow {
        val observer = acquireObserver(owner)
        try {
            var connectionSeq = 0L
            var lastSeenGen = 0L
            try {
                observer.state.collect { st ->
                    when (st) {
                        ObserverState.Initializing -> Unit
                        is ObserverState.Ready -> {
                            if (st.generation != lastSeenGen) {
                                lastSeenGen = st.generation
                                emit(++connectionSeq)
                            }
                        }
                        ObserverState.Deleted -> throw OwnerDeletedSignal
                        is ObserverState.Failed -> throw st.cause
                    }
                }
            } catch (_: OwnerDeletedSignal) {
                // Identity invalidated: end this stream cleanly.
            }
        } finally {
            withContext(NonCancellable) {
                releaseObserver(observer)
            }
        }
    }

    private suspend fun acquireObserver(owner: UserContext): OwnerObserver {
        val key = OwnerKey(owner.tenantId, owner.userId)
        while (true) {
            val waitFor = synchronized(observerLock) {
                if (stopping || !persistenceScope.isActive) throw BackendStopping()
                val existing = observers[key]
                when {
                    existing != null && !existing.closing -> {
                        existing.refCount++
                        return existing
                    }
                    existing != null -> existing.finished
                    else -> {
                        val created = OwnerObserver(key, refCount = 1)
                        observers[key] = created
                        liveObservers.add(created)
                        created.job = persistenceScope.launch(
                            userContextElement(owner) +
                                CoroutineName("cloud-catalog-observer-${owner.tenantId.value}-${owner.userId.value}"),
                        ) {
                            runOwnerObserver(created, owner)
                        }
                        return created
                    }
                }
            }
            waitFor.await()
        }
    }

    private suspend fun releaseObserver(observer: OwnerObserver) {
        val jobToJoin = synchronized(observerLock) {
            observer.refCount--
            if (observer.refCount <= 0 && !observer.closing) {
                observer.closing = true
                observer.job
            } else {
                null
            }
        }
        if (jobToJoin != null) {
            jobToJoin.cancelJobAndJoin()
            synchronized(observerLock) {
                if (observers[observer.key] === observer) observers.remove(observer.key)
                liveObservers.remove(observer)
            }
            observer.finished.complete(Unit)
        }
    }

    private suspend fun stopAllObservers() {
        val snapshot = synchronized(observerLock) {
            stopping = true
            liveObservers.onEach { it.closing = true }.toList()
        }
        for (observer in snapshot) {
            observer.job?.cancel()
            observer.state.compareAndSet(ObserverState.Initializing, ObserverState.Failed(BackendStopping()))
        }
        for (observer in snapshot) {
            observer.finished.await()
            observer.job?.join()
        }
        val scopeSnapshot = synchronized(scopeLock) {
            stopping = true
            liveScopeObservers.onEach { it.closing = true }.toList()
        }
        val coordJob = synchronized(scopeLock) {
            scopeCoordinatorReady = false
            scopeCoordinatorJob.also { scopeCoordinatorJob = null }
        }
        coordJob?.cancelJobAndJoin()
        for (scopeObs in scopeSnapshot) {
            scopeObs.job?.cancel()
            scopeObs.failAll(BackendStopping())
        }
        for (scopeObs in scopeSnapshot) {
            scopeObs.finished.await()
            scopeObs.job?.join()
        }
    }

    // --- Scoped Catalog Invalidation Stream (G146) ---

    private class ScopeCollectorQueue {
        private var sendReady = false
        private var pendingChanged: CatalogInvalidation.Changed? = null
        private var pendingCalibrate = false
        private var pendingResync = false
        private var deleted = false
        private var failure: Throwable? = null
        val wake = Channel<Unit>(Channel.CONFLATED)

        fun enqueueReady() {
            synchronized(this) { sendReady = true }
            wake.trySend(Unit)
        }

        fun enqueue(event: CatalogInvalidation) {
            synchronized(this) {
                when (event) {
                    CatalogInvalidation.Ready -> sendReady = true
                    CatalogInvalidation.Calibrate -> pendingCalibrate = true
                    CatalogInvalidation.ResyncAll -> {
                        pendingChanged = null
                        pendingResync = true
                    }
                    is CatalogInvalidation.Changed -> {
                        if (!pendingResync && !event.isEmpty) {
                            when (val merged = mergePendingCatalogInvalidation(pendingChanged, event, MaxCatalogHintKeys)) {
                                CatalogInvalidation.ResyncAll -> {
                                    pendingChanged = null
                                    pendingResync = true
                                }
                                is CatalogInvalidation.Changed -> pendingChanged = merged
                                else -> Unit
                            }
                        }
                    }
                }
            }
            wake.trySend(Unit)
        }

        fun markDeleted() {
            synchronized(this) { deleted = true }
            wake.trySend(Unit)
        }

        fun fail(cause: Throwable) {
            synchronized(this) { failure = cause }
            wake.trySend(Unit)
        }

        /** Drains in causal order: Ready -> ResyncAll/Changed -> Calibrate -> terminal. */
        fun drain(): Pair<List<CatalogInvalidation>, Pair<Boolean, Throwable?>> = synchronized(this) {
            val out = ArrayList<CatalogInvalidation>(3)
            if (sendReady) {
                sendReady = false
                out.add(CatalogInvalidation.Ready)
            }
            if (pendingResync) {
                pendingResync = false
                pendingChanged = null
                out.add(CatalogInvalidation.ResyncAll)
            } else {
                pendingChanged?.let {
                    pendingChanged = null
                    out.add(it)
                }
            }
            if (pendingCalibrate) {
                pendingCalibrate = false
                out.add(CatalogInvalidation.Calibrate)
            }
            out to (deleted to failure)
        }

        fun close() { wake.close() }
    }

    private class ScopeObserver(
        val key: CatalogOwnerKey,
        val owner: UserContext,
    ) {
        val collectors = mutableSetOf<ScopeCollectorQueue>()
        val finished = CompletableDeferred<Unit>()
        @Volatile var isReady = false
        @Volatile var sawChangedSinceCalibration = false
        var pendingPreReady: CatalogInvalidation.Changed? = null
        var preReadyOverflow = false
        var terminalDeleted = false
        var terminalFailure: Throwable? = null
        var closing = false
        var job: Job? = null
        val coordinatorReady = CompletableDeferred<Unit>()

        fun markReady() {
            val (snapshot, preReady) = synchronized(this) {
                if (isReady || closing || terminalDeleted || terminalFailure != null) return
                isReady = true
                val pending = pendingPreReady
                pendingPreReady = null
                val preResync = preReadyOverflow
                preReadyOverflow = false
                val carry = when {
                    preResync -> CatalogInvalidation.ResyncAll
                    pending != null && !pending.isEmpty -> pending
                    else -> null
                }
                if (carry != null && carry.affectsCalibrationSnapshot()) {
                    sawChangedSinceCalibration = true
                }
                collectors.toList() to carry
            }
            snapshot.forEach { q ->
                q.enqueueReady()
                if (preReady != null) q.enqueue(preReady)
            }
        }

        fun emit(event: CatalogInvalidation) {
            val snapshot = synchronized(this) {
                if (closing || terminalDeleted || terminalFailure != null) return
                if (!isReady) {
                    when (event) {
                        CatalogInvalidation.ResyncAll -> {
                            pendingPreReady = null
                            preReadyOverflow = true
                        }
                        is CatalogInvalidation.Changed -> {
                            if (!preReadyOverflow && !event.isEmpty) {
                                when (val merged = mergePendingCatalogInvalidation(pendingPreReady, event, MaxCatalogHintKeys)) {
                                    CatalogInvalidation.ResyncAll -> {
                                        pendingPreReady = null
                                        preReadyOverflow = true
                                    }
                                    is CatalogInvalidation.Changed -> pendingPreReady = merged
                                    else -> Unit
                                }
                            }
                        }
                        else -> Unit
                    }
                    return
                }
                if (event.affectsCalibrationSnapshot()) {
                    sawChangedSinceCalibration = true
                }
                collectors.toList()
            }
            snapshot.forEach { it.enqueue(event) }
        }

        fun markDeleted() {
            val snapshot = synchronized(this) {
                terminalDeleted = true
                collectors.toList()
            }
            snapshot.forEach(ScopeCollectorQueue::markDeleted)
        }

        fun failAll(cause: Throwable) {
            val snapshot = synchronized(this) {
                if (terminalFailure == null) terminalFailure = cause
                collectors.toList()
            }
            snapshot.forEach { it.fail(cause) }
        }
    }

    /**
     * Shares one owner-filtered scoped invalidation producer per `(tenantId, userId)` in this
     * process. Only emits owner-verified IDs and scope flags; uses lossless bounded union queues
     * (never raw-delta `replay = 1`).
     */
    public fun observeOwnerCatalogInvalidations(owner: UserContext): Flow<CatalogInvalidation> = flow {
        val queue = ScopeCollectorQueue()
        val observer = attachScopeCollector(owner, queue)
        try {
            for (ignored in queue.wake) {
                val (events, terminal) = queue.drain()
                for (event in events) emit(event)
                val (isDeleted, failure) = terminal
                if (failure != null) throw failure
                if (isDeleted) return@flow
            }
        } finally {
            withContext(NonCancellable) {
                queue.close()
                detachScopeCollector(observer, queue)
            }
        }
    }

    private suspend fun attachScopeCollector(owner: UserContext, queue: ScopeCollectorQueue): ScopeObserver {
        val key = CatalogOwnerKey(owner.tenantId, owner.userId)
        while (true) {
            val waitFor = synchronized(scopeLock) {
                if (stopping || !persistenceScope.isActive) throw BackendStopping()
                val existing = scopeObservers[key]
                when {
                    existing != null && !existing.closing -> {
                        synchronized(existing) {
                            existing.collectors.add(queue)
                            when {
                                existing.terminalFailure != null -> queue.fail(existing.terminalFailure!!)
                                existing.terminalDeleted -> queue.markDeleted()
                                existing.isReady -> queue.enqueueReady()
                            }
                        }
                        return existing
                    }
                    existing != null -> existing.finished
                    else -> {
                        val created = ScopeObserver(key, owner)
                        synchronized(created) { created.collectors.add(queue) }
                        scopeObservers[key] = created
                        liveScopeObservers.add(created)
                        if (scopeCoordinatorJob == null) {
                            scopeCoordinatorReady = false
                            scopeCoordinatorJob = persistenceScope.launch(
                                CoroutineName("cloud-scope-coordinator"),
                            ) {
                                runScopeCoordinator()
                            }
                        } else if (scopeCoordinatorReady) {
                            created.coordinatorReady.complete(Unit)
                        }
                        created.job = persistenceScope.launch(
                            userContextElement(owner) +
                                CoroutineName("cloud-scope-observer-${owner.tenantId.value}-${owner.userId.value}"),
                        ) {
                            runScopeObserver(created, owner)
                        }
                        return created
                    }
                }
            }
            waitFor.await()
        }
    }

    private suspend fun detachScopeCollector(observer: ScopeObserver, queue: ScopeCollectorQueue) {
        val stopSelf: Job?
        val stopCoord: Job?
        synchronized(scopeLock) {
            val empty = synchronized(observer) {
                observer.collectors.remove(queue)
                observer.collectors.isEmpty()
            }
            if (empty && !observer.closing) {
                observer.closing = true
                stopSelf = observer.job
                val allClosing = liveScopeObservers.all { it.closing }
                stopCoord = if (allClosing) {
                    scopeCoordinatorReady = false
                    scopeCoordinatorJob.also { scopeCoordinatorJob = null }
                } else null
            } else {
                stopSelf = null
                stopCoord = null
            }
        }
        stopSelf?.cancelJobAndJoin()
        stopCoord?.cancelJobAndJoin()
        if (stopSelf != null) {
            synchronized(scopeLock) {
                if (scopeObservers[observer.key] === observer) scopeObservers.remove(observer.key)
                liveScopeObservers.remove(observer)
            }
            observer.finished.complete(Unit)
        }
    }

    private suspend fun runScopeCoordinator() {
        val accLock = Any()
        var pending = BoundedKeyHints(MaxBoundedHintKeys)
        val wake = Channel<Unit>(Channel.CONFLATED)
        val hintsConfirmed = CompletableDeferred<Unit>()
        val turnsConfirmed = CompletableDeferred<Unit>()
        val upstreamFailure = AtomicReference<Throwable?>(null)

        val hintsJob = persistenceScope.launch(CoroutineName("cloud-scope-hints")) {
            try {
                hints.subscribeCatalogHints().collect { batch ->
                    if (!hintsConfirmed.isCompleted) {
                        hintsConfirmed.complete(Unit)
                    } else {
                        synchronized(accLock) {
                            if (batch.overflow) pending.add(null)
                            else batch.keys.forEach(pending::add)
                        }
                        wake.trySend(Unit)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                upstreamFailure.compareAndSet(null, failure)
                hintsConfirmed.completeExceptionally(failure)
                wake.close(failure)
            }
        }
        val turnsJob = persistenceScope.launch(CoroutineName("cloud-scope-turns")) {
            try {
                turnStore.activeAgentIdInvalidations().collect { ids ->
                    if (!turnsConfirmed.isCompleted) {
                        turnsConfirmed.complete(Unit)
                    } else {
                        synchronized(accLock) {
                            if (ids == null) pending.add(null)
                            else ids.forEach { pending.add(CatalogHintKeys.turnAgent(it)) }
                        }
                        wake.trySend(Unit)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                upstreamFailure.compareAndSet(null, failure)
                turnsConfirmed.completeExceptionally(failure)
                wake.close(failure)
            }
        }
        try {
            hintsConfirmed.await()
            turnsConfirmed.await()
            val toWake = synchronized(scopeLock) {
                scopeCoordinatorReady = true
                liveScopeObservers.toList()
            }
            toWake.forEach { it.coordinatorReady.complete(Unit) }
            while (currentCoroutineContext().isActive) {
                upstreamFailure.get()?.let { throw it }
                val batch = synchronized(accLock) {
                    if (pending.isEmpty) null
                    else pending.also { pending = BoundedKeyHints(MaxBoundedHintKeys) }
                }
                if (batch == null) {
                    val sig = wake.receiveCatching()
                    if (sig.isClosed) {
                        throw upstreamFailure.get() ?: sig.exceptionOrNull()
                            ?: IllegalStateException("Scope invalidation source closed unexpectedly.")
                    }
                    continue
                }
                val activeSnapshot = synchronized(scopeLock) {
                    liveScopeObservers.filter { !it.closing }.associateBy { it.key }
                }
                if (activeSnapshot.isEmpty()) continue
                if (batch.overflow) {
                    activeSnapshot.values.forEach { it.emit(CatalogInvalidation.ResyncAll) }
                    continue
                }
                val resolution = try {
                    withTimeout(sampleTimeout) {
                        catalog.resolveCatalogHintBatch(batch.keys, activeSnapshot.keys)
                    }
                } catch (timeout: TimeoutCancellationException) {
                    currentCoroutineContext().ensureActive()
                    persistenceLogger.warn {
                        "Scoped catalog hint batch resolution timed out; requesting resync."
                    }
                    activeSnapshot.values.forEach { it.emit(CatalogInvalidation.ResyncAll) }
                    continue
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (handoff: StorageHandoff) {
                    throw handoff
                } catch (failure: Throwable) {
                    persistenceLogger.warn {
                        "Scoped catalog hint batch resolution failed (${failure::class.simpleName}); requesting resync."
                    }
                    activeSnapshot.values.forEach { it.emit(CatalogInvalidation.ResyncAll) }
                    continue
                }
                if (resolution.overflowAll) {
                    activeSnapshot.values.forEach { it.emit(CatalogInvalidation.ResyncAll) }
                    continue
                }
                for (deleted in resolution.deletedOwners) {
                    activeSnapshot[deleted]?.markDeleted()
                }
                for ((ownerKey, event) in resolution.changes) {
                    if (ownerKey !in resolution.deletedOwners) {
                        activeSnapshot[ownerKey]?.emit(event)
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            val observersToFail = synchronized(scopeLock) { liveScopeObservers.toList() }
            observersToFail.forEach {
                it.coordinatorReady.completeExceptionally(failure)
                it.failAll(failure)
            }
        } finally {
            withContext(NonCancellable) {
                hintsJob.cancelJobAndJoin()
                turnsJob.cancelJobAndJoin()
                wake.close()
                val myJob = currentCoroutineContext()[Job]
                synchronized(scopeLock) {
                    if (scopeCoordinatorJob === myJob) {
                        scopeCoordinatorJob = null
                        scopeCoordinatorReady = false
                    }
                }
            }
        }
    }

    private suspend fun sampleOwnerCatalogOnce(owner: UserContext): Result<OwnerCatalogSnapshot?> = try {
        withTimeout(sampleTimeout) {
            val activeCandidates = turnStore.listActiveAgents(null)
            val onlineEnvIds = environments().asSequence()
                .filter { it.status == EnvironmentStatus.Online }
                .map { it.environmentId.value }
                .toSet()
            Result.success(catalog.sampleOwnerCatalog(owner, activeCandidates, onlineEnvIds))
        }
    } catch (timeout: TimeoutCancellationException) {
        currentCoroutineContext().ensureActive()
        Result.failure(timeout)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        Result.failure(failure)
    }

    private suspend fun runScopeObserver(observer: ScopeObserver, owner: UserContext) {
        val envJob = persistenceScope.launch(
            userContextElement(owner) +
                CoroutineName("cloud-scope-env-${owner.tenantId.value}-${owner.userId.value}"),
        ) {
            var previous: Set<String>? = null
            environmentChanges
                .map { list ->
                    list.asSequence()
                        .filter { it.status == EnvironmentStatus.Online && it.owner.isVisibleToCatalogOwner(owner) }
                        .map { it.environmentId.value }
                        .toSet()
                }
                .distinctUntilChanged()
                .collect { current ->
                    val prev = previous
                    previous = current
                    if (prev == null) return@collect
                    val toggled = (prev - current) + (current - prev)
                    if (toggled.isEmpty()) return@collect
                    val change = try {
                        withTimeout(sampleTimeout) {
                            catalog.resolveEnvironmentVisibilityChange(observer.key, toggled)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (handoff: StorageHandoff) {
                        observer.failAll(handoff)
                        return@collect
                    } catch (_: Throwable) {
                        CatalogInvalidation.ResyncAll
                    }
                    if (change != null) observer.emit(change)
                }
        }
        try {
            // Wait if coordinator started before us or alongside us.
            val coordReady = synchronized(scopeLock) {
                if (scopeCoordinatorJob == null && !observer.closing) {
                    scopeCoordinatorReady = false
                    scopeCoordinatorJob = persistenceScope.launch(CoroutineName("cloud-scope-coordinator")) {
                        runScopeCoordinator()
                    }
                } else if (scopeCoordinatorReady) {
                    observer.coordinatorReady.complete(Unit)
                }
                observer.coordinatorReady
            }
            // Confirm upstream hint subscriptions BEFORE sampling baseline so the ready gap is closed.
            coordReady.await()
            var lastSnapshot: OwnerCatalogSnapshot? = null
            var failureAttempt = 0
            while (currentCoroutineContext().isActive && lastSnapshot == null) {
                val sample = sampleOwnerCatalogOnce(owner)
                if (sample.isSuccess) {
                    val snap = sample.getOrNull()
                    if (snap == null) {
                        observer.markDeleted()
                        return
                    }
                    lastSnapshot = snap
                } else {
                    val error = sample.exceptionOrNull()!!
                    if (isPermanentCatalogObservationFailure(error)) {
                        observer.failAll(error)
                        return
                    }
                    val exp = minOf(failureAttempt++, 6)
                    val upper = minOf(MaxCatalogBackoffMillis, InitialCatalogBackoffMillis shl exp)
                    delay(Random.nextLong((upper / 2).coerceAtLeast(1L), upper + 1L))
                }
            }
            observer.markReady()
            var nextCalibration = TimeSource.Monotonic.markNow() + calibrationInterval
            failureAttempt = 0
            while (currentCoroutineContext().isActive) {
                val remaining = -nextCalibration.elapsedNow()
                if (remaining > Duration.ZERO) delay(remaining)
                // Independent 15s cadence: never postponed by continuous Changed hints on any scope.
                nextCalibration = TimeSource.Monotonic.markNow() + calibrationInterval
                val sawChanged = observer.sawChangedSinceCalibration
                observer.sawChangedSinceCalibration = false
                val outcome = sampleOwnerCatalogOnce(owner)
                if (outcome.isSuccess) {
                    val snap = outcome.getOrNull()
                    if (snap == null) {
                        observer.markDeleted()
                        break
                    }
                    failureAttempt = 0
                    val drifted = snap != lastSnapshot
                    lastSnapshot = snap
                    if (drifted && !sawChanged) {
                        observer.emit(CatalogInvalidation.ResyncAll)
                    } else {
                        observer.emit(CatalogInvalidation.Calibrate)
                    }
                } else {
                    val error = outcome.exceptionOrNull()!!
                    if (isPermanentCatalogObservationFailure(error)) {
                        observer.failAll(error)
                        break
                    }
                    if (sawChanged) observer.sawChangedSinceCalibration = true
                    val exp = minOf(failureAttempt++, 6)
                    val upper = minOf(MaxCatalogBackoffMillis, InitialCatalogBackoffMillis shl exp)
                    delay(Random.nextLong((upper / 2).coerceAtLeast(1L), upper + 1L))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            observer.failAll(failure)
        } finally {
            withContext(NonCancellable) {
                envJob.cancelJobAndJoin()
                synchronized(scopeLock) {
                    observer.closing = true
                    if (scopeObservers[observer.key] === observer) scopeObservers.remove(observer.key)
                    liveScopeObservers.remove(observer)
                }
                observer.finished.complete(Unit)
            }
        }
    }

    private suspend fun runOwnerObserver(observer: OwnerObserver, owner: UserContext) {
        val wakeups = Channel<Unit>(Channel.CONFLATED)
        val ready = CompletableDeferred<Unit>()
        val upstreamFailure = AtomicReference<Throwable?>(null)
        var collector: Job? = null
        try {
            collector = persistenceScope.launch(
                userContextElement(owner) +
                    CoroutineName("cloud-catalog-observer-sources-${owner.tenantId.value}-${owner.userId.value}"),
            ) {
                try {
                    val envFlow = environmentChanges
                        .map { list ->
                            list.asSequence()
                                .filter { descriptor ->
                                    descriptor.status == EnvironmentStatus.Online &&
                                        descriptor.owner.isVisibleToCatalogOwner(owner)
                                }
                                .map { it.environmentId }
                                .toSet()
                        }
                        .distinctUntilChanged()
                    combine(
                        sessions.sessionCatalogNonce,
                        acpClientConfigService.streamCatalogNonce(),
                        schedules.changesNonce,
                        catalog.changesNonce,
                        envFlow,
                    ) { _, _, _, _, _ -> }
                        .collect {
                            ready.complete(Unit)
                            wakeups.trySend(Unit)
                        }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    upstreamFailure.set(failure)
                    ready.completeExceptionally(failure)
                    wakeups.close(failure)
                }
            }
            ready.await()
            var lastSnapshot: OwnerCatalogSnapshot? = null
            var lastEmitMark: TimeMark? = null
            var lastSampleStart: TimeMark? = null
            var generation = 0L
            var dirty = true
            var failureAttempt = 0
            while (currentCoroutineContext().isActive) {
                upstreamFailure.get()?.let { throw it }
                if (wakeups.tryReceive().isSuccess) dirty = true
                val calibrationElapsed = lastEmitMark != null && lastEmitMark.elapsedNow() >= calibrationInterval
                if (!dirty && !calibrationElapsed) {
                    val remaining = (calibrationInterval - checkNotNull(lastEmitMark).elapsedNow()).coerceAtLeast(Duration.ZERO)
                    val received = withTimeoutOrNull(remaining) { wakeups.receiveCatching() }
                    if (received != null) {
                        if (received.isClosed) {
                            throw upstreamFailure.get() ?: received.exceptionOrNull()
                                ?: IllegalStateException("Catalog invalidation source closed unexpectedly.")
                        }
                        dirty = true
                    }
                    continue
                }
                if (lastSampleStart != null) {
                    val sinceStart = lastSampleStart.elapsedNow()
                    if (sinceStart < minSampleInterval) {
                        delay(minSampleInterval - sinceStart)
                    }
                }
                // Consume dirty before reading; any signal arriving in flight leaves a buffered token for the tail read.
                dirty = false
                while (wakeups.tryReceive().isSuccess) {
                    // Drain already-coalesced wakeups prior to sampling.
                }
                lastSampleStart = TimeSource.Monotonic.markNow()
                val outcome = try {
                    withTimeout(sampleTimeout) {
                        val activeCandidates = turnStore.listActiveAgents(null)
                        val onlineEnvIds = environments()
                            .asSequence()
                            .filter { it.status == EnvironmentStatus.Online }
                            .map { it.environmentId.value }
                            .toSet()
                        Result.success(catalog.sampleOwnerCatalog(owner, activeCandidates, onlineEnvIds))
                    }
                } catch (timeout: TimeoutCancellationException) {
                    Result.failure(timeout)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    Result.failure(failure)
                }
                if (outcome.isSuccess) {
                    val snapshot = outcome.getOrNull()
                    if (snapshot == null) {
                        observer.state.value = ObserverState.Deleted
                        break
                    }
                    failureAttempt = 0
                    val changed = lastSnapshot == null || snapshot != lastSnapshot
                    val due = lastEmitMark == null || lastEmitMark.elapsedNow() >= calibrationInterval
                    if (changed || due) {
                        lastSnapshot = snapshot
                        lastEmitMark = TimeSource.Monotonic.markNow()
                        generation++
                        observer.state.value = ObserverState.Ready(generation)
                    }
                } else {
                    val error = outcome.exceptionOrNull()!!
                    if (isPermanentCatalogObservationFailure(error)) {
                        observer.state.value = ObserverState.Failed(error)
                        break
                    }
                    persistenceLogger.warn {
                        "Catalog observer sample failed transiently (${error::class.simpleName}); retrying with backoff."
                    }
                    // Keep dirty and existing calibration due state; never advance baseline on failure.
                    dirty = true
                    val exp = minOf(failureAttempt, 6)
                    val upper = minOf(MaxCatalogBackoffMillis, InitialCatalogBackoffMillis shl exp)
                    val lower = (upper / 2).coerceAtLeast(1L)
                    failureAttempt++
                    delay(Random.nextLong(lower, upper + 1L))
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            observer.state.value = ObserverState.Failed(failure)
        } finally {
            withContext(NonCancellable) {
                collector?.cancelJobAndJoin()
                synchronized(observerLock) {
                    observer.closing = true
                    if (observers[observer.key] === observer) observers.remove(observer.key)
                    liveObservers.remove(observer)
                }
                observer.finished.complete(Unit)
            }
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

    /** Returned as a post-commit effect by member removal. Never skip local refresh or agent cleanup. */
    public suspend fun refreshAfterMemberRemoval() {
        try {
            refresh.publishChange()
        } catch (failure: Exception) {
            persistenceLogger.warn(failure) { "Could not publish catalog refresh after member removal." }
        } finally {
            catalog.bumpChangesNonce()
        }
    }

    public val isSchedulerReady: Boolean
        get() = !stopping &&
            !schedulerDraining &&
            schedulerInitialized &&
            schedulerEngine?.isRunning() == true &&
            scheduleRunnerJob?.isActive == true &&
            !runnerFailure.isCompleted

    public fun startScheduleRunner() {
        synchronized(schedulerStartLock) {
            if (stopping || schedulerDraining || scheduleRunnerJob != null) return
            val engine = checkNotNull(schedulerEngine) { "Cannot start a scheduler on a query-only cloud backend." }
            scheduleRunnerJob = persistenceScope.launch(CoroutineName("cloud-l0-scheduler")) {
                try {
                    if (stopping || schedulerDraining) return@launch
                    database.suspendTransaction(dispatcher) {
                        ensureCollectEventsJobScheduled()
                    }
                    if (stopping || schedulerDraining) return@launch
                    schedulerInitialized = true
                    engine.run()
                    if (!stopping && !schedulerDraining) error("Cloud scheduler exited unexpectedly.")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    if (!stopping && !schedulerDraining) {
                        runnerFailure.complete(failure)
                    }
                    throw failure
                } finally {
                    schedulerInitialized = false
                }
            }
        }
    }

    /**
     * Signals the L0 PostgreSQL scheduler to stop new scans and claims without cancelling in-flight
     * claimed jobs, sharing [schedulerStartLock] to prevent late starts.
     */
    public fun beginScheduleDrain() {
        val engine = synchronized(schedulerStartLock) {
            schedulerDraining = true
            schedulerInitialized = false
            schedulerEngine
        }
        engine?.beginDrain()
    }

    /**
     * Begins scheduler drain and waits naturally for the already-claimed batch to finish heartbeats,
     * `PgEffect` commits, and final lease checks.
     */
    public suspend fun awaitScheduleDrain() {
        val (engine, schedJob) = synchronized(schedulerStartLock) {
            schedulerDraining = true
            schedulerInitialized = false
            schedulerEngine to scheduleRunnerJob
        }
        engine?.beginDrain()
        schedJob?.join()
    }

    public suspend fun shutdownSessions(): Unit = withContext(NonCancellable) {
        val (engine, schedJob) = synchronized(schedulerStartLock) {
            stopping = true
            schedulerDraining = true
            schedulerInitialized = false
            schedulerEngine to scheduleRunnerJob?.also { it.cancel() }
        }
        engine?.beginDrain()
        schedJob?.cancelJobAndJoin()
    }

    public suspend fun closeAndDrain(): Unit = withContext(NonCancellable) {
        drainMutex.withLock {
            val result = drainResult ?: runCatching {
                closeBackendResources(null,
                    { stopAllObservers() },
                    { shutdownSessions() }, { acpCatalogInvalidationJob.cancelJobAndJoin() }, { schedules.closeAndJoin() },
                    { catalog.closeAndJoin() }, { sessions.closeAndJoin() }, { acpAccountUsageStore.close() },
                    { persistenceScope.cancelAndJoin() },
                    { if (ownsHints) hints.closeAndJoin() },
                )
            }.also { drainResult = it }
            result.getOrThrow()
        }
    }
}

private val DefaultMinCatalogSampleInterval: Duration = 25.milliseconds
private val DefaultCatalogCalibrationInterval: Duration = 15.seconds
private val DefaultCatalogSampleTimeout: Duration = 10.seconds
private const val InitialCatalogBackoffMillis: Long = 200L
private const val MaxCatalogBackoffMillis: Long = 5_000L

private fun ResourceOwner?.isVisibleToCatalogOwner(owner: UserContext): Boolean =
    this != null && this != ResourceOwner.Platform && isVisibleTo(owner)

private fun CatalogInvalidation.affectsCalibrationSnapshot(): Boolean =
    this === CatalogInvalidation.ResyncAll ||
        (this is CatalogInvalidation.Changed && hasCatalogChange)

private fun isPermanentCatalogObservationFailure(error: Throwable): Boolean = when (error) {
    is CatalogOwnerMissingSlotsException, is BackendStopping, is StorageHandoff -> true
    is PostgresFailure -> error.kind in setOf(
        PostgresErrorKind.InsufficientPrivilege,
        PostgresErrorKind.SyntaxOrAccessError,
        PostgresErrorKind.CheckViolation,
        PostgresErrorKind.NotNullViolation,
        PostgresErrorKind.ForeignKeyViolation,
        PostgresErrorKind.DataException,
        PostgresErrorKind.UniqueViolation,
    )
    else -> false
}
