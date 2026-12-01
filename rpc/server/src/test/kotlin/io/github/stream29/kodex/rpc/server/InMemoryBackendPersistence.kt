@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agenteventbus.AgentNotificationSignal
import io.github.stream29.kodex.agenteventbus.BackendMqExchanges
import io.github.stream29.kodex.agenteventbus.BackendSignalKeys
import io.github.stream29.kodex.agenteventbus.publishNotification
import io.github.stream29.kodex.agenteventbus.subscribeSignals
import io.github.stream29.kodex.agentruntime.contract.AgentStopEvent
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.nextCronTriggerAt
import io.github.stream29.kodex.agentsession.contract.DefaultKodexSessionTtl
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.inmemory.InMemoryKodexSessionRepository
import io.github.stream29.kodex.agentsession.inmemory.InMemorySessionGroupKey
import io.github.stream29.kodex.agentsession.inmemory.InMemorySessionStore
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.cli.sessiontitle.OpenAiSessionTitleGenerator
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentId
import io.github.stream29.kodex.env.protocol.BuiltInLocalEnvironmentIdValue
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.createBuiltInLocalEnvironmentDescriptor
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as Client
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.mq.DefaultMqTopicBufferCapacity
import io.github.stream29.kodex.utils.mq.InMemoryMqBroker
import io.github.stream29.kodex.utils.mq.MqBroker
import io.github.stream29.kodex.utils.stream.InMemoryStreamService
import io.github.stream29.kodex.utils.stream.StreamService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import kotlin.concurrent.Volatile
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

internal class InMemoryScheduleRepository(
    private val beforeListDue: suspend () -> Unit = {},
) : ScheduleRepository {
    private val mutex = Mutex()
    private val records = linkedMapOf<Long, ScheduleRecord>()
    private var nextId = 1L
    private val mutableNextTriggerAt = MutableStateFlow<Instant?>(null)
    override val nextTriggerAt: StateFlow<Instant?> = mutableNextTriggerAt.asStateFlow()

    override suspend fun create(
        agentId: AgentId,
        triggerAt: Instant,
        cron: String?,
        description: String,
        createdAt: Instant,
    ): ScheduleRecord = mutex.withLock {
        val record = ScheduleRecord(
            scheduleId = nextId++,
            agentId = agentId,
            triggerAt = triggerAt,
            cron = cron,
            description = description,
            createdAt = createdAt,
        )
        records[record.scheduleId] = record
        recomputeNextLocked()
        record
    }

    override suspend fun list(agentId: AgentId): List<ScheduleRecord> = mutex.withLock {
        records.values.filter { it.agentId == agentId }.sortedBy { it.triggerAt }
    }

    override suspend fun listDue(now: Instant): List<ScheduleRecord> {
        beforeListDue()
        return mutex.withLock {
            records.values
                .filter { it.triggerAt <= now }
                .sortedWith(compareBy<ScheduleRecord> { it.triggerAt }.thenBy { it.scheduleId })
        }
    }

    override suspend fun advance(scheduleId: Long, nextTriggerAt: Instant): Boolean = mutex.withLock {
        val existing = records[scheduleId] ?: return@withLock false
        records[scheduleId] = existing.copy(triggerAt = nextTriggerAt)
        recomputeNextLocked()
        true
    }

    override suspend fun delete(scheduleId: Long): Boolean = mutex.withLock {
        val removed = records.remove(scheduleId) != null
        if (removed) recomputeNextLocked()
        removed
    }

    suspend fun deleteForAgents(agentIds: Set<AgentId>) = mutex.withLock {
        val iterator = records.entries.iterator()
        var changed = false
        while (iterator.hasNext()) {
            if (iterator.next().value.agentId in agentIds) {
                iterator.remove()
                changed = true
            }
        }
        if (changed) recomputeNextLocked()
    }

    private fun recomputeNextLocked() {
        mutableNextTriggerAt.value = records.values.minOfOrNull { it.triggerAt }
    }
}

