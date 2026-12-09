@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.test

import io.github.stream29.kodex.agentsession.inmemory.InMemoryUnifiedSessionCatalog
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import com.sun.net.httpserver.HttpServer
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.nextCronTriggerAt
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.inmemory.InMemoryKodexSessionRepository
import io.github.stream29.kodex.agentsession.inmemory.InMemoryScheduleRepository
import io.github.stream29.kodex.agentsession.inmemory.InMemorySessionGroupKey
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.cli.auth.InMemoryProviderRepository
import io.github.stream29.kodex.cli.auth.ProviderMutationResult
import io.github.stream29.kodex.cli.auth.ProviderRepository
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
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.BackendChildDirectory
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.server.BackendAgentSqlService
import io.github.stream29.kodex.rpc.server.BackendPersistence
import io.github.stream29.kodex.rpc.server.BackendServices
import io.github.stream29.kodex.rpc.server.BackendSessionGroupPage
import io.github.stream29.kodex.rpc.server.BackendSessionGroupSummary
import io.github.stream29.kodex.rpc.server.OAuthLoopbackListener
import io.github.stream29.kodex.rpc.server.defaultBackendSettings
import io.github.stream29.kodex.cli.notification.notifyUnhandledErrorHooks
import io.github.stream29.kodex.cli.settings.UnifiedSettings
import io.github.stream29.kodex.cli.settings.UnifiedSettingsPersistence
import io.github.stream29.kodex.cli.settings.UnifiedSettingsStore
import io.github.stream29.kodex.rpc.server.withBackendServicesWithPersistence
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineFileSystem
import io.github.stream29.kodex.utils.kotlinxiocoroutines.SystemCoroutineFileSystem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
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
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/** Creates an in-memory [BackendPersistence] backed by in-memory session and schedule repositories. */
public fun createInMemoryBackendPersistence(
    owner: CoroutineScope,
    dependencies: KodexAgentDependencies,
    checkAdmission: () -> Unit = {},
): BackendPersistence = TestInMemoryBackendPersistence(
    owner = owner,
    dependencies = dependencies,
    checkAdmission = checkAdmission,
)

/** Runs [withBackendServicesWithPersistence] backed by an in-memory [BackendPersistence]. */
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
            newSession = if (defaults.newSession.providerId == null) {
                defaults.newSession.copy(providerId = seededProviderId)
            } else defaults.newSession,
            sessionTitle = if (defaults.sessionTitle.providerId == null) {
                defaults.sessionTitle.copy(providerId = seededProviderId)
            } else defaults.sessionTitle,
        )
    } else {
        defaults
    }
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
        executeFrontendErrorHook = { hook, payloadJson ->
            val message = runCatching {
                kotlinx.serialization.json.Json.parseToJsonElement(payloadJson)
                    .let { it as? kotlinx.serialization.json.JsonObject }
                    ?.get("message")
                    ?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { p -> p.isString }?.content }
            }.getOrNull()
            notifyUnhandledErrorHooks(message, listOf(hook), home)
        },
        createPersistence = { owner, dependencies, admission ->
            TestInMemoryBackendPersistence(
                owner = owner,
                dependencies = dependencies,
                checkAdmission = admission,
                additionalDaemons = additionalDaemons,
            ).also { persistence ->
                owner.seed(persistence.sessionRepository)
            }
        },
        block = block,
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

