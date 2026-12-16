@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.test

import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agenteventbus.AskUserAnswerTransaction
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.getAgentAncestry
import io.github.stream29.kodex.agentsession.inmemory.InMemoryKodexSessionRepository
import io.github.stream29.kodex.agentsession.inmemory.InMemoryScheduleRepository
import io.github.stream29.kodex.agentsession.inmemory.InMemorySessionStore
import io.github.stream29.kodex.agentsession.inmemory.InMemoryUnifiedSessionCatalog
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentsession.test.withTestToolSet
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderSelection
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.TurnAlreadyActiveException
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.CatalogReadResult
import io.github.stream29.kodex.app.sessioncatalog.contract.TabLookup
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.TabsSnapshot
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.project
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.UpsertApiKeyProviderRequest
import io.github.stream29.kodex.cli.auth.InMemoryProviderRepository
import io.github.stream29.kodex.cli.auth.ProviderMutationResult
import io.github.stream29.kodex.cli.auth.ProviderRepository
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsPersistence
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as ModelClient
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.rpc.models.BackendChildDirectory
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.Notification
import io.github.stream29.kodex.rpc.models.NotificationHook
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import io.github.stream29.kodex.rpc.server.toSubagentSummary
import io.github.stream29.kodex.rpc.server.AgentInvocationVerifier
import io.github.stream29.kodex.rpc.server.BackendAgentSqlService
import io.github.stream29.kodex.rpc.server.BackendEnvironmentShells
import io.github.stream29.kodex.rpc.server.BackendPersistence
import io.github.stream29.kodex.rpc.server.BackendWorkspaceFiles
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.InMemoryBackendEnvironmentShells
import io.github.stream29.kodex.rpc.server.StreamingContentReader
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/**
 * Creates a stateless in-memory [BackendPersistence] wired with T18a's in-memory session store,
 * [InMemoryTurnStore] and [InMemoryStreamingStore].
 */
public fun createInMemoryBackendPersistence(
    owner: CoroutineScope,
    dependencies: KodexAgentDependencies,
    checkAdmission: () -> Unit = {},
    additionalDaemons: List<String> = emptyList(),
    publishNotification: (Notification) -> Unit = {},
    workspaceFiles: BackendWorkspaceFiles? = null,
): BackendPersistence = TestInMemoryBackendPersistence(
    owner = owner,
    dependencies = dependencies,
    checkAdmission = checkAdmission,
    additionalDaemons = additionalDaemons,
    publishNotification = publishNotification,
    workspaceFiles = workspaceFiles,
)

/**
 * Runs T16b's stateless [withBackendServicesWithPersistence] backed by an in-memory
 * [BackendPersistence], typed single-stream [InMemoryStreamingStore], and T16e notification hooks.
 */
public suspend fun <R> withInMemoryBackendServices(
    settingsPersistence: UnifiedSettingsPersistence = InMemorySettingsPersistence(),
    defaults: BackendSettings = defaultBackendSettings(),
    createLoginClient: () -> LoginClient = { OpenAiLoginClient() },
    createClient: () -> ModelClient = { OpenAiClient() },
    checkAdmission: () -> Unit = {},
    clock: Clock = Clock.System,
    additionalDaemons: List<String> = emptyList(),
    providerRepository: ProviderRepository? = null,
    seedDefaultProvider: Boolean = true,
    seed: suspend CoroutineScope.(KodexSessionRepository) -> Unit = {},
    workspaceFiles: BackendWorkspaceFiles? = null,
    executeFrontendErrorHook: (suspend (NotificationHook, String) -> Unit)? = null,
    block: suspend CoroutineScope.(BackendServices) -> R,
): R {
    var seededProviderId: String? = null
    val activeProviderRepository = providerRepository ?: InMemoryProviderRepository().also { repo ->
        if (seedDefaultProvider) {
            val result = repo.upsertApiKey(
                UpsertApiKeyProviderRequest(
                    label = "Fixture Provider",
                    baseUrl = "https://fixture.invalid/v1",
                    apiKey = "sk-fixture-000000",
                    capabilities = setOf(ProviderCapability.Llm),
                ),
                clock.now(),
            )
            seededProviderId = (result as? ProviderMutationResult.Success)?.record?.id
        }
    }
    val effectiveDefaults = if (seededProviderId != null) {
        defaults.copy(
            newSession = defaults.newSession.let { settings ->
                val provider = settings.providerConfig as? AgentProviderSelection.Responses
                if (provider != null && provider.providerId == null) settings.copy(providerConfig = provider.copy(providerId = seededProviderId))
                else settings
            },
        )
    } else {
        defaults
    }
    val notificationSink = AtomicReference<(Notification) -> Unit>({})
    return withBackendServicesWithPersistence(
        defaults = effectiveDefaults,
        createLoginClient = createLoginClient,
        createClient = createClient,
        checkAdmission = checkAdmission,
        clock = clock,
        providerRepository = activeProviderRepository,
        settingsPersistence = settingsPersistence,
        executeFrontendErrorHook = executeFrontendErrorHook,
        createPersistence = { owner, dependencies, admission ->
            TestInMemoryBackendPersistence(
                owner = owner,
                dependencies = dependencies,
                checkAdmission = admission,
                additionalDaemons = additionalDaemons,
                publishNotification = { notificationSink.get().invoke(it) },
                workspaceFiles = workspaceFiles,
            ).also { persistence ->
                owner.seed(persistence.sessionRepository)
            }
        },
        block = { services ->
            notificationSink.set { services.publishNotification(it) }
            block(services)
        },
    )
}

