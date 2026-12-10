@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot

import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.agentsession.inmemory.InMemoryUnifiedSessionCatalog
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery

import io.github.stream29.kodex.cli.auth.ProviderRepository
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentruntime.contract.AgentStopEvent
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.nextCronTriggerAt
import io.github.stream29.kodex.agentsession.contract.DefaultKodexSessionTtl
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.inmemory.InMemoryKodexSessionRepository
import io.github.stream29.kodex.agentsession.inmemory.InMemoryScheduleRepository
import io.github.stream29.kodex.agentsession.inmemory.InMemorySessionStore
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.cli.sessiontitle.OpenAiSessionTitleGenerator
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.rpc.contract.GlobalRpc
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.rpc.models.DirectoryListResult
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

internal const val FixtureDaemonId = TestDaemonId
internal val FixtureCwd = AgentCwd(FixtureDaemonId, "/home/fixture")
internal val FixtureProvider = AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))

internal suspend fun testLlmProviderRepository(): ProviderRepository =
    io.github.stream29.kodex.cli.auth.InMemoryProviderRepository().apply {
        upsertCodexApi(io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest(
            label = "Test Fixture Provider",
            baseUrl = "https://fixture.invalid/v1",
            apiKey = "sk-fixture-0000",
            capabilities = setOf(io.github.stream29.kodex.app.settings.contract.ProviderCapability.Llm),
        ), now = Clock.System.now())
    }
internal val FixtureAgentSettings = KodexAgentSettings(FixtureCwd, runner = AgentRunnerSettings.Responses(FixtureProvider))

internal suspend fun KodexSessionRepository.seedTestAgent(cwd: AgentCwd = FixtureCwd, config: AgentProviderConfig = FixtureProvider) =
    create(cwd, config)

internal suspend fun InMemoryKodexSessionRepository.seedTestChild(parent: AgentId, cwd: AgentCwd = FixtureCwd) =
    createChild(parent, cwd, FixtureProvider)

internal suspend fun GlobalRpc.spawnTestSession(
    cwd: String = "/home/fixture",
    environmentId: String = FixtureDaemonId,
): AgentId =
    when (val result = spawnSession(SessionSpawnRequest(AgentCwd(environmentId, if (cwd == ".") "/home/fixture" else cwd)))) {
        is SessionSpawnResult.Created -> result.rootAgentId
        is SessionSpawnResult.Rejected -> error("Test session creation failed: ${result.reason}")
    }

