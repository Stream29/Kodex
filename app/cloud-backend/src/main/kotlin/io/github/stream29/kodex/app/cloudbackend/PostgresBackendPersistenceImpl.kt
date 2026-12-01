@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agenteventbus.AgentNotificationSignal
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleRepository
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.postgres.DefaultSessionEnvironmentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.server.BackendAgentSqlService
import io.github.stream29.kodex.rpc.server.BackendPersistence
import io.github.stream29.kodex.rpc.server.BackendSessionGroupPage
import io.github.stream29.kodex.rpc.server.BackendSessionGroupSummary
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.mq.MqBroker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Creates a PostgreSQL-backed [BackendPersistence] borrowing caller-owned [database] and [broker]. */
public suspend fun createPostgresBackendPersistence(
    owner: CoroutineScope,
    database: PostgresDatabase,
    dependencies: KodexAgentDependencies,
    broker: MqBroker,
    checkAdmission: () -> Unit = {},
    environmentId: String = DefaultSessionEnvironmentId,
    dispatcher: CoroutineDispatcher = database.ioDispatcher,
    environmentHub: EnvironmentConnectionHub? = null,
): BackendPersistence {
    val persistenceScope = CoroutineScope(owner.coroutineContext.minusKey(Job) + SupervisorJob())
    val environmentBridge = CloudEnvironmentRuntimeBridge(
        database = database,
        defaultEnvironmentId = environmentId,
        dispatcher = dispatcher,
        initialHub = environmentHub,
    )
    val effectiveDependencies = environmentBridge.wrapDependencies(dependencies)
    lateinit var schedules: PostgresScheduleRepository
    val sessions = try {
        persistenceScope.PostgresKodexSessionRepository(
            database = database,
            dependencies = effectiveDependencies,
            broker = broker,
            environmentId = environmentId,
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
            broker = broker,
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
    CloudEnvironmentBridgeRegistry.register(sessions, environmentBridge)
    return PostgresBackendPersistence(
        persistenceScope = persistenceScope,
        database = database,
        dependencies = effectiveDependencies,
        broker = broker,
        sessions = sessions,
        schedules = schedules,
        checkAdmission = checkAdmission,
        dispatcher = dispatcher,
        environmentBridge = environmentBridge,
    )
}

internal class PostgresBackendPersistence(
    private val persistenceScope: CoroutineScope,
    private val database: PostgresDatabase,
    private val dependencies: KodexAgentDependencies,
    private val broker: MqBroker,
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
                groupNonce = group.groupNonce,
                latestUpdatedAt = group.latestUpdatedAt,
                hasRunning = group.hasRunning,
                hasUnarchived = group.hasUnarchived,
                environmentId = group.environmentId,
            )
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
            groupNonce = page.groupNonce,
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

    override suspend fun projectNotification(signal: AgentNotificationSignal): Notification? =
        projectCloudNotification(database, dispatcher, { stopping }, signal)

    override suspend fun readAgentFrontier(agentId: AgentId): StorageFrontier? {
        ensureAdmission()
        return readCloudAgentFrontier(database, dispatcher, agentId)
    }

    override suspend fun answerAskUserDirect(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
    ): Pair<AskUserEntry, StorageFrontier>? {
        ensureAdmission()
        return answerCloudAskUserDirect(
            storageFactory = { openDirectCloudStorage(database, agentId, dispatcher, broker, ::ensureAdmission) },
            askId = askId,
            response = response,
            clock = dependencies.clock,
        )
    }

    override suspend fun revertHistoryDirect(
        agentId: AgentId,
        untilExclusive: Int,
        expectedCacheNonce: Long,
    ): Long? {
        ensureAdmission()
        return revertCloudHistoryDirect(
            storageFactory = { openDirectCloudStorage(database, agentId, dispatcher, broker, ::ensureAdmission) },
            untilExclusive = untilExclusive,
            expectedCacheNonce = expectedCacheNonce,
        )
    }

    override suspend fun clearPendingDirect(agentId: AgentId): Int? {
        ensureAdmission()
        return clearPendingCallsInPostgres(
            database = database,
            agentId = agentId,
            reason = "user interrupt",
            clock = dependencies.clock,
            dispatcher = dispatcher,
            storageFactory = { openDirectCloudStorage(database, agentId, dispatcher, broker, ::ensureAdmission) },
        )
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
            eventBus = eventBus,
            clock = dependencies.clock,
            isStopping = { stopping },
            ensureOpen = ::ensureOpen,
            admissionOpen = ::admissionOpen,
            fatal = runnerFailure,
        )
    }

    override fun startAwaitDeadlineRunner(eventBus: AgentEventBus) {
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
                runStep { CloudEnvironmentBridgeRegistry.unregister(sessions) }
                runStep { persistenceScope.cancelAndJoin() }
                firstError?.let { throw it }
                Unit
            }.also { drainResult = it }
            result.getOrThrow()
        }
    }
}