internal class TestInMemoryBackendPersistence(
    owner: CoroutineScope,
    dependencies: KodexAgentDependencies,
    private val checkAdmission: () -> Unit,
    additionalDaemons: List<String> = emptyList(),
    private val publishNotification: (Notification) -> Unit = {},
    private val executionReconfigureHooks: ExecutionReconfigureHooks = ExecutionReconfigureHooks.NoOp,
    override val workspaceFiles: BackendWorkspaceFiles? = null,
) : BackendPersistence {
    private val persistenceScope = CoroutineScope(owner.coroutineContext.minusKey(Job) + SupervisorJob())
    private val drainMutex = Mutex()
    private var drainResult: Result<Unit>? = null

    @Volatile
    private var stopping = false
    private var scheduleRunnerJob: Job? = null
    override val runnerFailure: CompletableDeferred<Throwable> = CompletableDeferred()
    override val agentSql: BackendAgentSqlService? = null

    private val daemons = MutableStateFlow(
        (listOf(TestDaemonId) + additionalDaemons).map { id ->
            EnvironmentDescriptor(
                EnvironmentId(id), "Fixture daemon $id", OsPlatform.Linux, id,
                EnvironmentStatus.Online, ConnectionGeneration(1),
            )
        },
    )

    private val wakeupMutex = Mutex()
    private val activeWorkers = mutableSetOf<AgentId>()
    private val pendingWakeups = mutableSetOf<AgentId>()

    private val ownedTurnStore: TurnStore = dependencies.turnStore ?: InMemoryTurnStore(
        nowMs = { dependencies.clock.now().toEpochMilliseconds() },
        onWakeup = ::scheduleWakeup,
    )
    private val ownsTurnStore: Boolean = dependencies.turnStore == null

    private val effectiveDependencies: KodexAgentDependencies = KodexAgentDependencies(
        client = dependencies.client,
        modelCatalog = dependencies.modelCatalog,
        contextSettings = dependencies.contextSettings,
        clock = dependencies.clock,
        turnStore = ownedTurnStore,
        remoteContextProvider = dependencies.remoteContextProvider,
        additionalToolSpecs = dependencies.additionalToolSpecs,
        registeredEnvironmentNames = dependencies.registeredEnvironmentNames,
        providerResolver = dependencies.providerResolver,
        modelResolver = dependencies.modelResolver,
        acpProviderFactory = dependencies.acpProviderFactory,
        toolSetFactory = dependencies.toolSetFactory,
        loadAgentPath = ::loadAgentPath,
        readCompletionStatus = ::readCompletionStatus,
        availableShellsProvider = dependencies.availableShellsProvider,
    ).withTestToolSet()

    internal val streamingStore: InMemoryStreamingStore = InMemoryStreamingStore(ownedTurnStore)
    override val streamingContentReader: StreamingContentReader get() = streamingStore
    override val environmentShells: BackendEnvironmentShells = InMemoryBackendEnvironmentShells { daemons.value }
    override val invocationVerifier: AgentInvocationVerifier = AgentInvocationVerifier { _, _ -> true }

    private val groupsNonceFlow = MutableStateFlow(1L)
    private val notifySessionGroupsChanged: (Set<AgentCwd>) -> Unit = {
        groupsNonceFlow.update { it + 1L }
    }

    private val sessionStore = InMemorySessionStore()
    private val schedules = InMemoryScheduleRepository(
        clock = effectiveDependencies.clock,
        store = sessionStore,
        onSessionGroupsChanged = notifySessionGroupsChanged,
    )
    override val scheduleRepository: ScheduleRepository = schedules

    private val delegateSessions: InMemoryKodexSessionRepository = persistenceScope.InMemoryKodexSessionRepository(
        dependencies = effectiveDependencies,
        store = sessionStore,
        executionReconfigureHooks = executionReconfigureHooks,
        onDelete = { deletedIds -> schedules.deleteForAgents(deletedIds) },
        onSessionGroupsChanged = notifySessionGroupsChanged,
    )

    override val sessionRepository: KodexSessionRepository = StatelessSessionRepositoryAdapter(
        delegate = delegateSessions,
        turnStore = ownedTurnStore,
    )

    private suspend fun loadAgentPath(agentId: AgentId): List<Int> {
        val agent = checkNotNull(delegateSessions.getAgentRecord(agentId)) { "Missing agent $agentId." }
        return delegateSessions.getAgentAncestry(agent).map { it.value }
    }

    private suspend fun readCompletionStatus(agentId: AgentId) = delegateSessions.getAgentRecord(agentId)?.completionStatus

    override val answerTransaction: AskUserAnswerTransaction =
        AskUserAnswerTransaction { storage, askId, response, expectedRevertClock ->
            val agentId = checkNotNull(storage.agentId) { "Agent storage has no AgentId." }
            delegateSessions.answer(agentId, askId, response, expectedRevertClock = expectedRevertClock)
        }

    override suspend fun listManagedSchedules(): List<ManagedScheduleEntry> {
        ensureAdmission()
        return delegateSessions.listManagedSchedules(
            scheduleRepository,
            getEnvironments().filter { it.status == EnvironmentStatus.Online }.map { it.environmentId.value }.toSet(),
        )
    }

    override fun ensureAdmission() {
        persistenceScope.ensureActive()
        check(!stopping) { "Backend is stopping." }
        checkAdmission()
    }

    private val unifiedCatalog = InMemoryUnifiedSessionCatalog(delegateSessions, scheduleRepository, ::getEnvironments)
    override val unifiedSessionCatalogNonce: Flow<Long>
        get() = unifiedCatalog.changes(groupsNonceFlow, getEnvironmentsFlow())
    override suspend fun readCatalog(query: CatalogReadQuery): CatalogReadResult =
        query.project(unifiedCatalog.entries())

    override suspend fun readTabs(query: TabsQuery): TabsSnapshot {
        ensureAdmission()
        val active = ownedTurnStore.listActiveAgents()
        val metadata = delegateSessions.readAgentMetadata(query.agentIds)
        return TabsSnapshot(query.agentIds.map { id ->
            val neighborhood = metadata[id] ?: return@map TabLookup.NotFound(id)
            val selected = checkNotNull(neighborhood.selected)
            TabLookup.Found(
                agentId = id,
                rootAgentId = selected.identity.rootAgentId,
                parentAgentId = selected.identity.parentAgentId,
                name = selected.name,
                cwd = selected.cwd,
                lifecycle = neighborhood.selectedSessionLifecycle,
                completionStatus = selected.identity.completionStatus,
                running = id in active,
                hasError = selected.hasError,
            )
        })
    }

    override suspend fun listSessionGroupHeads() = unifiedCatalog.heads()
    override suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery) = unifiedCatalog.page(query)
    override suspend fun listTaskSessions(query: UnifiedTasksQuery) = unifiedCatalog.tasks(query)

    override suspend fun listSubagents(agentId: AgentId, query: io.github.stream29.kodex.rpc.models.SubagentsQuery): SubagentsSnapshot? {
        ensureAdmission()
        val neighborhood = delegateSessions.readAgentNeighborhood(agentId, query.metadataOnly) ?: return null
        val active = ownedTurnStore.listActiveAgents()
        val online = getEnvironments().filter { it.status == EnvironmentStatus.Online }.map { it.environmentId.value }.toSet()
        val limit = query.idleLimit ?: 20
        var idle = 0
        val page = neighborhood.children.filter { query.includeCompleted || !it.identity.completed }
            .map { it.toSubagentSummary(active, online) }
            .sortedWith(compareBy<SubagentSummary> { it.status }.thenByDescending { it.updatedAt }.thenByDescending { it.agentId })
            .filter { it.status != TaskSessionStatus.Idle || idle++ < limit }
        return SubagentsSnapshot(
            children = page,
            parent = neighborhood.parent?.toSubagentSummary(active, online),
            hiddenIdleCount = (idle - limit).coerceAtLeast(0),
            selected = neighborhood.selected?.toSubagentSummary(active, online),
            selectedSessionLifecycle = neighborhood.selectedSessionLifecycle,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun startScheduleRunner(eventBus: AgentEventBus) {
        scheduleRunnerJob = persistenceScope.launch {
            while (!stopping) {
                try {
                    val wakeTarget = schedules.changesNonce.transformLatest {
                        val nextTrigger = schedules.listAll().minOfOrNull { it.triggerAt } ?: return@transformLatest
                        val wait = nextTrigger - effectiveDependencies.clock.now()
                        if (wait.isPositive()) delay(wait)
                        emit(nextTrigger)
                    }.first()
                    if (stopping) break
                    val now = effectiveDependencies.clock.now()
                    val due = schedules.listAll().filter { it.triggerAt <= now }
                    if (due.isEmpty()) {
                        if (now < wakeTarget) delay(wakeTarget - now + 1.milliseconds)
                        continue
                    }
                    for (record in due) {
                        if (stopping) break
                        val agentId = record.agentId
                        val delivered = try {
                            if (delegateSessions.getAgentRecord(agentId) == null) {
                                schedules.delete(record.scheduleId)
                                false
                            } else {
                                val eventId = record.nextFireEventId
                                    ?: DynamicEventId.Fired(record.scheduleId, 1L).encode()
                                val targetEpoch = eventBus.controlSubmission.targetEpoch(agentId)
                                val admission = eventBus.controlSubmission.submitControl(
                                    agentId = agentId,
                                    command = TurnControl.Steer(
                                        commandId = "event:$eventId:${agentId.value}",
                                        targetEpoch = targetEpoch,
                                        events = listOf(StableScheduleEvent(record.scheduleId, record.description)),
                                        sourceEventId = eventId,
                                        ownerAgentId = agentId,
                                    ),
                                    deduplicationScope = ControlDeduplicationScope.System,
                                )
                                check(admission.isAccepted) { "Schedule trigger control admission rejected: $admission" }
                                true
                            }
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {
                            if (delegateSessions.getAgentRecord(agentId) == null) {
                                schedules.delete(record.scheduleId)
                            }
                            false
                        }
                        if (delivered) {
                            try {
                                schedules.fireNow(record.scheduleId, maxOf(now, record.triggerAt))
                            } catch (cancellation: CancellationException) {
                                throw cancellation
                            } catch (_: Exception) {
                                schedules.delete(record.scheduleId)
                            }
                        }
                    }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (_: Exception) {
                    delay(100.milliseconds)
                }
            }
        }
    }

    private fun scheduleWakeup(agentId: AgentId) {
        if (stopping) return
        persistenceScope.launch {
            val shouldStart = wakeupMutex.withLock {
                if (stopping) return@withLock false
                if (agentId in activeWorkers) {
                    pendingWakeups += agentId
                    false
                } else {
                    activeWorkers += agentId
                    true
                }
            }
            if (!shouldStart) return@launch
            try {
                while (!stopping) {
                    drainAgentControls(agentId)
                    val rerun = wakeupMutex.withLock {
                        if (!stopping && pendingWakeups.remove(agentId)) true
                        else {
                            activeWorkers -= agentId
                            false
                        }
                    }
                    if (!rerun) break
                }
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    wakeupMutex.withLock {
                        activeWorkers -= agentId
                        pendingWakeups -= agentId
                    }
                }
                throw cancelled
            }
        }
    }

    private suspend fun drainAgentControls(agentId: AgentId) {
        if (stopping) return
        val record = delegateSessions.getAgentRecord(agentId) ?: return
        if (ownedTurnStore.listControlsWithVersion(agentId).commands.isEmpty()) return
        val storage = sessionRepository.getAgentStorage(agentId) as? MutableObservableKodexAgentStorage ?: return
        val beforeHead = storage.currentHead()
        val runtime = buildMasterAgentRuntime(
            storage = storage,
            answerAskUser = { askId, response -> delegateSessions.answer(agentId, askId, response) },
            dependencies = effectiveDependencies,
            turnStore = ownedTurnStore,
            streamPublisher = streamingStore,
            executionReconfigureHooks = executionReconfigureHooks,
            isSubagent = record.parentAgentId != null,
        )
        val turnErrorSeen = kotlinx.coroutines.CompletableDeferred<Unit>()
        val errorCollector = persistenceScope.launch(start = CoroutineStart.UNDISPATCHED) {
            ownedTurnStore.subscribeTurnErrors().collect { (sourceId, turnError) ->
                if (sourceId != agentId) return@collect
                turnErrorSeen.complete(Unit)
                publishNotification(Notification.Stop.UnhandledError(record.rootAgentId, turnError.message, agentId))
            }
        }
        try {
            runtime.drainControls()
            val afterHead = storage.currentHead()
            if (afterHead.revertClock == beforeHead.revertClock && afterHead.headIndex > beforeHead.headIndex) {
                val assistant = storage.getLastCommitsIn(
                    (beforeHead.headIndex + 1)..afterHead.headIndex,
                    setOf(AgentCommitType.AssistantMessageFinal),
                    limit = 1,
                    expectedRevertClock = afterHead.revertClock,
                ).lastOrNull()?.commit as? StableAssistantMessage
                if (assistant != null) {
                    publishNotification(Notification.Stop.AssistantMessage(record.rootAgentId, assistant, agentId))
                }
            }
        } catch (_: TurnAlreadyActiveException) {
            // Another worker already holds the lease for this Agent.
        } catch (cancelled: CancellationException) {
            if (stopping) throw cancelled
        } catch (failure: Exception) {
            val afterHead = storage.currentHead()
            val wroteError = afterHead.revertClock == beforeHead.revertClock &&
                afterHead.headIndex > beforeHead.headIndex &&
                storage.getLastCommitsIn(
                    (beforeHead.headIndex + 1)..afterHead.headIndex,
                    setOf(AgentCommitType.Error),
                    limit = 1,
                    expectedRevertClock = afterHead.revertClock,
                ).isNotEmpty()
            if (wroteError) {
                kotlinx.coroutines.withTimeoutOrNull(1_000L) { turnErrorSeen.await() }
            } else if (!stopping && !turnErrorSeen.isCompleted) {
                publishNotification(Notification.Stop.UnhandledError(record.rootAgentId, failure.message, agentId))
            }
        } finally {
            errorCollector.cancel()
        }
    }

    override suspend fun shutdownSessions(): Unit = withContext(NonCancellable) {
        stopping = true
        scheduleRunnerJob?.cancel()
        scheduleRunnerJob?.join()
        sessionRepository.closeAllSessions()
    }

    override suspend fun getEnvironments(): List<EnvironmentDescriptor> = daemons.value

    override fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> = daemons.asStateFlow()

    override suspend fun revokeEnvironment(environmentId: EnvironmentId): Boolean {
        ensureAdmission()
        var changed = false
        daemons.update { current ->
            current.map { desc ->
                if (desc.environmentId == environmentId && desc.status != EnvironmentStatus.Revoked) {
                    changed = true
                    desc.copy(status = EnvironmentStatus.Revoked, connectionGeneration = null)
                } else desc
            }
        }
        return changed
    }

    override suspend fun renameEnvironment(environmentId: EnvironmentId, displayName: String): EnvironmentDescriptor? {
        ensureAdmission()
        val trimmed = displayName.trim()
        var updated: EnvironmentDescriptor? = null
        daemons.update { current ->
            current.map { desc ->
                if (desc.environmentId == environmentId && desc.status != EnvironmentStatus.Revoked) {
                    desc.copy(displayName = trimmed).also { updated = it }
                } else desc
            }
        }
        return updated
    }

    override suspend fun validateEnvironmentDirectory(
        environmentId: String,
        query: DirectoryQuery,
    ): DirectoryValidationResult {
        ensureAdmission()
        val norm = environmentId.trim()
        val descriptor = daemons.value.firstOrNull { it.environmentId.value == norm }
        when (descriptor?.status) {
            null -> return DirectoryValidationResult.Failure(DirectoryQueryFailure.UnknownEnvironment)
            EnvironmentStatus.Offline -> return DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentOffline)
            EnvironmentStatus.Revoked -> return DirectoryValidationResult.Failure(DirectoryQueryFailure.EnvironmentRevoked)
            EnvironmentStatus.Online -> Unit
        }
        val raw = query.path.trim()
        if (raw.isEmpty() || '\u0000' in raw) {
            return DirectoryValidationResult.Failure(DirectoryQueryFailure.InvalidPath)
        }
        // The fixture daemon uses a test-owned filesystem for the native test workspace.
        if (norm == TestDaemonId && !raw.startsWith("~")) {
            val candidate = Path(raw).let { path ->
                if (path.isAbsolute || query.launchBaseDirectory.isBlank()) path
                else Path(Path(query.launchBaseDirectory), raw)
            }
            val resolved = try {
                SystemCoroutineFileSystem.resolve(candidate)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory)
            }
            return if (SystemCoroutineFileSystem.metadataOrNull(resolved)?.isDirectory == true) {
                DirectoryValidationResult.Directory(resolved.toString())
            } else DirectoryValidationResult.Failure(DirectoryQueryFailure.NotDirectory, resolved.parent?.toString())
        }
        val resolved = when {
            raw == "~" -> "/home/$norm"
            raw.startsWith("~/") -> "/home/$norm/${raw.removePrefix("~/")}"
            raw == "." -> query.launchBaseDirectory.trim().ifEmpty { "/home/$norm" }
            else -> raw
        }
        return DirectoryValidationResult.Directory(resolved)
    }

    override suspend fun listEnvironmentDirectories(environmentId: String, query: DirectoryQuery): DirectoryListResult =
        when (val result = validateEnvironmentDirectory(environmentId, query)) {
            is DirectoryValidationResult.Failure -> DirectoryListResult.Failure(result.reason, result.parentDirectory)
            is DirectoryValidationResult.Directory -> {
                val directory = Path(result.path)
                val children = SystemCoroutineFileSystem.list(directory)
                    .filter { SystemCoroutineFileSystem.metadataOrNull(it)?.isDirectory == true }
                    .map { BackendChildDirectory(it.toString(), it.name) }
                DirectoryListResult.Directories(result.path, directory.parent?.toString(), children)
            }
        }

    override suspend fun closeAndDrain(): Unit = withContext(NonCancellable) {
        drainMutex.withLock {
            val result = drainResult ?: runCatching {
                stopping = true
                scheduleRunnerJob?.cancel()
                scheduleRunnerJob?.join()
                streamingStore.close()
                sessionRepository.closeAllSessions()
                persistenceScope.cancelAndJoin()
                if (ownsTurnStore) ownedTurnStore.close()
            }.also { drainResult = it }
            result.getOrThrow()
        }
    }
}

