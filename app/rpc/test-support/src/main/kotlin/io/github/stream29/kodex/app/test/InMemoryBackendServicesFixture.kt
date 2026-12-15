@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.test

import com.sun.net.httpserver.HttpServer
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agenteventbus.AskUserAnswerTransaction
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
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
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.cli.auth.InMemoryProviderRepository
import io.github.stream29.kodex.cli.auth.ProviderMutationResult
import io.github.stream29.kodex.cli.auth.ProviderRepository
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsPersistence
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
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
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import io.github.stream29.kodex.rpc.server.AgentInvocationVerifier
import io.github.stream29.kodex.rpc.server.BackendAgentSqlService
import io.github.stream29.kodex.rpc.server.BackendEnvironmentShells
import io.github.stream29.kodex.rpc.server.BackendPersistence
import io.github.stream29.kodex.rpc.server.BackendWorkspaceFiles
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.BackendSessionGroupPage
import io.github.stream29.kodex.rpc.server.BackendSessionGroupSummary
import io.github.stream29.kodex.rpc.server.InMemoryBackendEnvironmentShells
import io.github.stream29.kodex.rpc.server.OAuthLoopbackListener
import io.github.stream29.kodex.rpc.server.StreamingContentReader
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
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
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.io.files.Path
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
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
    home: Path,
    codexHome: Path,
    agentsHome: Path,
    defaults: BackendSettings = defaultBackendSettings(),
    createLoginClient: () -> LoginClient = { OpenAiLoginClient() },
    createClient: (OpenAiAuthStore) -> ModelClient = { OpenAiClient(it) },
    checkAdmission: () -> Unit = {},
    clock: Clock = Clock.System,
    openOAuthListener: suspend (CoroutineScope, OAuthTarget, List<String>) -> OAuthLoopbackListener =
        { _, _, candidates -> openTestLoopbackOAuthListener(candidates) },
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
            val result = repo.upsertCodexApi(
                UpsertCodexApiProviderRequest(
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
        home = home,
        codexHome = codexHome,
        agentsHome = agentsHome,
        defaults = effectiveDefaults,
        createLoginClient = createLoginClient,
        createClient = createClient,
        checkAdmission = checkAdmission,
        clock = clock,
        openOAuthListener = openOAuthListener,
        providerRepository = activeProviderRepository,
        settingsPersistence = ChangeOnlyFileSettingsPersistence(home),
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

private fun openTestLoopbackOAuthListener(candidates: List<String>): OAuthLoopbackListener {
    val parsedCandidates = candidates.mapNotNull { raw ->
        runCatching {
            val uri = URI(raw)
            val host = uri.host?.takeIf { it.isNotBlank() } ?: return@runCatching null
            val port = uri.port.takeIf { it in 1..65535 } ?: return@runCatching null
            val path = uri.rawPath?.takeIf { it.isNotBlank() } ?: "/auth/callback"
            Triple(raw, InetSocketAddress(host, port), Triple(host, port, path))
        }.getOrNull()
    }
    var lastError: Throwable? = null
    var bound: Pair<HttpServer, Triple<String, Triple<String, Int, String>, String>>? = null
    for ((raw, address, parts) in parsedCandidates) {
        try {
            val server = HttpServer.create(address, 0)
            bound = server to Triple(raw, parts, parts.third)
            break
        } catch (error: Throwable) {
            lastError = error
        }
    }
    val (server, info) = bound ?: run {
        if (parsedCandidates.isNotEmpty()) {
            throw IllegalStateException("Unable to bind any OAuth callback candidate: $candidates", lastError)
        }
        val fallback = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val port = fallback.address.port
        val raw = "http://127.0.0.1:$port/auth/callback"
        fallback to Triple(raw, Triple("127.0.0.1", port, "/auth/callback"), "/auth/callback")
    }
    val (redirectUri, hostPortPath, path) = info
    val (host, port, _) = hostPortPath
    val armed = AtomicReference<Pair<String, suspend () -> Boolean>?>(null)
    val callback = CompletableDeferred<String>()
    server.createContext(path) { exchange ->
        val query = exchange.requestURI.rawQuery.orEmpty()
        val state = query.split('&')
            .mapNotNull { part ->
                val eq = part.indexOf('=')
                if (eq <= 0) null
                else URLDecoder.decode(part.substring(0, eq), Charsets.UTF_8) to
                    URLDecoder.decode(part.substring(eq + 1), Charsets.UTF_8)
            }
            .firstOrNull { it.first == "state" }
            ?.second
        val expected = armed.get()
        val accepted = expected != null && state == expected.first && runBlocking { expected.second() }
        if (accepted) {
            val fullUrl = "http://$host:$port${exchange.requestURI}"
            val body = "OK".encodeToByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
            callback.complete(fullUrl)
        } else {
            val body = "Invalid OAuth callback".encodeToByteArray()
            exchange.sendResponseHeaders(400, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
    }
    server.start()
    return object : OAuthLoopbackListener {
        override val redirectUri: String = redirectUri
        override suspend fun armStateWithAdmission(state: String, admit: suspend () -> Boolean) {
            armed.set(state to admit)
        }
        override suspend fun awaitCallback(): String = callback.await()
        override suspend fun closeAndJoin() {
            callback.cancel()
            server.stop(0)
        }
    }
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
                EnvironmentCapabilities(), EnvironmentStatus.Online, ConnectionGeneration(1),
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
    private val perGroupNonces = MutableStateFlow<Map<AgentCwd, Long>>(emptyMap())
    private val notifySessionGroupsChanged: (Set<AgentCwd>) -> Unit = { affectedGroups ->
        groupsNonceFlow.update { it + 1L }
        perGroupNonces.update { current ->
            val updated = current.toMutableMap()
            for (group in affectedGroups) {
                updated[group] = (updated[group] ?: 0L) + 1L
            }
            updated
        }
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

    override val sessionGroupsNonce: Flow<Long> = groupsNonceFlow.asStateFlow()
    private val unifiedCatalog = InMemoryUnifiedSessionCatalog(delegateSessions, scheduleRepository, ::getEnvironments)
    override val unifiedSessionCatalogNonce: Flow<Long>
        get() = unifiedCatalog.changes(sessionGroupsNonce, getEnvironmentsFlow())
    override suspend fun listSessionGroupHeads() = unifiedCatalog.heads()
    override suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery) = unifiedCatalog.page(query)
    override suspend fun listTaskSessions(query: UnifiedTasksQuery) = unifiedCatalog.tasks(query)

    override suspend fun listSubagents(agentId: AgentId, query: io.github.stream29.kodex.rpc.models.SubagentsQuery): SubagentsSnapshot? {
        ensureAdmission()
        val neighborhood = delegateSessions.readAgentNeighborhood(agentId, query.metadataOnly) ?: return null
        val active = ownedTurnStore.listActiveAgents()
        val online = getEnvironments().filter { it.status == EnvironmentStatus.Online }.map { it.environmentId.value }.toSet()
        fun project(summary: io.github.stream29.kodex.agentsession.contract.StoredAgentSummary): SubagentSummary {
            val running = summary.identity.agentId in active
            return SubagentSummary(
                agentId = summary.identity.agentId,
                parentAgentId = summary.identity.parentAgentId,
                rootAgentId = summary.identity.rootAgentId,
                name = summary.name,
                cwd = summary.cwd,
                providerConfig = summary.providerConfig,
                running = running,
                completionStatus = summary.identity.completionStatus,
                updatedAt = summary.updatedAt,
                online = summary.cwd.environmentId in online,
                createdAt = summary.createdAt,
                hasPendingAsk = summary.hasPendingAsk,
                awaitingEvent = summary.awaitingEvent,
                hasError = summary.hasError,
            )
        }
        val limit = query.idleLimit ?: 20
        var idle = 0
        val page = neighborhood.children.filter { query.includeCompleted || !it.identity.completed }.map { project(it) }
            .sortedWith(compareBy<SubagentSummary> { it.status }.thenByDescending { it.updatedAt }.thenByDescending { it.agentId })
            .filter { it.status != TaskSessionStatus.Idle || idle++ < limit }
        return SubagentsSnapshot(
            children = page,
            parent = neighborhood.parent?.let { project(it) },
            hiddenIdleCount = (idle - limit).coerceAtLeast(0),
            selected = neighborhood.selected?.let { project(it) },
            selectedSessionLifecycle = neighborhood.selectedSessionLifecycle,
        )
    }

    override fun sessionGroupNonce(cwd: AgentCwd): Flow<Long> = flow {
        var last: Long? = null
        perGroupNonces.collect { map ->
            val value = map[cwd] ?: 0L
            if (value != last) {
                last = value
                emit(value)
            }
        }
    }

    override suspend fun listSessionGroups(): List<BackendSessionGroupSummary> {
        ensureAdmission()
        val entries = delegateSessions.listEntries(includeArchived = true)
        val grouped = entries.groupBy { it.cwd }
        return grouped.entries.map { (groupKey, groupEntries) ->
            BackendSessionGroupSummary(
                cwd = groupKey,
                latestUpdatedAt = groupEntries.mapNotNull { it.lastActivityAt }.maxOrNull(),
                hasRunning = groupEntries.any { it.running },
                hasUnarchived = groupEntries.any { !it.lifecycle.isArchived },
            )
        }.sortedWith(
            compareByDescending<BackendSessionGroupSummary> { it.latestUpdatedAt }
                .thenBy { it.cwd.environmentId }
                .thenBy { it.cwd.path },
        )
    }

    override suspend fun listSessionsInGroup(
        cwd: AgentCwd,
        includeArchived: Boolean,
        limit: Int?,
    ): BackendSessionGroupPage {
        ensureAdmission()
        val entries = delegateSessions.listEntries(includeArchived = includeArchived).filter { it.cwd == cwd }.sortedWith(
            compareByDescending<KodexSessionEntry> { it.lastActivityAt }
                .thenByDescending { it.rootAgentId },
        )
        val shown = if (limit != null && limit >= 0) entries.take(limit) else entries
        val hidden = (entries.size - shown.size).coerceAtLeast(0)
        return BackendSessionGroupPage(
            entries = shown,
            hiddenCount = hidden,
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
            ownedTurnStore.subscribeTurnErrors(agentId).collect { turnError ->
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

private class ChangeOnlyFileSettingsPersistence(
    private val home: Path,
    private val fileSystem: CoroutineFileSystem = SystemCoroutineFileSystem,
) : UnifiedSettingsPersistence {
    private val path = Path(home, "settings.yml")
    private var lastKnown: UnifiedSettings? = null

    override suspend fun load(defaults: UnifiedSettings): UnifiedSettings {
        val loaded = UnifiedSettingsStore.open(home, defaults.backend, fileSystem).current
        lastKnown = loaded
        return loaded
    }

    override suspend fun save(value: UnifiedSettings) {
        if (lastKnown == value && !fileSystem.exists(path)) return
        val store = UnifiedSettingsStore.open(home, value.backend, fileSystem)
        store.backendStore.update { value.backend }
        store.compareAndSetFrontend(store.current.frontend, value.frontend)
        lastKnown = value
    }
}
