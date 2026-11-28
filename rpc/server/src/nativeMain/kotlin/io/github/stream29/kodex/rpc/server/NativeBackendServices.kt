@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agenteventbus.AgentNotificationSignal
import io.github.stream29.kodex.agentruntime.contract.PendingAwaitDeadline
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.nextCronTriggerAt
import io.github.stream29.kodex.agentschedule.sqlite.SqliteScheduleRepository
import io.github.stream29.kodex.agentsession.contract.DefaultKodexSessionTtl
import io.github.stream29.kodex.agentsession.contract.IndexedAgentStopEvent
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.sqlite.SqliteKodexSessionRepository
import io.github.stream29.kodex.agentsession.sqlite.openVerifiedKodexDatabase
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.cli.sessiontitle.OpenAiSessionTitleGenerator
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as Client
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.sqlite.SqliteConnection
import io.github.stream29.kodex.utils.stream.StreamService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CloseableCoroutineDispatcher
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.newSingleThreadContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

public actual suspend fun <R> withBackendServices(
    home: Path,
    codexHome: Path,
    agentsHome: Path,
    defaults: BackendSettings,
    createLoginClient: () -> LoginClient,
    createClient: (OpenAiAuthStore) -> Client,
    renewBackend: suspend () -> Unit,
    backendRenewalInterval: () -> Duration,
    checkAdmission: () -> Unit,
    requiresPreparedHome: Boolean,
    clock: Clock,
    broker: MqBroker,
    streamService: StreamService,
    block: suspend CoroutineScope.(BackendServices) -> R,
): R = withBackendServicesWithTitleGenerator(
    home = home,
    codexHome = codexHome,
    agentsHome = agentsHome,
    defaults = defaults,
    createLoginClient = createLoginClient,
    createClient = createClient,
    createTitleGenerator = { OpenAiSessionTitleGenerator(it) },
    renewBackend = renewBackend,
    backendRenewalInterval = backendRenewalInterval,
    checkAdmission = checkAdmission,
    requiresPreparedHome = requiresPreparedHome,
    clock = clock,
    broker = broker,
    streamService = streamService,
    block = block,
)

internal suspend fun <R> withBackendServicesWithTitleGenerator(
    home: Path,
    codexHome: Path,
    agentsHome: Path,
    defaults: BackendSettings = defaultBackendSettings(),
    createLoginClient: () -> LoginClient = { OpenAiLoginClient() },
    createClient: (OpenAiAuthStore) -> Client = { OpenAiClient(it) },
    createTitleGenerator: (Client) -> SessionTitleGenerator = { OpenAiSessionTitleGenerator(it) },
    renewBackend: suspend () -> Unit = {},
    backendRenewalInterval: () -> Duration = { 20.seconds },
    checkAdmission: () -> Unit = {},
    requiresPreparedHome: Boolean = false,
    clock: Clock = Clock.System,
    broker: MqBroker,
    streamService: StreamService,
    block: suspend CoroutineScope.(BackendServices) -> R,
): R = withBackendServicesCore(
    home = home,
    codexHome = codexHome,
    agentsHome = agentsHome,
    defaults = defaults,
    createLoginClient = createLoginClient,
    createClient = createClient,
    createTitleGenerator = createTitleGenerator,
    checkAdmission = checkAdmission,
    clock = clock,
    broker = broker,
    streamService = streamService,
    createPersistence = { owner, dependencies, activeBroker, admission ->
        val persistence = LazySqliteBackendPersistence(
            owner = owner,
            home = home,
            dependencies = dependencies,
            renewBackend = renewBackend,
            backendRenewalInterval = backendRenewalInterval,
            checkAdmission = admission,
            requiresPreparedHome = requiresPreparedHome,
            broker = activeBroker,
        )
        try {
            val existingDbMeta = SystemCoroutineFileSystem.metadataOrNull(Path(home, "kodex.db"))
            if (requiresPreparedHome || existingDbMeta != null && existingDbMeta.isRegularFile && existingDbMeta.size > 0L) {
                persistence.acquire(requireExternalAdmission = false)
            }
            persistence
        } catch (error: Throwable) {
            closeBackendResources(error, { persistence.closeAndDrain() })
            throw error
        }
    },
    block = block,
)