/**
 * Stateless adapter bridging T18a's [InMemoryKodexSessionRepository] to [KodexSessionRepository]
 * with zero resident sessions and immediate [TurnStore.publishHead] propagation on storage writes.
 */
private class StatelessSessionRepositoryAdapter(
    private val delegate: InMemoryKodexSessionRepository,
    override val turnStore: TurnStore,
) : KodexSessionRepository, SessionApplicationService by delegate {
    override val coroutineContext: CoroutineContext get() = delegate.coroutineContext
    override val openSessions: StateFlow<Map<AgentId, KodexAgentSession>> = MutableStateFlow(emptyMap())

    override suspend fun getAgentStorage(agentId: AgentId): MutableKodexAgentStorage? =
        delegate.storageOrNull(agentId)?.let { PublishingStorage(agentId, it, turnStore) }

    override suspend fun openAgent(agentId: AgentId): KodexAgentSession? =
        throw UnsupportedOperationException("Stateless in-memory fixture has no resident sessions.")

    override suspend fun open(rootAgentId: AgentId): KodexAgentSession =
        throw UnsupportedOperationException("Stateless in-memory fixture has no resident sessions.")

    override suspend fun closeSession(rootAgentId: AgentId) = Unit
    override suspend fun closeAllSessions() = Unit
}

