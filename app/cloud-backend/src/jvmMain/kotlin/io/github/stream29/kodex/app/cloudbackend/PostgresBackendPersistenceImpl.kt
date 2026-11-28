@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agenteventbus.AgentNotificationSignal
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.nextCronTriggerAt
import io.github.stream29.kodex.agentschedule.postgres.PostgresScheduleRepository
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.postgres.PostgresKodexSessionRepository
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.decodePayloadJson
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSql
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlError
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlQueryResult
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentSqlSchemaResult
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.rpc.models.AgentSqlColumn
import io.github.stream29.kodex.rpc.models.AgentSqlDiagnostic
import io.github.stream29.kodex.rpc.models.AgentSqlError
import io.github.stream29.kodex.rpc.models.AgentSqlExample
import io.github.stream29.kodex.rpc.models.AgentSqlQueryResult
import io.github.stream29.kodex.rpc.models.AgentSqlRelation
import io.github.stream29.kodex.rpc.models.AgentSqlSchemaResult
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.server.BackendAgentSqlService
import io.github.stream29.kodex.rpc.server.BackendPersistence
import io.github.stream29.kodex.rpc.server.BackendSessionGroupPage
import io.github.stream29.kodex.rpc.server.BackendSessionGroupSummary
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.mq.MqBroker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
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
import kotlin.time.Duration.Companion.milliseconds

private val persistenceLogger = KotlinLogging.logger {}

public actual suspend fun createPostgresBackendPersistence(
    owner: CoroutineScope,
    database: PostgresDatabase,
    dependencies: KodexAgentDependencies,
    broker: MqBroker,
    checkAdmission: () -> Unit,
    environmentId: String,
    dispatcher: CoroutineDispatcher,
): BackendPersistence {
    val persistenceScope = CoroutineScope(owner.coroutineContext.minusKey(Job) + SupervisorJob())
    lateinit var schedules: PostgresScheduleRepository
    val sessions = try {
        persistenceScope.PostgresKodexSessionRepository(
            database = database,
            dependencies = dependencies,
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
    return PostgresBackendPersistence(
        persistenceScope = persistenceScope,
        database = database,
        dependencies = dependencies,
        sessions = sessions,
        schedules = schedules,
        checkAdmission = checkAdmission,
        dispatcher = dispatcher,
    )
}

internal class PostgresBackendPersistence(
    private val persistenceScope: CoroutineScope,
    private val database: PostgresDatabase,
    private val dependencies: KodexAgentDependencies,
    private val sessions: PostgresKodexSessionRepository,
    private val schedules: PostgresScheduleRepository,
    private val checkAdmission: () -> Unit,
    private val dispatcher: CoroutineDispatcher,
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

    override fun sessionGroupNonce(cwd: String?): Flow<Long> = sessions.sessionGroupNonce(cwd)

    override suspend fun listSessionGroups(): List<BackendSessionGroupSummary> {
        ensureAdmission()
        return sessions.listSessionGroups().map { group ->
            BackendSessionGroupSummary(
                cwd = group.cwd,
                groupNonce = group.groupNonce,
                latestUpdatedAt = group.latestUpdatedAt,
                hasRunning = group.hasRunning,
                hasUnarchived = group.hasUnarchived,
            )
        }
    }

    override suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
    ): BackendSessionGroupPage {
        ensureAdmission()
        val page = sessions.listSessionsInGroup(cwd, includeArchived, limit)
        return BackendSessionGroupPage(
            groupNonce = page.groupNonce,
            entries = page.entries,
            hiddenCount = page.hiddenCount,
        )
    }

    override suspend fun projectNotification(signal: AgentNotificationSignal): Notification? = when (signal) {
        is AgentNotificationSignal.AskUserCreated -> withContext(dispatcher) {
            if (stopping) return@withContext null
            database.withConnection { conn ->
                val payload = conn.query(
                    """
                    SELECT c.payload_json FROM agent_commits AS c
                    JOIN agents AS a ON a.agent_id = c.agent_id
                    WHERE a.agent_id = ? AND a.root_agent_id = ? AND c.type = ?
                    ORDER BY c.commit_index DESC LIMIT 1
                    """.trimIndent(),
                    listOf(signal.agentId.value, signal.rootAgentId.value, AgentCommitType.AskUserSnapshot.wireName),
                ).singleOrNull()?.single() as? String ?: return@withConnection null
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
                    database.withConnection { conn ->
                        val row = conn.query(
                            """
                            SELECT c.type, c.payload_json FROM agent_commits AS c
                            JOIN agents AS a ON a.agent_id = c.agent_id
                            WHERE a.agent_id = ? AND a.root_agent_id = ? AND c.commit_index = ? AND c.type IN (?, ?)
                            LIMIT 1
                            """.trimIndent(),
                            listOf(
                                signal.agentId.value,
                                signal.rootAgentId.value,
                                signal.commitIndex,
                                AgentCommitType.AssistantMessageCommentary.wireName,
                                AgentCommitType.AssistantMessageFinal.wireName,
                            ),
                        ).singleOrNull() ?: return@withConnection null
                        val message = AgentCommitType.fromWireName(row[0] as String)
                            .decodePayloadJson(row[1] as String) as? StableAssistantMessage
                        message?.let { Notification.Stop.AssistantMessage(signal.rootAgentId, it, signal.agentId) }
                    }
                }
            }

        is AgentNotificationSignal.StopUnhandledError ->
            Notification.Stop.UnhandledError(signal.rootAgentId, signal.message, signal.agentId)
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