internal class LazySqliteBackendPersistence(
    owner: CoroutineScope,
    private val home: Path,
    private val dependencies: KodexAgentDependencies,
    private val renewBackend: suspend () -> Unit,
    private val backendRenewalInterval: () -> Duration,
    private val checkAdmission: () -> Unit,
    private val requiresPreparedHome: Boolean = false,
    private val sessionTtl: Duration = DefaultKodexSessionTtl,
    private val broker: MqBroker,
) : BackendPersistence {
    private val persistenceScope: CoroutineScope =
        CoroutineScope(owner.coroutineContext.minusKey(Job) + SupervisorJob())
    private val acquisitionMutex = Mutex()
    private val dbMutex = Mutex()
    private val drainMutex = Mutex()
    private var drainResult: Result<Unit>? = null

    @kotlin.concurrent.Volatile
    private var stopping = false
    private var acquiredDatabase: Pair<SqliteConnection, CloseableCoroutineDispatcher>? = null
    private var acquiredSessions: SqliteKodexSessionRepository? = null
    private var acquiredSchedules: SqliteScheduleRepository? = null
    private var scheduleRunnerJob: Job? = null
    private var awaitDeadlineRunnerJob: Job? = null
    override val runnerFailure: CompletableDeferred<Throwable> = CompletableDeferred()
    override val agentSql: BackendAgentSqlService = BackendAgentSql(Path(home, "kodex.db"))

    private val lazyEntries = MutableStateFlow<List<AgentId>>(emptyList())
    private val lazyOpenSessions = MutableStateFlow<Map<AgentId, KodexAgentSession>>(emptyMap())
    private val lazyAwaitDeadlines = MutableStateFlow<Map<AgentId, PendingAwaitDeadline>>(emptyMap())
    private val lazyNextTriggerAt = MutableStateFlow<Instant?>(null)

    override suspend fun createChild(
        parentAgentId: AgentId,
        expectedOwner: KodexAgentSession?,
    ): StoredAgent = acquire().first.createChild(parentAgentId, expectedOwner)

    override suspend fun discardUninitializedChild(agentId: AgentId): Boolean =
        acquire().first.discardUninitializedChild(agentId)

    override suspend fun markChildCompleted(agentId: AgentId): AgentId? =
        acquire().first.markChildCompleted(agentId)

    override val sessionGroupsNonce: Flow<Long> = flow {
        emitAll(acquire().first.sessionGroupsNonce)
    }

    override fun sessionGroupNonce(cwd: String?): Flow<Long> = flow {
        emitAll(acquire().first.sessionGroupNonce(cwd))
    }

    override suspend fun listSessionGroups(): List<BackendSessionGroupSummary> =
        acquire().first.listSessionGroups().map {
            BackendSessionGroupSummary(it.cwd, it.groupNonce, it.latestUpdatedAt, it.hasRunning, it.hasUnarchived)
        }

    override suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
    ): BackendSessionGroupPage {
        val page = acquire().first.listSessionsInGroup(cwd, includeArchived, limit)
        return BackendSessionGroupPage(page.groupNonce, page.entries, page.hiddenCount)
    }

    override suspend fun projectNotification(signal: AgentNotificationSignal): Notification? = when (signal) {
        is AgentNotificationSignal.AskUserCreated ->
            readNotificationDb { connection ->
                val payload = connection.query(
                    """SELECT c.payload_json FROM agent_commits AS c
                        JOIN agents AS a ON a.agent_id = c.agent_id
                        WHERE a.agent_id = ? AND a.root_agent_id = ? AND c.type = ?
                        ORDER BY c."index" DESC LIMIT 1""",
                    listOf(signal.agentId.value.toLong(), signal.rootAgentId.value.toLong(), AgentCommitType.AskUserSnapshot.wireName),
                ).singleOrNull()?.single() as? String ?: return@readNotificationDb null
                val snapshot = AgentCommitType.AskUserSnapshot.decodePayloadJson(payload) as AskUserSnapshot
                snapshot.entries.firstOrNull { it.askId == signal.askId }
                    ?.let { Notification.AskUserCreated(signal.rootAgentId, it, signal.agentId) }
            }
        is AgentNotificationSignal.StopAssistantMessage ->
            if (signal.commitIndex < 0) null
            else readNotificationDb { connection ->
                val row = connection.query(
                    """SELECT c.type, c.payload_json FROM agent_commits AS c
                        JOIN agents AS a ON a.agent_id = c.agent_id
                        WHERE a.agent_id = ? AND a.root_agent_id = ? AND c."index" = ? AND c.type IN (?, ?)
                        LIMIT 1""",
                    listOf(
                        signal.agentId.value.toLong(),
                        signal.rootAgentId.value.toLong(),
                        signal.commitIndex.toLong(),
                        AgentCommitType.AssistantMessageCommentary.wireName,
                        AgentCommitType.AssistantMessageFinal.wireName,
                    ),
                ).singleOrNull() ?: return@readNotificationDb null
                val message = AgentCommitType.fromWireName(row[0] as String).decodePayloadJson(row[1] as String)
                    as? StableAssistantMessage
                message?.let { Notification.Stop.AssistantMessage(signal.rootAgentId, it, signal.agentId) }
            }
        is AgentNotificationSignal.StopUnhandledError ->
            Notification.Stop.UnhandledError(signal.rootAgentId, signal.message, signal.agentId)
    }

    /** Look up durable payloads directly in one DB critical section without activating or renewing an Agent. */
    private suspend fun <T> readNotificationDb(read: (SqliteConnection) -> T?): T? {
        if (acquisitionMutex.withLock { acquiredDatabase == null && !stopping }) {
            try {
                acquire(requireExternalAdmission = false)
            } catch (error: IllegalStateException) {
                if (!stopping) throw error
            }
        }
        return acquisitionMutex.withLock {
            val (connection, dispatcher) = acquiredDatabase ?: return@withLock null
            dbMutex.withLock { withContext(dispatcher) { read(connection) } }
        }
    }

    override val sessionRepository: KodexSessionRepository = object : KodexSessionRepository {
        override val coroutineContext: CoroutineContext
            get() = persistenceScope.coroutineContext
        override val entries: StateFlow<List<AgentId>> = lazyEntries.asStateFlow()
        override val openSessions: StateFlow<Map<AgentId, KodexAgentSession>> = lazyOpenSessions.asStateFlow()
        override val pendingAwaitDeadlines: StateFlow<Map<AgentId, PendingAwaitDeadline>> = lazyAwaitDeadlines.asStateFlow()
        override val stopEvents: Flow<IndexedAgentStopEvent> = emptyFlow()

        override suspend fun list(): List<AgentId> = acquire().first.list()
        override suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> =
            acquire().first.listEntries(includeArchived)

        override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry =
            acquire().first.getEntry(rootAgentId)

        override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = acquire().first.getAgentRecord(agentId)

        override suspend fun openAgent(agentId: AgentId): KodexAgentSession? {
            val sessions = acquire().first
            return sessions.openAgent(agentId).also { lazyOpenSessions.value = sessions.openSessions.value }
        }

        override suspend fun openForAwaitDeadline(agentId: AgentId, expected: PendingAwaitDeadline): KodexAgentSession? {
            val sessions = acquire().first
            return sessions.openForAwaitDeadline(agentId, expected).also { lazyOpenSessions.value = sessions.openSessions.value }
        }

        override suspend fun create(): AgentId {
            val sessions = acquire().first
            return sessions.create().also { lazyEntries.value = sessions.entries.value }
        }

        override suspend fun createFork(sourceRootAgentId: AgentId): AgentId {
            val sessions = acquire().first
            return sessions.createFork(sourceRootAgentId).also { lazyEntries.value = sessions.entries.value }
        }

        override suspend fun createAgentFork(
            sourceAgentId: AgentId,
            expectedOwner: KodexAgentSession?,
            untilExclusive: Int?,
        ) = acquire().first.let { sessions ->
            sessions.createAgentFork(sourceAgentId, expectedOwner, untilExclusive).also {
                lazyEntries.value = sessions.entries.value
            }
        }

        override suspend fun open(rootAgentId: AgentId): KodexAgentSession {
            val sessions = acquire().first
            return sessions.open(rootAgentId).also { lazyOpenSessions.value = sessions.openSessions.value }
        }

        override suspend fun closeSession(rootAgentId: AgentId) {
            val sessions = acquisitionMutex.withLock { acquiredSessions } ?: return
            sessions.closeSession(rootAgentId)
            lazyOpenSessions.value = sessions.openSessions.value
        }

        override suspend fun closeAllSessions() {
            val sessions = acquisitionMutex.withLock { acquiredSessions } ?: return
            sessions.closeAllSessions()
            lazyOpenSessions.value = sessions.openSessions.value
        }

        override suspend fun delete(rootAgentId: AgentId) {
            val (sessions, schedules) = acquire()
            sessions.delete(rootAgentId)
            withContext(NonCancellable) {
                lazyEntries.value = sessions.entries.value
                lazyOpenSessions.value = sessions.openSessions.value
                lazyNextTriggerAt.value = schedules.nextTriggerAt.value
            }
        }
    }

    override val scheduleRepository: ScheduleRepository = object : ScheduleRepository {
        override val nextTriggerAt: StateFlow<Instant?> = lazyNextTriggerAt.asStateFlow()

        override suspend fun create(
            agentId: AgentId,
            triggerAt: Instant,
            cron: String?,
            description: String,
            createdAt: Instant,
        ): ScheduleRecord {
            val schedules = acquire().second
            return schedules.create(agentId, triggerAt, cron, description, createdAt).also {
                lazyNextTriggerAt.value = schedules.nextTriggerAt.value
            }
        }

        override suspend fun list(agentId: AgentId): List<ScheduleRecord> =
            acquire().second.list(agentId)

        override suspend fun listDue(now: Instant): List<ScheduleRecord> =
            acquire().second.listDue(now)

        override suspend fun advance(scheduleId: Long, nextTriggerAt: Instant): Boolean {
            val schedules = acquire().second
            return schedules.advance(scheduleId, nextTriggerAt).also {
                lazyNextTriggerAt.value = schedules.nextTriggerAt.value
            }
        }

        override suspend fun delete(scheduleId: Long): Boolean {
            val schedules = acquire().second
            return schedules.delete(scheduleId).also {
                lazyNextTriggerAt.value = schedules.nextTriggerAt.value
            }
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

    @OptIn(DelicateCoroutinesApi::class, ExperimentalCoroutinesApi::class)
    suspend fun acquire(
        requireExternalAdmission: Boolean = true,
    ): Pair<SqliteKodexSessionRepository, SqliteScheduleRepository> =
        acquisitionMutex.withLock {
            if (requireExternalAdmission) ensureAdmission() else ensureOpen()
            val existingSessions = acquiredSessions
            val existingSchedules = acquiredSchedules
            if (existingSessions != null && existingSchedules != null) {
                return@withLock existingSessions to existingSchedules
            }
            val dispatcher = newSingleThreadContext("Kodex.SqliteMain")
            val (resolvedHome, connection) = try {
                openVerifiedKodexDatabase(
                    home, SystemCoroutineFileSystem, allowFresh = !requiresPreparedHome, dispatcher = dispatcher,
                )
            } catch (error: Throwable) {
                closeBackendResources(error, { dispatcher.close() })
                throw error
            }
            try {
                lateinit var schedules: SqliteScheduleRepository
                val sessions = persistenceScope.SqliteKodexSessionRepository(
                    root = resolvedHome,
                    connection = connection,
                    mutex = dbMutex,
                    dispatcher = dispatcher,
                    dependencies = dependencies,
                    sessionTtl = sessionTtl,
                    onTurnActiveRenewal = renewBackend,
                    turnRenewalInterval = backendRenewalInterval,
                    onDeleteInTransaction = { sessionId ->
                        schedules.deleteForSessionInTransaction(sessionId)
                    },
                    broker = broker,
                )
                try {
                    schedules = persistenceScope.SqliteScheduleRepository(
                        connection = connection,
                        mutex = dbMutex,
                        broker = broker,
                        dispatcher = dispatcher,
                        requireAccess = { persistenceScope.ensureActive() },
                    )
                    currentCoroutineContext().ensureActive()
                    if (requireExternalAdmission) ensureAdmission() else ensureOpen()
                    lazyEntries.value = sessions.entries.value
                    lazyOpenSessions.value = sessions.openSessions.value
                    lazyAwaitDeadlines.value = sessions.pendingAwaitDeadlines.value
                    lazyNextTriggerAt.value = schedules.nextTriggerAt.value
                    persistenceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        sessions.entries.collect { lazyEntries.value = it }
                    }
                    persistenceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        sessions.openSessions.collect { lazyOpenSessions.value = it }
                    }
                    persistenceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        sessions.pendingAwaitDeadlines.collect { lazyAwaitDeadlines.value = it }
                    }
                    persistenceScope.launch(start = CoroutineStart.UNDISPATCHED) {
                        schedules.nextTriggerAt.collect { lazyNextTriggerAt.value = it }
                    }
                    acquiredDatabase = connection to dispatcher
                    acquiredSessions = sessions
                    acquiredSchedules = schedules
                    sessions to schedules
                } catch (error: Throwable) {
                    closeBackendResources(error, { sessions.closeAndJoin() })
                    throw error
                }
            } catch (error: Throwable) {
                closeBackendResources(
                    error,
                    { dbMutex.withLock { withContext(dispatcher) { connection.close() } } },
                    { dispatcher.close() },
                )
                throw error
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun startScheduleRunner(eventBus: AgentEventBus) {
        scheduleRunnerJob = persistenceScope.launchBackendRunner("schedule", { stopping }, runnerFailure) {
            runBackendRunnerLoop({ stopping }, { error ->
                BackendLogger.error(error) { "Schedule runner failed; will retry." }
            }) {
                val wakeTarget = lazyNextTriggerAt.transformLatest { nextTrigger ->
                    if (nextTrigger == null) return@transformLatest
                    val waitDuration = nextTrigger - dependencies.clock.now()
                    if (waitDuration.isPositive()) {
                        delay(waitDuration)
                    }
                    emit(nextTrigger)
                }.first()

                ensureOpen()
                if (!scheduleAdmissionOpen()) {
                    delay(20.milliseconds)
                    return@runBackendRunnerLoop
                }
                val (sessions, schedules) = acquire(requireExternalAdmission = false)
                val fireTime = dependencies.clock.now()
                val due = schedules.listDue(fireTime)
                if (due.isEmpty()) {
                    if (fireTime < wakeTarget) {
                        delay(wakeTarget - fireTime + 1.milliseconds)
                    }
                    return@runBackendRunnerLoop
                }
                var hadDeliveryFailure = false
                for (record in due) {
                    ensureOpen()
                    if (!scheduleAdmissionOpen()) {
                        hadDeliveryFailure = true
                        break
                    }
                    val shouldBackoff = withContext(NonCancellable) {
                        var retryNeeded = false
                        val delivered = try {
                            eventBus.submitScheduleTrigger(
                                agentId = record.agentId,
                                scheduleId = record.scheduleId,
                                description = record.description,
                            )
                            true
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (deliveryFailure: Exception) {
                            val targetMissing = try {
                                sessions.getAgentRecord(record.agentId) == null
                            } catch (cancellation: CancellationException) {
                                throw cancellation
                            } catch (_: Exception) {
                                false
                            }
                            if (targetMissing) {
                                BackendLogger.warn(deliveryFailure) {
                                    "Dropping orphan schedule ${record.scheduleId} for missing agent ${record.agentId}."
                                }
                                schedules.delete(record.scheduleId)
                                lazyNextTriggerAt.value = schedules.nextTriggerAt.value
                            } else {
                                BackendLogger.warn(deliveryFailure) {
                                    "Failed to deliver schedule ${record.scheduleId} to agent ${record.agentId}; retaining for retry."
                                }
                                retryNeeded = true
                            }
                            false
                        }
                        if (delivered) {
                            val cronExpr = record.cron
                            if (cronExpr == null) {
                                schedules.delete(record.scheduleId)
                            } else {
                                val nextAt = try {
                                    nextCronTriggerAt(cronExpr, maxOf(fireTime, record.triggerAt))
                                } catch (cancellation: CancellationException) {
                                    throw cancellation
                                } catch (cronError: Exception) {
                                    BackendLogger.warn(cronError) {
                                        "Invalid cron expression on schedule ${record.scheduleId}; deleting."
                                    }
                                    null
                                }
                                if (nextAt == null) {
                                    schedules.delete(record.scheduleId)
                                } else {
                                    schedules.advance(record.scheduleId, nextAt)
                                }
                            }
                            lazyNextTriggerAt.value = schedules.nextTriggerAt.value
                        }
                        retryNeeded
                    }
                    if (shouldBackoff) {
                        hadDeliveryFailure = true
                    }
                }
                if (hadDeliveryFailure) {
                    delay(100.milliseconds)
                }
            }
        }
    }

    private fun scheduleAdmissionOpen(): Boolean = try {
        checkAdmission()
        true
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (_: IllegalStateException) {
        false
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun startAwaitDeadlineRunner(eventBus: AgentEventBus) {
        awaitDeadlineRunnerJob = persistenceScope.launchBackendRunner("await_event", { stopping }, runnerFailure) {
            val runnerScope = this
            val inFlight = MutableStateFlow(emptySet<AgentId>())
            val clock = dependencies.clock
            runBackendRunnerLoop({ stopping }, { error ->
                BackendLogger.error(error) { "Await deadline runner failed; will retry." }
            }) {
                val candidates = combine(lazyAwaitDeadlines, inFlight) { deadlines, busy ->
                    deadlines.filterKeys { it !in busy }
                }.transformLatest { deadlines ->
                    val earliest = deadlines.values.minOfOrNull { it.timeoutAt } ?: return@transformLatest
                    val remaining = earliest - clock.now()
                    if (remaining.isPositive()) delay(remaining)
                    val now = clock.now()
                    emit(deadlines.filterValues { it.timeoutAt <= now })
                }.first()
                for ((agentId, expected) in candidates) {
                    inFlight.update { it + agentId }
                    runnerScope.launch {
                        try {
                            ensureAdmission()
                            eventBus.submitAwaitDeadline(agentId, expected)
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (error: Exception) {
                            if (!stopping) {
                                BackendLogger.warn(error) { "Could not check await_event deadline for Agent $agentId; will retry." }
                            }
                        } finally {
                            try {
                                // A still-current deadline may have met a temporarily unavailable Agent or backend.
                                if (lazyAwaitDeadlines.value[agentId] == expected) delay(200.milliseconds)
                            } finally {
                                inFlight.update { it - agentId }
                            }
                        }
                    }
                }
            }
        }
    }

    override suspend fun shutdownSessions(): Unit = withContext(NonCancellable) {
        val sessions = acquisitionMutex.withLock {
            stopping = true
            scheduleRunnerJob?.cancel()
            awaitDeadlineRunnerJob?.cancel()
            acquiredSessions
        }
        scheduleRunnerJob?.join()
        awaitDeadlineRunnerJob?.join()
        sessions?.closeAllSessions()
    }

    override suspend fun closeAndDrain(): Unit = withContext(NonCancellable) {
        drainMutex.withLock {
            val result = drainResult ?: runCatching {
                val (sessions, database) = acquisitionMutex.withLock {
                    stopping = true
                    scheduleRunnerJob?.cancel()
                    awaitDeadlineRunnerJob?.cancel()
                    val current = acquiredSessions to acquiredDatabase
                    acquiredSessions = null
                    acquiredSchedules = null
                    acquiredDatabase = null
                    current
                }
                closeBackendResources(
                    null,
                    { scheduleRunnerJob?.join() },
                    { awaitDeadlineRunnerJob?.join() },
                    { sessions?.closeAndJoin() },
                    { persistenceScope.cancelAndJoin() },
                    {
                        if (database != null) {
                            val (connection, dispatcher) = database
                            dbMutex.withLock { withContext(dispatcher) { connection.close() } }
                        }
                    },
                    { database?.second?.close() },
                )
            }.also { drainResult = it }
            result.getOrThrow()
        }
    }
}