private class PublishingStorage(
    private val targetAgentId: AgentId,
    private val delegate: MutableObservableKodexAgentStorage,
    private val turnStore: TurnStore,
) : MutableObservableKodexAgentStorage by delegate {
    private suspend fun publish() {
        turnStore.publishHead(targetAgentId, delegate.currentHead())
    }

    override suspend fun commitInitial(expectedRevertClock: RevertClock, commits: List<AgentCommit>, timestamp: Instant) {
        delegate.commitInitial(expectedRevertClock, commits, timestamp)
        publish()
    }

    override suspend fun commitIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        commits: List<AgentCommit>,
        timestamp: Instant,
        replayThrough: Int?,
        expectedLeaseId: String?,
        pendingDrafts: List<PendingToolDraft>?,
        sourceEventIds: Map<Int, String>,
    ): Int = delegate.commitIfAt(
        revertClock, turnClock, mainTrackIndex, commits, timestamp, replayThrough,
        expectedLeaseId, pendingDrafts, sourceEventIds,
    ).also { publish() }

    override suspend fun addPendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): Int = delegate.addPendingIfAt(revertClock, turnClock, pending, timestamp, expectedLeaseId).also { publish() }

    override suspend fun settlePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        timestamp: Instant,
        trailingCommits: List<AgentCommit>,
        expectedLeaseId: String?,
        sourceEventIds: Map<Int, String>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
    ): Int = delegate.settlePendingIfAt(
        revertClock, turnClock, pending, completed, timestamp, trailingCommits,
        expectedLeaseId, sourceEventIds, patchSettings,
    ).also { publish() }

    override suspend fun replacePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        oldPending: PendingRecord,
        newPending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): Int = delegate.replacePendingIfAt(
        revertClock, turnClock, oldPending, newPending, timestamp, expectedLeaseId,
    ).also { publish() }

    override suspend fun patchSettingsIfAt(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock?,
        trailingCommits: List<AgentCommit>,
        timestamp: Instant,
        expectedLeaseId: String?,
        transform: (KodexAgentSettings) -> KodexAgentSettings?,
    ): Int? = delegate.patchSettingsIfAt(
        expectedRevertClock, expectedTurnClock, trailingCommits, timestamp, expectedLeaseId, transform,
    ).also { if (it != null) publish() }

    override suspend fun revertTo(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        commitIndex: Int,
        expectedLeaseId: String?,
    ): TimelineHead = delegate.revertTo(expectedRevertClock, expectedTurnClock, commitIndex, expectedLeaseId)
        .also { publish() }

    override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry = delegate.createAskUser(questions, timestamp, deliveryMode, expectedRevertClock).also { publish() }

    override suspend fun answerAskUser(
        askId: AskId,
        response: RequestUserInputResponse,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry = delegate.answerAskUser(askId, response, timestamp, expectedRevertClock).also { publish() }
}

public class InMemorySettingsPersistence : UnifiedSettingsPersistence {
    private val stored = MutableStateFlow<UnifiedSettings?>(null)
    public val current: UnifiedSettings? get() = stored.value
    override val revisions: Flow<Long?> = stored.map { it?.revision }

    override suspend fun load(defaults: UnifiedSettings): UnifiedSettings = current ?: defaults

    override suspend fun save(value: UnifiedSettings): Long? {
        val previous = current
        if ((previous?.revision ?: 0L) != value.revision) return null
        val next = value.copy(revision = value.revision + 1)
        return if (stored.compareAndSet(previous, next)) next.revision else null
    }
}