internal class InMemoryBackendPersistence(
    owner: CoroutineScope,
    private val dependencies: KodexAgentDependencies,
    private val checkAdmission: () -> Unit = {},
    private val broker: MqBroker = InMemoryMqBroker(),
    private val store: InMemorySessionStore = InMemorySessionStore(),
    override val scheduleRepository: InMemoryScheduleRepository = InMemoryScheduleRepository(),
    sessionTtl: Duration = DefaultKodexSessionTtl,
    override val agentSql: BackendAgentSqlService? = null,
) : BackendPersistence {
    private val persistenceScope: CoroutineScope =
        CoroutineScope(owner.coroutineContext.minusKey(Job) + SupervisorJob())
    private val drainMutex = Mutex()
    private var drainResult: Result<Unit>? = null

    @Volatile
    private var stopping = false
    private var scheduleRunnerJob: Job? = null
    private var awaitDeadlineRunnerJob: Job? = null
    override val runnerFailure: CompletableDeferred<Throwable> = CompletableDeferred()

    private val groupsNonceFlow = MutableStateFlow(1L)
    private val perGroupNonces = MutableStateFlow<Map<InMemorySessionGroupKey, Long>>(emptyMap())
    private val localEnvironmentDescriptor: EnvironmentDescriptor =
        createBuiltInLocalEnvironmentDescriptor(OsPlatform.Linux, "localhost")
    private val remoteEnvironments = MutableStateFlow<List<EnvironmentDescriptor>>(emptyList())
    private val environmentsSnapshot = MutableStateFlow(listOf(localEnvironmentDescriptor))
    private var remoteDirectoryValidator: (suspend (String, DirectoryQuery) -> DirectoryValidationResult)? = null

    fun upsertRemoteEnvironment(descriptor: EnvironmentDescriptor) {
        require(descriptor.environmentId != BuiltInLocalEnvironmentId) {
            "Cannot overwrite built-in local environment."
        }
        remoteEnvironments.update { current ->
            val filtered = current.filterNot { it.environmentId == descriptor.environmentId }
            filtered + descriptor
        }
        environmentsSnapshot.value = listOf(localEnvironmentDescriptor) + remoteEnvironments.value
    }

    fun setRemoteDirectoryValidator(validator: (suspend (String, DirectoryQuery) -> DirectoryValidationResult)?) {
        remoteDirectoryValidator = validator
    }

    val sessions: InMemoryKodexSessionRepository = persistenceScope.InMemoryKodexSessionRepository(
        dependencies = dependencies,
        sessionTtl = sessionTtl,
        store = store,
        onDelete = { deletedIds -> scheduleRepository.deleteForAgents(deletedIds) },
        onStopEvent = { record, event ->
            val signal = when (event) {
                is AgentStopEvent.AssistantMessage ->
                    AgentNotificationSignal.StopAssistantMessage(record.rootAgentId, record.agentId, event.commitIndex)
                is AgentStopEvent.UnhandledError ->
                    AgentNotificationSignal.StopUnhandledError(record.rootAgentId, record.agentId, event.message)
            }
            broker.publishNotification(signal)
        },
        onSessionGroupsChanged = { affectedGroups ->
            groupsNonceFlow.update { it + 1L }
            perGroupNonces.update { current ->
                val updated = current.toMutableMap()
                for (group in affectedGroups) {
                    updated[group] = (updated[group] ?: 0L) + 1L
                }
                updated
            }
            try {
                broker.tryPublish(BackendMqExchanges.Broadcast, BackendSignalKeys.SessionGroups, byteArrayOf())
            } catch (_: Exception) {
                // Best-effort invalidation.
            }
        },
    )

    override val sessionRepository: KodexSessionRepository = object : KodexSessionRepository by sessions {
        override suspend fun open(rootAgentId: AgentId): KodexAgentSession {
            ensureAdmission()
            return sessions.open(rootAgentId)
        }

        override suspend fun openAgent(agentId: AgentId): KodexAgentSession? {
            ensureAdmission()
            return sessions.openAgent(agentId)
        }

        override suspend fun create(): AgentId {
            ensureAdmission()
            return sessions.create()
        }

        override suspend fun create(environmentId: String?): AgentId {
            ensureAdmission()
            return sessions.create(environmentId)
        }

        override suspend fun createFork(sourceRootAgentId: AgentId): AgentId {
            ensureAdmission()
            return sessions.createFork(sourceRootAgentId)
        }

        override suspend fun createAgentFork(
            sourceAgentId: AgentId,
            expectedOwner: KodexAgentSession?,
            untilExclusive: Int?,
        ) = run {
            ensureAdmission()
            sessions.createAgentFork(sourceAgentId, expectedOwner, untilExclusive)
        }

        override suspend fun delete(rootAgentId: AgentId) {
            ensureAdmission()
            sessions.delete(rootAgentId)
        }
    }

    init {
        persistenceScope.launch(start = CoroutineStart.UNDISPATCHED) {
            broker.subscribeSignals(setOf(BackendSignalKeys.SessionGroups), DefaultMqTopicBufferCapacity)
                .collect {
                    groupsNonceFlow.update { it + 1L }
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

    override suspend fun createChild(
        parentAgentId: AgentId,
        expectedOwner: KodexAgentSession?,
    ): StoredAgent {
        ensureAdmission()
        return sessions.createChild(parentAgentId, expectedOwner)
    }

    override suspend fun discardUninitializedChild(agentId: AgentId): Boolean =
        sessions.discardUninitializedChild(agentId)

    override suspend fun markChildCompleted(agentId: AgentId): AgentId? =
        sessions.markChildCompleted(agentId)

    override val sessionGroupsNonce: Flow<Long> = groupsNonceFlow.asStateFlow()

    override fun sessionGroupNonce(cwd: String?, environmentId: String): Flow<Long> = flow {
        val normalizedEnv = environmentId.trim().ifEmpty { BuiltInLocalEnvironmentIdValue }
        val key = InMemorySessionGroupKey(normalizedEnv, cwd)
        var last: Long? = null
        combine(perGroupNonces, sessions.openSessions) { map, _ ->
            map[key] ?: 0L
        }.collect { value ->
            if (value != last) {
                last = value
                emit(value)
            }
        }
    }

    override suspend fun listSessionGroups(): List<BackendSessionGroupSummary> {
        ensureAdmission()
        val entries = sessions.listEntries(includeArchived = true)
        val grouped = linkedMapOf<InMemorySessionGroupKey, MutableList<io.github.stream29.kodex.agentsession.contract.KodexSessionEntry>>()
        for (entry in entries) {
            val storage = sessions.storageOrNull(entry.rootAgentId)
            val latest = storage?.latestIndex() ?: -1
            val cwd = if (latest >= 0) storage?.getSettingsAtOrNull(latest)?.cwd?.toString() else null
            val envId = entry.environmentId?.trim()?.takeIf(String::isNotEmpty) ?: BuiltInLocalEnvironmentIdValue
            grouped.getOrPut(InMemorySessionGroupKey(envId, cwd)) { mutableListOf() }.add(entry)
        }
        val nonces = perGroupNonces.value
        return grouped.entries.map { (groupKey, groupEntries) ->
            BackendSessionGroupSummary(
                cwd = groupKey.cwd,
                groupNonce = nonces[groupKey] ?: 0L,
                latestUpdatedAt = groupEntries.mapNotNull { it.lastActivityAt }.maxOrNull(),
                hasRunning = groupEntries.any { it.running },
                hasUnarchived = groupEntries.any { !it.archived },
                environmentId = groupKey.environmentId,
            )
        }.sortedWith(
            compareBy<BackendSessionGroupSummary> { it.cwd == null }
                .thenByDescending { it.latestUpdatedAt }
                .thenBy { it.environmentId }
                .thenBy { it.cwd ?: "" },
        )
    }

    override suspend fun listSessionsInGroup(
        cwd: String?,
        includeArchived: Boolean,
        limit: Int?,
        environmentId: String,
    ): BackendSessionGroupPage {
        ensureAdmission()
        val normalizedEnv = environmentId.trim().ifEmpty { BuiltInLocalEnvironmentIdValue }
        val groupKey = InMemorySessionGroupKey(normalizedEnv, cwd)
        val entries = sessions.listEntries(includeArchived = includeArchived).filter { entry ->
            val entryEnv = entry.environmentId?.trim()?.takeIf(String::isNotEmpty) ?: BuiltInLocalEnvironmentIdValue
            if (entryEnv != normalizedEnv) return@filter false
            val storage = sessions.storageOrNull(entry.rootAgentId)
            val latest = storage?.latestIndex() ?: -1
            val entryCwd = if (latest >= 0) storage?.getSettingsAtOrNull(latest)?.cwd?.toString() else null
            entryCwd == cwd
        }.sortedWith(
            compareByDescending<io.github.stream29.kodex.agentsession.contract.KodexSessionEntry> { it.lastActivityAt }
                .thenByDescending { it.rootAgentId },
        )
        val shown = if (limit != null && limit >= 0) entries.take(limit) else entries
        val hidden = (entries.size - shown.size).coerceAtLeast(0)
        return BackendSessionGroupPage(
            groupNonce = perGroupNonces.value[groupKey] ?: 0L,
            entries = shown,
            hiddenCount = hidden,
            environmentId = normalizedEnv,
        )
    }

    override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
        ensureAdmission()
        return environmentsSnapshot.value
    }

    override fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> = environmentsSnapshot.asStateFlow()

    override suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        ensureAdmission()
        if (environmentId == BuiltInLocalEnvironmentId || environmentId.value.trim() == BuiltInLocalEnvironmentIdValue) {
            return false
        }
        var changed = false
        remoteEnvironments.update { current ->
            current.map { desc ->
                if (desc.environmentId == environmentId && desc.status != EnvironmentStatus.Revoked) {
                    changed = true
                    desc.copy(status = EnvironmentStatus.Revoked, connectionGeneration = null)
                } else {
                    desc
                }
            }
        }
        if (changed) {
            environmentsSnapshot.value = listOf(localEnvironmentDescriptor) + remoteEnvironments.value
        }
        return changed
    }

    override suspend fun validateEnvironmentDirectory(
        environmentId: String,
        query: DirectoryQuery,
    ): DirectoryValidationResult? {
        ensureAdmission()
        if (environmentId == BuiltInLocalEnvironmentIdValue) return null
        remoteDirectoryValidator?.let { return it(environmentId, query) }
        val desc = remoteEnvironments.value.firstOrNull { it.environmentId.value == environmentId }
        if (desc == null || desc.status != EnvironmentStatus.Online) {
            return DirectoryValidationResult.Failure(DirectoryQueryFailure.FileSystem)
        }
        val raw = query.path.trim()
        if (raw.isEmpty() || '\u0000' in raw) {
            return DirectoryValidationResult.Failure(DirectoryQueryFailure.InvalidPath)
        }
        val resolved = when {
            raw == "~" -> "/home/${desc.hostname}"
            raw.startsWith("~/") -> "/home/${desc.hostname}/${raw.removePrefix("~/")}"
            raw == "." -> query.launchBaseDirectory.trim().ifEmpty { "/home/${desc.hostname}" }
            else -> raw
        }
        return DirectoryValidationResult.Directory(resolved)
    }

    override suspend fun projectNotification(signal: AgentNotificationSignal): Notification? = when (signal) {
        is AgentNotificationSignal.AskUserCreated -> {
            val record = sessions.getAgentRecord(signal.agentId) ?: return null
            if (record.rootAgentId != signal.rootAgentId) return null
            val storage = sessions.storageOrNull(signal.agentId) ?: return null
            val latest = storage.latestIndex()
            if (latest < 0) return null
            val snapshot = storage.getLastCommitsIn(0..latest, setOf(AgentCommitType.AskUserSnapshot), 1)
                .singleOrNull()?.commit as? AskUserSnapshot ?: return null
            snapshot.entries.firstOrNull { it.askId == signal.askId }
                ?.let { Notification.AskUserCreated(signal.rootAgentId, it, signal.agentId) }
        }
        is AgentNotificationSignal.StopAssistantMessage -> {
            if (signal.commitIndex < 0) return null
            val record = sessions.getAgentRecord(signal.agentId) ?: return null
            if (record.rootAgentId != signal.rootAgentId) return null
            val storage = sessions.storageOrNull(signal.agentId) ?: return null
            val commit = storage.getCommitExact(
                signal.commitIndex,
                setOf(AgentCommitType.AssistantMessageCommentary, AgentCommitType.AssistantMessageFinal),
            )?.commit as? StableAssistantMessage ?: return null
            Notification.Stop.AssistantMessage(signal.rootAgentId, commit, signal.agentId)
        }
        is AgentNotificationSignal.StopUnhandledError ->
            Notification.Stop.UnhandledError(signal.rootAgentId, signal.message, signal.agentId)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun startScheduleRunner(eventBus: AgentEventBus) {
        scheduleRunnerJob = persistenceScope.launchBackendRunner("schedule", { stopping }, runnerFailure) {
            runBackendRunnerLoop({ stopping }, { error ->
                BackendLogger.error(error) { "Schedule runner failed; will retry." }
            }) {
                val wakeTarget = scheduleRepository.nextTriggerAt.transformLatest { nextTrigger ->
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
                val fireTime = dependencies.clock.now()
                val due = scheduleRepository.listDue(fireTime)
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
                                scheduleRepository.delete(record.scheduleId)
                            } else {
                                retryNeeded = true
                            }
                            false
                        }
                        if (delivered) {
                            val cronExpr = record.cron
                            if (cronExpr == null) {
                                scheduleRepository.delete(record.scheduleId)
                            } else {
                                val nextAt = try {
                                    nextCronTriggerAt(cronExpr, maxOf(fireTime, record.triggerAt))
                                } catch (cancellation: CancellationException) {
                                    throw cancellation
                                } catch (_: Exception) {
                                    null
                                }
                                if (nextAt == null) {
                                    scheduleRepository.delete(record.scheduleId)
                                } else {
                                    scheduleRepository.advance(record.scheduleId, nextAt)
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
                        } catch (_: Exception) {
                            // Will retry after short backoff.
                        } finally {
                            try {
                                if (sessions.pendingAwaitDeadlines.value[agentId] == expected) delay(200.milliseconds)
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
        stopping = true
        scheduleRunnerJob?.cancel()
        awaitDeadlineRunnerJob?.cancel()
        scheduleRunnerJob?.join()
        awaitDeadlineRunnerJob?.join()
        sessions.closeAllSessions()
    }

    override suspend fun closeAndDrain(): Unit = withContext(NonCancellable) {
        drainMutex.withLock {
            val result = drainResult ?: runCatching {
                stopping = true
                scheduleRunnerJob?.cancel()
                awaitDeadlineRunnerJob?.cancel()
                closeBackendResources(
                    null,
                    { scheduleRunnerJob?.join() },
                    { awaitDeadlineRunnerJob?.join() },
                    { sessions.closeAllSessions() },
                    { persistenceScope.cancelAndJoin() },
                )
            }.also { drainResult = it }
            result.getOrThrow()
        }
    }
}

internal suspend fun <R> withInMemoryBackendServices(
    home: Path,
    codexHome: Path,
    agentsHome: Path,
    defaults: BackendSettings = defaultBackendSettings(),
    createLoginClient: () -> LoginClient = { OpenAiLoginClient() },
    createClient: (OpenAiAuthStore) -> Client = { OpenAiClient(it) },
    createTitleGenerator: (Client) -> SessionTitleGenerator = { OpenAiSessionTitleGenerator(it) },
    checkAdmission: () -> Unit = {},
    clock: Clock = Clock.System,
    broker: MqBroker = InMemoryMqBroker(),
    streamService: StreamService = InMemoryStreamService(),
    store: InMemorySessionStore = InMemorySessionStore(),
    scheduleRepository: InMemoryScheduleRepository = InMemoryScheduleRepository(),
    onPersistenceCreated: suspend (InMemoryBackendPersistence) -> Unit = {},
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
        InMemoryBackendPersistence(
            owner = owner,
            dependencies = dependencies,
            checkAdmission = admission,
            broker = activeBroker,
            store = store,
            scheduleRepository = scheduleRepository,
        ).also { onPersistenceCreated(it) }
    },
    block = block,
)