private class TestInMemoryBackendPersistence(
    owner: CoroutineScope,
    private val dependencies: KodexAgentDependencies,
    private val checkAdmission: () -> Unit,
    additionalDaemons: List<String> = emptyList(),
) : BackendPersistence {
    private val daemons = (listOf(TestDaemonId) + additionalDaemons).map { id ->
        EnvironmentDescriptor(
            EnvironmentId(id), "Fixture daemon $id", OsPlatform.Linux, id,
            EnvironmentCapabilities(), EnvironmentStatus.Online, ConnectionGeneration(1),
        )
    }
    private val persistenceScope = CoroutineScope(owner.coroutineContext.minusKey(Job) + SupervisorJob())
    private val drainMutex = Mutex()
    private var drainResult: Result<Unit>? = null

    @Volatile
    private var stopping = false
    private var scheduleRunnerJob: Job? = null
    private var awaitDeadlineRunnerJob: Job? = null
    override val runnerFailure: CompletableDeferred<Throwable> = CompletableDeferred()
    override val agentSql: BackendAgentSqlService? = null

    private val schedules = InMemoryScheduleRepository()
    override val scheduleRepository: ScheduleRepository = schedules

    private val groupsNonceFlow = MutableStateFlow(1L)
    private val perGroupNonces = MutableStateFlow<Map<InMemorySessionGroupKey, Long>>(emptyMap())

    private val sessions: InMemoryKodexSessionRepository = persistenceScope.InMemoryKodexSessionRepository(
        dependencies = dependencies,
        onDelete = { deletedIds -> schedules.deleteForAgents(deletedIds) },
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

    override val sessionRepository: KodexSessionRepository = sessions

    override suspend fun listManagedSchedules(): List<ManagedScheduleEntry> {
        ensureAdmission()
        return sessions.listManagedSchedules(
            scheduleRepository,
            getEnvironments().filter { it.status == EnvironmentStatus.Online }.map { it.environmentId.value }.toSet(),
        )
    }

    override fun ensureAdmission() {
        persistenceScope.ensureActive()
        check(!stopping) { "Backend is stopping." }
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
    private val unifiedCatalog = InMemoryUnifiedSessionCatalog(sessions, scheduleRepository, ::getEnvironments)
    override val unifiedSessionCatalogNonce: Flow<Long> get() = unifiedCatalog.changes(sessionGroupsNonce, getEnvironmentsFlow())
    override suspend fun listSessionGroupHeads() = unifiedCatalog.heads()
    override suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery) = unifiedCatalog.page(query)
    override suspend fun listTaskSessions(query: UnifiedTasksQuery) = unifiedCatalog.tasks(query)

    override fun sessionGroupNonce(cwd: String?, environmentId: String): Flow<Long> = flow {
        val normalizedEnv = environmentId.trim()
        val key = InMemorySessionGroupKey(normalizedEnv, cwd)
        var last: Long? = null
        perGroupNonces.collect { map ->
            val value = map[key] ?: 0L
            if (value != last) {
                last = value
                emit(value)
            }
        }
    }

    override suspend fun listSessionGroups(): List<BackendSessionGroupSummary> {
        ensureAdmission()
        val entries = sessions.listEntries(includeArchived = true)
        val grouped = linkedMapOf<InMemorySessionGroupKey, MutableList<KodexSessionEntry>>()
        for (entry in entries) {
            val storage = sessions.storageOrNull(entry.rootAgentId)
            val latest = storage?.latestIndex() ?: -1
            val cwd = if (latest >= 0) storage?.getSettingsAtOrNull(latest)?.cwd else null
            val envId = checkNotNull(entry.environmentId)
            grouped.getOrPut(InMemorySessionGroupKey(envId, cwd)) { mutableListOf() }.add(entry)
        }
        return grouped.entries.map { (groupKey, groupEntries) ->
            BackendSessionGroupSummary(
                cwd = groupKey.cwd,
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
        val normalizedEnv = environmentId.trim()
        val entries = sessions.listEntries(includeArchived = includeArchived).filter { entry ->
            val entryEnv = entry.environmentId
            if (entryEnv != normalizedEnv) return@filter false
            val storage = sessions.storageOrNull(entry.rootAgentId)
            val latest = storage?.latestIndex() ?: -1
            val entryCwd = if (latest >= 0) storage?.getSettingsAtOrNull(latest)?.cwd else null
            entryCwd == cwd
        }.sortedWith(
            compareByDescending<KodexSessionEntry> { it.lastActivityAt }
                .thenByDescending { it.rootAgentId },
        )
        val shown = if (limit != null && limit >= 0) entries.take(limit) else entries
        val hidden = (entries.size - shown.size).coerceAtLeast(0)
        return BackendSessionGroupPage(
            entries = shown,
            hiddenCount = hidden,
            environmentId = normalizedEnv,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun startScheduleRunner(eventBus: AgentEventBus) {
        scheduleRunnerJob = persistenceScope.launch {
            while (!stopping) {
                try {
                    val wakeTarget = schedules.nextTriggerAt.transformLatest { nextTrigger ->
                        if (nextTrigger == null) return@transformLatest
                        val wait = nextTrigger - dependencies.clock.now()
                        if (wait.isPositive()) delay(wait)
                        emit(nextTrigger)
                    }.first()
                    if (stopping) break
                    val now = dependencies.clock.now()
                    val due = schedules.listDue(now)
                    if (due.isEmpty()) {
                        if (now < wakeTarget) delay(wakeTarget - now + 1.milliseconds)
                        continue
                    }
                    for (record in due) {
                        if (stopping) break
                        val agentId = checkNotNull(record.agentId) { "This fixture only delivers built-in schedules." }
                        val delivered = try {
                            eventBus.submitScheduleTrigger(agentId, record.scheduleId, record.description)
                            true
                        } catch (cancellation: CancellationException) {
                            throw cancellation
                        } catch (_: Exception) {
                            if (sessions.getAgentRecord(agentId) == null) {
                                schedules.delete(record.scheduleId)
                            }
                            false
                        }
                        if (delivered) {
                            val cron = record.cron
                            if (cron == null) {
                                schedules.delete(record.scheduleId)
                            } else {
                                val nextAt = runCatching { nextCronTriggerAt(cron, maxOf(now, record.triggerAt)) }.getOrNull()
                                if (nextAt == null) schedules.delete(record.scheduleId) else schedules.advance(record.scheduleId, nextAt)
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

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun startAwaitDeadlineRunner(eventBus: AgentEventBus) {
        awaitDeadlineRunnerJob = persistenceScope.launch {
            val runnerScope = this
            val inFlight = MutableStateFlow(emptySet<AgentId>())
            val clock = dependencies.clock
            while (!stopping) {
                try {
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
                                // Retry after backoff.
                            } finally {
                                try {
                                    if (sessions.pendingAwaitDeadlines.value[agentId] == expected) delay(200.milliseconds)
                                } finally {
                                    inFlight.update { it - agentId }
                                }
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

    override suspend fun shutdownSessions(): Unit = withContext(NonCancellable) {
        stopping = true
        scheduleRunnerJob?.cancel()
        awaitDeadlineRunnerJob?.cancel()
        scheduleRunnerJob?.join()
        awaitDeadlineRunnerJob?.join()
        sessions.closeAllSessions()
    }

    override suspend fun getEnvironments(): List<EnvironmentDescriptor> = daemons

    override suspend fun validateEnvironmentDirectory(
        environmentId: String,
        query: DirectoryQuery,
    ): DirectoryValidationResult {
        ensureAdmission()
        val norm = environmentId.trim()
        if (daemons.none { it.environmentId.value == norm }) {
            return DirectoryValidationResult.Failure(DirectoryQueryFailure.UnknownEnvironment)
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
                awaitDeadlineRunnerJob?.cancel()
                scheduleRunnerJob?.join()
                awaitDeadlineRunnerJob?.join()
                sessions.closeAllSessions()
                persistenceScope.cancelAndJoin()
            }.also { drainResult = it }
            result.getOrThrow()
        }
    }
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