internal class InMemoryBackendPersistence(
    owner: CoroutineScope,
    private val dependencies: KodexAgentDependencies,
    private val checkAdmission: () -> Unit = {},
    private val store: InMemorySessionStore = InMemorySessionStore(),
    override val scheduleRepository: InMemoryScheduleRepository = InMemoryScheduleRepository(),
    sessionTtl: Duration = DefaultKodexSessionTtl,
    override val agentSql: BackendAgentSqlService? = null,
    override val acpClientConfigService: AcpClientConfigService? = null,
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
    private val perGroupNonces = MutableStateFlow<Map<AgentCwd, Long>>(emptyMap())
    private val remoteEnvironments = MutableStateFlow(listOf(
        EnvironmentDescriptor(
            EnvironmentId(FixtureDaemonId), "Fixture daemon", OsPlatform.Linux, "fixture",
            EnvironmentCapabilities(), EnvironmentStatus.Online, ConnectionGeneration(1),
        ),
    ))
    private var remoteDirectoryValidator: (suspend (String, DirectoryQuery) -> DirectoryValidationResult)? = null

    fun upsertRemoteEnvironment(descriptor: EnvironmentDescriptor) {
        remoteEnvironments.update { current ->
            val filtered = current.filterNot { it.environmentId == descriptor.environmentId }
            filtered + descriptor
        }
    }

    fun setRemoteDirectoryValidator(validator: (suspend (String, DirectoryQuery) -> DirectoryValidationResult)?) {
        remoteDirectoryValidator = validator
    }

    val sessions: InMemoryKodexSessionRepository = persistenceScope.InMemoryKodexSessionRepository(
        dependencies = dependencies,
        sessionTtl = sessionTtl,
        store = store,
        onDelete = { deletedIds -> scheduleRepository.deleteForAgents(deletedIds) },
        onSessionGroupsChanged = { affectedGroups ->
            groupsNonceFlow.update { it + 1L }
            perGroupNonces.update { current ->
                val updated = current.toMutableMap()
                for (group in affectedGroups) {
                    updated[group] = (updated[group] ?: 0L) + 1L
                }
                updated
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

        override suspend fun create(cwd: AgentCwd, providerConfig: AgentProviderConfig): AgentId {
            ensureAdmission()
            return sessions.create(cwd, providerConfig)
        }

        override suspend fun createAgentFork(
            sourceAgentId: AgentId,
            expectedOwner: KodexAgentSession?,
            untilExclusive: Int?,
            expectedCacheNonce: Long?,
        ) = run {
            ensureAdmission()
            sessions.createAgentFork(sourceAgentId, expectedOwner, untilExclusive, expectedCacheNonce)
        }

        override suspend fun delete(rootAgentId: AgentId) {
            ensureAdmission()
            sessions.delete(rootAgentId)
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
        cwd: AgentCwd,
        providerConfig: AgentProviderConfig,
        expectedOwner: KodexAgentSession?,
    ): StoredAgent {
        ensureAdmission()
        return sessions.createChild(parentAgentId, cwd, providerConfig, expectedOwner)
    }

    override suspend fun discardUninitializedChild(agentId: AgentId): Boolean =
        sessions.discardUninitializedChild(agentId)

    override suspend fun markChildCompleted(agentId: AgentId): AgentId? =
        sessions.markChildCompleted(agentId)

    override val sessionGroupsNonce: Flow<Long> = groupsNonceFlow.asStateFlow()
    private val unifiedCatalog = InMemoryUnifiedSessionCatalog(sessions, scheduleRepository, ::getEnvironments)
    override val unifiedSessionCatalogNonce: Flow<Long> get() = unifiedCatalog.changes(sessionGroupsNonce, getEnvironmentsFlow())
    override suspend fun listSessionGroupHeads() = unifiedCatalog.heads()
    override suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery) = unifiedCatalog.page(query)
    override suspend fun listTaskSessions(query: UnifiedTasksQuery) = unifiedCatalog.tasks(query)

    override suspend fun listSubagents(agentId: AgentId): SubagentsSnapshot? {
        val neighborhood = sessions.readAgentNeighborhood(agentId) ?: return null
        val running = sessions.turnStore.listActiveAgentIds()
        val online = getEnvironments().map { it.environmentId.value }.toSet()
        fun project(row: StoredAgentSummary): SubagentSummary {
            val agent = row.identity
            val active = agent.agentId in running
            return SubagentSummary(
                agent.agentId, agent.parentAgentId, agent.rootAgentId, row.name, row.cwd, row.providerConfig,
                if (active) TaskSessionStatus.Running else TaskSessionStatus.Idle,
                active, agent.completed, row.updatedAt, row.cwd.environmentId in online,
            )
        }
        return SubagentsSnapshot(neighborhood.children.map(::project), neighborhood.parent?.let(::project))
    }

    override fun sessionGroupNonce(cwd: AgentCwd): Flow<Long> = flow {
        var last: Long? = null
        combine(perGroupNonces, sessions.openSessions) { map, _ ->
            map[cwd] ?: 0L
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
        val grouped = entries.groupBy { it.cwd }
        return grouped.entries.map { (groupKey, groupEntries) ->
            BackendSessionGroupSummary(
                cwd = groupKey,
                latestUpdatedAt = groupEntries.mapNotNull { it.lastActivityAt }.maxOrNull(),
                hasRunning = groupEntries.any { it.running },
                hasUnarchived = groupEntries.any { !it.archived },
            )
        }.sortedWith(
            compareByDescending<BackendSessionGroupSummary> { it.latestUpdatedAt }
                .thenBy { it.cwd.environmentId }
                .thenBy { it.cwd.path },
        )
    }

    override suspend fun listManagedSchedules(): List<ManagedScheduleEntry> {
        ensureAdmission()
        return sessions.listManagedSchedules(
            scheduleRepository,
            getEnvironments().filter { it.status == EnvironmentStatus.Online }.map { it.environmentId.value }.toSet(),
        )
    }

    override suspend fun listSessionsInGroup(
        cwd: AgentCwd,
        includeArchived: Boolean,
        limit: Int?,
    ): BackendSessionGroupPage {
        ensureAdmission()
        val entries = sessions.listEntries(includeArchived = includeArchived).filter { it.cwd == cwd }.sortedWith(
            compareByDescending<io.github.stream29.kodex.agentsession.contract.KodexSessionEntry> { it.lastActivityAt }
                .thenByDescending { it.rootAgentId },
        )
        val shown = if (limit != null && limit >= 0) entries.take(limit) else entries
        val hidden = (entries.size - shown.size).coerceAtLeast(0)
        return BackendSessionGroupPage(
            entries = shown,
            hiddenCount = hidden,
        )
    }

    override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
        ensureAdmission()
        return remoteEnvironments.value
    }

    override fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> = remoteEnvironments.asStateFlow()

    override suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        ensureAdmission()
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
        return changed
    }

    override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor? {
        ensureAdmission()
        val trimmed = displayName.trim()
        var updated: EnvironmentDescriptor? = null
        remoteEnvironments.update { current ->
            current.map { desc ->
                if (desc.environmentId == environmentId && desc.status != EnvironmentStatus.Revoked) {
                    desc.copy(displayName = trimmed).also { updated = it }
                } else {
                    desc
                }
            }
        }
        return updated
    }

    override suspend fun validateEnvironmentDirectory(
        environmentId: String,
        query: DirectoryQuery,
    ): DirectoryValidationResult? {
        ensureAdmission()
        val desc = remoteEnvironments.value.firstOrNull { it.environmentId.value == environmentId }
        when (desc?.status) {
            null -> return DirectoryValidationResult.Failure(DirectoryQueryFailure.UnknownEnvironment)
            EnvironmentStatus.Offline -> return DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
            EnvironmentStatus.Revoked -> return DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentRevoked)
            EnvironmentStatus.Online -> Unit
        }
        remoteDirectoryValidator?.let { return it(environmentId, query) }
        val raw = query.path.trim()
        if (raw.isEmpty() || '\u0000' in raw) {
            return DirectoryValidationResult.Failure(DirectoryQueryFailure.InvalidPath)
        }
        val base = query.launchBaseDirectory
        if (base.isNotEmpty() && !base.startsWith("/")) {
            return DirectoryValidationResult.Failure(DirectoryQueryFailure.InvalidLaunchBase)
        }
        val resolved = when {
            raw == "~" -> "/home/${desc.hostname}"
            raw.startsWith("~/") -> "/home/${desc.hostname}/${raw.removePrefix("~/")}"
            raw == "." -> base.ifEmpty { "/home/${desc.hostname}" }
            raw == "not-a-directory" -> return DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory)
            raw.startsWith('/') || base.isEmpty() -> raw
            else -> "${base.trimEnd('/')}/$raw"
        }
        return DirectoryValidationResult.Directory(resolved)
    }

    override suspend fun listEnvironmentDirectories(environmentId: String, query: DirectoryQuery): DirectoryListResult =
        when (val result = validateEnvironmentDirectory(environmentId, query)) {
            is DirectoryValidationResult.Directory -> DirectoryListResult.Directories(result.path, null, emptyList())
            is DirectoryValidationResult.Failure -> DirectoryListResult.Failure(result.reason, result.parentDirectory)
            null -> DirectoryListResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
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
                    val agentId = record.agentId
                    ensureOpen()
                    if (!scheduleAdmissionOpen()) {
                        hadDeliveryFailure = true
                        break
                    }
                    val shouldBackoff = withContext(NonCancellable) {
                        var retryNeeded = false
                        val delivered = try {
                            eventBus.submitScheduleTrigger(
                                agentId = agentId,
                                scheduleId = record.scheduleId,
                                description = record.description,
                            )
                            true
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (deliveryFailure: Exception) {
                            val targetMissing = try {
                                sessions.getAgentRecord(agentId) == null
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
    createTitleGenerator: ((Client) -> SessionTitleGenerator)? = null,
    checkAdmission: () -> Unit = {},
    clock: Clock = Clock.System,
    providerRepository: ProviderRepository? = null,
    openOAuthListener: suspend (CoroutineScope, io.github.stream29.kodex.rpc.models.OAuthTarget, List<String>) -> OAuthLoopbackListener = { _, _, _ ->
        error("OAuth listener not configured in test.")
    },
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
    createTitleGenerator = createTitleGenerator?.let { factory -> { client, _ -> factory(client) } },
    checkAdmission = checkAdmission,
    clock = clock,
    providerRepository = providerRepository,
    openOAuthListener = openOAuthListener,
    createPersistence = { owner, dependencies, admission ->
        InMemoryBackendPersistence(
            owner = owner,
            dependencies = dependencies,
            checkAdmission = admission,
            store = store,
            scheduleRepository = scheduleRepository,
        ).also { onPersistenceCreated(it) }
    },
    block = block,
)
