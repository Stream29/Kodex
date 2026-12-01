@file:OptIn(kotlin.time.ExperimentalTime::class, kotlin.uuid.ExperimentalUuidApi::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agenteventbus.AgentNotificationSignal
import io.github.stream29.kodex.agenteventbus.BackendMqExchanges
import io.github.stream29.kodex.agenteventbus.BackendSignalKeys
import io.github.stream29.kodex.agentruntime.contract.AgentResumeNotAdmittedException
import io.github.stream29.kodex.agentruntime.contract.ConcurrentAgentRuntimeResumeException
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.nextCronTriggerAt
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleRepository
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolCall
import io.github.stream29.kodex.agentstorage.contract.StorageFrontier
import io.github.stream29.kodex.agentstorage.contract.StorageFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.ext.answerAskUser
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.postgres.AgentCommitsTable
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlError
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlQueryResult
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlSchemaResult
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.coalesce
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.innerJoin
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.leftJoin
import org.jetbrains.exposed.v1.core.max
import org.jetbrains.exposed.v1.jdbc.select
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnControlReply
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.core.TurnAgentSnapshot
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.rpc.models.AgentSqlColumn
import io.github.stream29.kodex.rpc.models.AgentSqlDiagnostic
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlExample
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlRelation
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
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
import io.github.stream29.kodex.utils.rpcexception.CacheNonceMismatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

private val persistenceLogger = KotlinLogging.logger {}

public actual suspend fun createPostgresBackendPersistence(
    owner: CoroutineScope,
    database: PostgresDatabase,
    dependencies: KodexAgentDependencies,
    broker: MqBroker,
    checkAdmission: () -> Unit,
    environmentId: String,
    dispatcher: CoroutineDispatcher,
    environmentHub: EnvironmentConnectionHub?,
): BackendPersistence {
    val persistenceScope = CoroutineScope(owner.coroutineContext.minusKey(Job) + SupervisorJob())
    val environmentBridge = CloudEnvironmentRuntimeBridge(
        database = database,
        defaultEnvironmentId = environmentId,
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

    override suspend fun createChild(
        parentAgentId: AgentId,
        expectedOwner: KodexAgentSession?,
    ): StoredAgent {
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

    override val sessionGroupsNonce: Flow<Long>
        get() = sessions.sessionGroupsNonce

    override fun sessionGroupNonce(
        cwd: String?,
        environmentId: String,
    ): Flow<Long> = sessions.sessionGroupNonce(cwd, environmentId)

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

    override suspend fun projectNotification(signal: AgentNotificationSignal): Notification? = when (signal) {
        is AgentNotificationSignal.AskUserCreated -> withContext(dispatcher) {
            if (stopping) return@withContext null
            database.transaction {
                val payload = AgentCommitsTable
                    .innerJoin(AgentsTable, { agentId }, { agentId })
                    .select(AgentCommitsTable.payloadJson)
                    .where {
                        (AgentsTable.agentId eq signal.agentId.value) and
                            (AgentsTable.rootAgentId eq signal.rootAgentId.value) and
                            (AgentCommitsTable.type eq AgentCommitType.AskUserSnapshot.wireName)
                    }
                    .orderBy(AgentCommitsTable.commitIndex to SortOrder.DESC)
                    .limit(1)
                    .singleOrNull()
                    ?.get(AgentCommitsTable.payloadJson)
                    ?: return@transaction null
                val snapshot = AgentCommitType.AskUserSnapshot.decodePayloadJson(payload) as AskUserSnapshot
                snapshot.entries.firstOrNull { it.askId == signal.askId }
                    ?.let { Notification.AskUserCreated(signal.rootAgentId, it, signal.agentId) }
            }
        }

        is AgentNotificationSignal.StopAssistantMessage ->
            if (signal.commitIndex < 0) {
                null
            } else {
                withContext(dispatcher) {
                    if (stopping) return@withContext null
                    database.transaction {
                        val row = AgentCommitsTable
                            .innerJoin(AgentsTable, { agentId }, { agentId })
                            .select(AgentCommitsTable.type, AgentCommitsTable.payloadJson)
                            .where {
                                (AgentsTable.agentId eq signal.agentId.value) and
                                    (AgentsTable.rootAgentId eq signal.rootAgentId.value) and
                                    (AgentCommitsTable.commitIndex eq signal.commitIndex) and
                                    (AgentCommitsTable.type inList listOf(
                                        AgentCommitType.AssistantMessageCommentary.wireName,
                                        AgentCommitType.AssistantMessageFinal.wireName,
                                    ))
                            }
                            .limit(1)
                            .singleOrNull() ?: return@transaction null
                        val message = AgentCommitType.fromWireName(row[AgentCommitsTable.type])
                            .decodePayloadJson(row[AgentCommitsTable.payloadJson]) as? StableAssistantMessage
                        message?.let { Notification.Stop.AssistantMessage(signal.rootAgentId, it, signal.agentId) }
                    }
                }
            }

        is AgentNotificationSignal.StopUnhandledError ->
            Notification.Stop.UnhandledError(signal.rootAgentId, signal.message, signal.agentId)
    }

    private fun openDirectStorage(agentId: AgentId): PostgresAgentStorage = PostgresAgentStorage(
        database = database,
        agentId = agentId,
        dispatcher = dispatcher,
        requireAccess = { ensureAdmission() },
        onHistoryChanged = { changedTypes ->
            tryPublishBroadcastSignal(BackendSignalKeys.agentTimeline(agentId))
            if (changedTypes == null || AgentCommitType.UnstableSnapshot in changedTypes) {
                tryPublishBroadcastSignal(BackendSignalKeys.agentAwaitDeadline(agentId))
            }
        },
        onSessionGroupsChanged = { changes ->
            if (changes.isNotEmpty()) {
                tryPublishBroadcastSignal(BackendSignalKeys.SessionGroups)
            }
        },
    )

    private fun tryPublishBroadcastSignal(routingKey: String) {
        try {
            broker.tryPublish(BackendMqExchanges.Broadcast, routingKey, byteArrayOf())
        } catch (_: Exception) {
            // Best-effort peer invalidation after PG commit.
        }
    }

    override suspend fun readAgentFrontier(agentId: AgentId): StorageFrontier? {
        ensureAdmission()
        return withContext(dispatcher) {
            val latestExpr = coalesce(AgentCommitsTable.commitIndex.max(), intLiteral(-1))
            database.transaction {
                val row = AgentsTable
                    .leftJoin(AgentCommitsTable, { AgentsTable.agentId }, { AgentCommitsTable.agentId })
                    .select(AgentsTable.cacheNonce, latestExpr)
                    .where { AgentsTable.agentId eq agentId.value }
                    .groupBy(AgentsTable.agentId, AgentsTable.cacheNonce)
                    .singleOrNull() ?: return@transaction null
                StorageFrontier(
                    epoch = row[AgentsTable.cacheNonce],
                    latestIndex = row[latestExpr],
                )
            }
        }
    }

    override suspend fun answerAskUserDirect(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
    ): Pair<AskUserEntry, StorageFrontier>? {
        ensureAdmission()
        val storage = try {
            withContext(dispatcher) { openDirectStorage(agentId) }
        } catch (_: NoSuchElementException) {
            return null
        }
        val answered = storage.answerAskUser(askId, response, dependencies.clock.now())
        return answered to storage.currentFrontier()
    }

    override suspend fun revertHistoryDirect(
        agentId: AgentId,
        untilExclusive: Int,
        expectedCacheNonce: Long,
    ): Long? {
        ensureAdmission()
        val storage = try {
            withContext(dispatcher) { openDirectStorage(agentId) }
        } catch (_: NoSuchElementException) {
            return null
        }
        val latest = storage.latestIndex()
        require(untilExclusive > 0 && untilExclusive <= latest + 1) {
            "History boundary must retain initialization and lie within storage."
        }
        return try {
            storage.revertIfAt(expectedCacheNonce, untilExclusive)
        } catch (_: StorageFrontierMismatchException) {
            throw CacheNonceMismatch()
        }
    }

    override suspend fun clearPendingDirect(agentId: AgentId): Int? {
        ensureAdmission()
        return clearPendingCallsInPostgres(
            database = database,
            agentId = agentId,
            reason = "user interrupt",
            clock = dependencies.clock,
            dispatcher = dispatcher,
            storageFactory = { openDirectStorage(agentId) },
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

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun startScheduleRunner(eventBus: AgentEventBus) {
        scheduleRunnerJob = persistenceScope.launchRunner("cloud-schedule", { stopping }, runnerFailure) {
            runRunnerLoop({ stopping }, { error ->
                persistenceLogger.error(error) { "Cloud schedule runner failed; will retry." }
            }) {
                val wakeTarget = schedules.nextTriggerAt.transformLatest { nextTrigger ->
                    if (nextTrigger == null) return@transformLatest
                    val waitDuration = nextTrigger - dependencies.clock.now()
                    if (waitDuration.isPositive()) {
                        delay(waitDuration)
                    }
                    emit(nextTrigger)
                }.first()

                ensureOpen()
                if (!admissionOpen()) {
                    delay(20.milliseconds)
                    return@runRunnerLoop
                }
                val fireTime = dependencies.clock.now()
                val due = schedules.listDue(fireTime)
                if (due.isEmpty()) {
                    if (fireTime < wakeTarget) {
                        delay(wakeTarget - fireTime + 1.milliseconds)
                    }
                    return@runRunnerLoop
                }
                var hadDeliveryFailure = false
                for (record in due) {
                    ensureOpen()
                    if (!admissionOpen()) {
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
                                persistenceLogger.warn(deliveryFailure) {
                                    "Dropping orphan schedule ${record.scheduleId} for missing agent ${record.agentId}."
                                }
                                schedules.delete(record.scheduleId)
                            } else {
                                persistenceLogger.warn(deliveryFailure) {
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
                                    persistenceLogger.warn(cronError) {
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

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun startAwaitDeadlineRunner(eventBus: AgentEventBus) {
        awaitDeadlineRunnerJob = persistenceScope.launchRunner("cloud-await-event", { stopping }, runnerFailure) {
            val runnerScope = this
            val inFlight = MutableStateFlow(emptySet<AgentId>())
            val clock = dependencies.clock
            runRunnerLoop({ stopping }, { error ->
                persistenceLogger.error(error) { "Cloud await deadline runner failed; will retry." }
            }) {
                val candidates = combine(sessions.pendingAwaitDeadlines, inFlight) { deadlines, busy ->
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
                                persistenceLogger.warn(error) {
                                    "Could not check await_event deadline for Agent $agentId; will retry."
                                }
                            }
                        } finally {
                            try {
                                if (sessions.pendingAwaitDeadlines.value[agentId] == expected) {
                                    delay(200.milliseconds)
                                }
                            } finally {
                                inFlight.update { it - agentId }
                            }
                        }
                    }
                }
            }
        }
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

internal class PostgresBackendAgentSqlService(
    private val database: PostgresDatabase,
    dispatcher: CoroutineDispatcher,
) : BackendAgentSqlService {
    private val engine: PostgresAgentSql = PostgresAgentSql(database = database, dispatcher = dispatcher)

    override suspend fun query(sql: String): AgentSqlQueryResult {
        if (!database.hasReadOnlyPool) {
            return AgentSqlQueryResult(
                elapsedMillis = 0L,
                error = AgentSqlDiagnostic(
                    code = AgentSqlError.UNAVAILABLE,
                    message = "Read-only PostgreSQL pool (kodex_sql_ro) is not configured on this cloud backend.",
                ),
                engine = "postgresql",
            )
        }
        return engine.query(sql).toRpcResult()
    }

    override suspend fun schema(): AgentSqlSchemaResult = engine.schema().toRpcSchema()
}

private fun PostgresAgentSqlQueryResult.toRpcResult(): AgentSqlQueryResult = AgentSqlQueryResult(
    elapsedMillis = elapsedMillis,
    columns = columns,
    rows = rows,
    truncated = truncated,
    error = error?.let { diag ->
        AgentSqlDiagnostic(
            code = diag.code.toRpcError(),
            message = diag.message,
        )
    },
    engine = engine,
    queryModelVersion = queryModelVersion,
)

private fun PostgresAgentSqlError.toRpcError(): AgentSqlError = when (this) {
    PostgresAgentSqlError.INVALID_INPUT -> AgentSqlError.INVALID_INPUT
    PostgresAgentSqlError.DENIED -> AgentSqlError.DENIED
    PostgresAgentSqlError.BUSY -> AgentSqlError.BUSY
    PostgresAgentSqlError.TIMEOUT -> AgentSqlError.TIMEOUT
    PostgresAgentSqlError.VALUE_TOO_LARGE -> AgentSqlError.VALUE_TOO_LARGE
    PostgresAgentSqlError.UNAVAILABLE -> AgentSqlError.UNAVAILABLE
    PostgresAgentSqlError.QUERY_FAILED -> AgentSqlError.QUERY_FAILED
}

private fun PostgresAgentSqlSchemaResult.toRpcSchema(): AgentSqlSchemaResult = AgentSqlSchemaResult(
    relations = relations.map { rel ->
        AgentSqlRelation(
            name = rel.name,
            derived = rel.derived,
            columns = rel.columns.map { col ->
                AgentSqlColumn(
                    name = col.name,
                    sqliteType = col.postgresType,
                    nullable = col.nullable,
                )
            },
            primaryKey = rel.primaryKey,
            indices = rel.indices,
        )
    },
    functions = functions,
    payloadPaths = payloadPaths,
    examples = examples.map { ex -> AgentSqlExample(title = ex.title, sql = ex.sql) },
    engine = engine,
    queryModelVersion = queryModelVersion,
)

private fun CoroutineScope.launchRunner(
    name: String,
    isStopping: () -> Boolean,
    fatal: CompletableDeferred<Throwable>,
    block: suspend CoroutineScope.() -> Unit,
): Job = async(CoroutineName(name), block = block).also { runner ->
    runner.invokeOnCompletion { cause ->
        if (!isStopping() && cause !is CancellationException) {
            fatal.complete(cause ?: IllegalStateException("The $name runner ended unexpectedly."))
        }
    }
}

private suspend fun runRunnerLoop(
    isStopping: () -> Boolean,
    reportRetry: (Exception) -> Unit,
    iteration: suspend () -> Unit,
) {
    var backoff = 200L
    while (!isStopping()) {
        currentCoroutineContext().ensureActive()
        try {
            iteration()
            backoff = 200L
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (retry: Exception) {
            currentCoroutineContext().ensureActive()
            if (isStopping()) return
            try {
                reportRetry(retry)
            } catch (reportFailure: Throwable) {
                if (reportFailure !== retry) reportFailure.addSuppressed(retry)
                throw reportFailure
            }
            delay(backoff)
            backoff = (backoff * 2).coerceAtMost(2_000L)
        }
    }
}

private val InspectStateCommitTypes: Set<AgentCommitType> = setOf(
    AgentCommitType.UserMessage,
    AgentCommitType.AgentMessage,
    AgentCommitType.EventAskUser,
    AgentCommitType.EventSchedule,
    AgentCommitType.EventSubagentCompleted,
    AgentCommitType.EventTerminalExited,
    AgentCommitType.AssistantMessageCommentary,
    AgentCommitType.AssistantMessageFinal,
    AgentCommitType.ToolAwaitEvent,
    AgentCommitType.PlanUpdate,
    AgentCommitType.ToolCommandExecution,
    AgentCommitType.ToolPatch,
    AgentCommitType.ToolReadMedia,
    AgentCommitType.ToolInvalidCall,
    AgentCommitType.ToolServerSearch,
    AgentCommitType.ToolHostedWebSearch,
    AgentCommitType.ToolHostedImageGeneration,
    AgentCommitType.ToolJson,
    AgentCommitType.ToolText,
    AgentCommitType.ToolCustom,
)

public actual suspend fun inspectPostgresAgentSnapshot(
    database: PostgresDatabase,
    agentId: AgentId,
    dispatcher: CoroutineDispatcher,
): TurnAgentSnapshot? {
    val storage = try {
        withContext(dispatcher) {
            PostgresAgentStorage(
                database = database,
                agentId = agentId,
                dispatcher = dispatcher,
            )
        }
    } catch (_: NoSuchElementException) {
        return null
    }
    val frontier = storage.currentFrontier()
    if (frontier.latestIndex < 0) {
        return TurnAgentSnapshot(
            frontier = frontier,
            hasNonAwaitPending = false,
            hasOnlyAwaitPending = false,
            isLegallyParked = true,
            pendingCalls = emptyList(),
        )
    }
    val pendingCalls = storage.getUnstableAtOrNull(frontier.latestIndex)
        .orEmpty()
        .filterIsInstance<PendingToolCall>()
    val hasNonAwaitPending = pendingCalls.any { it !is PendingAwait }
    val hasOnlyAwaitPending = pendingCalls.isNotEmpty() && !hasNonAwaitPending
    val isLegallyParked = when {
        hasNonAwaitPending -> false
        hasOnlyAwaitPending -> true
        else -> {
            val lastType = storage.getLastCommitsIn(0..frontier.latestIndex, InspectStateCommitTypes, limit = 1)
                .lastOrNull()
                ?.commit
                ?.commitType
            lastType == null ||
                lastType == AgentCommitType.AssistantMessageFinal ||
                lastType == AgentCommitType.AssistantMessageCommentary
        }
    }
    return TurnAgentSnapshot(
        frontier = frontier,
        hasNonAwaitPending = hasNonAwaitPending,
        hasOnlyAwaitPending = hasOnlyAwaitPending,
        isLegallyParked = isLegallyParked,
        pendingCalls = pendingCalls,
    )
}

internal suspend fun clearPendingCallsInPostgres(
    database: PostgresDatabase,
    agentId: AgentId,
    reason: String,
    clock: Clock = Clock.System,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
    storageFactory: (() -> PostgresAgentStorage)? = null,
): Int? {
    val storage = try {
        withContext(dispatcher) {
            storageFactory?.invoke() ?: PostgresAgentStorage(
                database = database,
                agentId = agentId,
                dispatcher = dispatcher,
            )
        }
    } catch (_: NoSuchElementException) {
        return null
    }
    val frontier = storage.currentFrontier()
    if (frontier.latestIndex < 0) return frontier.latestIndex
    val unstable = storage.getUnstableAtOrNull(frontier.latestIndex).orEmpty()
    val pendingCalls = unstable.filterIsInstance<PendingToolCall>()
    if (pendingCalls.isEmpty()) return frontier.latestIndex
    val remaining = unstable.filterNot { it is PendingToolCall }
    val commits = buildList<AgentCommit> {
        for (pending in pendingCalls) {
            add(pending.toFailedToolEvent(reason))
        }
        add(UnstableSnapshot(remaining))
    }
    return storage.commitIfAt(frontier, commits, clock.now())
}

internal suspend fun handleCloudTurnWakeup(
    agentId: AgentId,
    database: PostgresDatabase,
    turnStore: TurnStore,
    sessionRepository: KodexSessionRepository,
    clock: Clock = Clock.System,
    dispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    val record = sessionRepository.getAgentRecord(agentId) ?: return
    if (record.parentAgentId != null && record.completed) return
    if (turnStore.getTurnState(agentId).isActive) return

    val snapshot = inspectPostgresAgentSnapshot(database, agentId, dispatcher) ?: return
    val controls = turnStore.listControls(agentId)

    if (snapshot.hasNonAwaitPending) {
        val hasActionable = controls.any { envelope ->
            envelope.control is TurnControl.Resume ||
                envelope.control is TurnControl.ClearPending ||
                envelope.control is TurnControl.RevertTo
        }
        if (!hasActionable) {
            // Crash-leftover non-await pending tools exist with no Resume/ClearPending/RevertTo:
            // never auto-re-execute stale tools and keep queued steers visible in Redis.
            return
        }

        val recoveryTurnId = Uuid.generateV7().toString()
        try {
            turnStore.startTurn(
                agentId = agentId,
                turnId = recoveryTurnId,
                initialState = TurnState.ExecuteTool.Cancelling(
                    epoch = snapshot.frontier.epoch,
                    latestIndex = snapshot.frontier.latestIndex,
                ),
            )
        } catch (_: TurnAlreadyActiveException) {
            return
        }

        var shouldResumeAfterRecovery = false
        try {
            val freshControls = turnStore.listControls(agentId)
            for (envelope in freshControls) {
                when (val cmd = envelope.control) {
                    is TurnControl.RevertTo -> {
                        val storage = withContext(dispatcher) {
                            PostgresAgentStorage(database, agentId, dispatcher)
                        }
                        try {
                            val newEpoch = storage.revertIfAt(cmd.expectedEpoch, cmd.untilExclusive)
                            turnStore.removeControlMatching(agentId, envelope.raw)
                            turnStore.pruneControls(agentId, cmd.expectedEpoch)
                            if (cmd.replyNeeded) {
                                turnStore.publishCommandReply(
                                    cmd.commandId,
                                    TurnControlReply(
                                        ok = true,
                                        newEpoch = newEpoch,
                                        latestIndex = storage.latestIndex(),
                                    ),
                                )
                            }
                        } catch (e: StorageFrontierMismatchException) {
                            turnStore.removeControlMatching(agentId, envelope.raw)
                            if (cmd.replyNeeded) {
                                turnStore.publishCommandReply(
                                    cmd.commandId,
                                    TurnControlReply(
                                        ok = false,
                                        errorCode = "epoch_mismatch",
                                        errorMessage = e.message,
                                    ),
                                )
                            }
                        }
                    }

                    is TurnControl.ClearPending -> {
                        clearPendingCallsInPostgres(database, agentId, "clear pending", clock, dispatcher)
                        turnStore.removeControlMatching(agentId, envelope.raw)
                    }

                    is TurnControl.Resume -> {
                        clearPendingCallsInPostgres(database, agentId, "tool call cleared on resume", clock, dispatcher)
                        turnStore.removeControlMatching(agentId, envelope.raw)
                        shouldResumeAfterRecovery = true
                    }

                    else -> Unit
                }
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { turnStore.finishTurn(agentId, recoveryTurnId, force = true) }
            }
        }

        if (!shouldResumeAfterRecovery) return
    } else if (controls.isEmpty() && snapshot.isLegallyParked) {
        return
    }

    val session = sessionRepository.openAgent(agentId) ?: return
    if (session.runtime.runningTurn.value != null) return
    (session.storage as? PostgresAgentStorage)?.refreshObservableState()
    if (session.runtime.runningTurn.value == null) {
        runCatching { session.runtime.modify {} }
    }
    try {
        session.runtime.resume()
    } catch (_: TurnAlreadyActiveException) {
        // Another worker acquired the Turn lease concurrently.
    } catch (_: ConcurrentAgentRuntimeResumeException) {
        // Another Turn is already active locally or remotely.
    } catch (_: AgentResumeNotAdmittedException) {
        // Agent cannot resume in its current state.
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (failure: Throwable) {
        persistenceLogger.warn(failure) { "Wakeup-driven Turn failed for agent=${agentId.value}." }
    }
}
