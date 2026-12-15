@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.rpc.server

import io.github.stream29.kodex.agentsession.contract.AgentCompletionResult
import io.github.stream29.kodex.agentsession.contract.AgentReopenResult
import io.github.stream29.kodex.agentsession.contract.InteractiveControlAdmissionResult
import io.github.stream29.kodex.agentsession.contract.SchedulesPreventArchiving
import io.github.stream29.kodex.agentsession.contract.SessionArchiveResult
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPartition

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentturn.contract.TurnControl

import io.github.stream29.kodex.acp.backend.AcpAccountUsageStore
import io.github.stream29.kodex.acp.backend.AcpClientConfigService
import io.github.stream29.kodex.agenteventbus.AgentEventBus
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.NonRootScheduleTargetException
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentschedule.contract.ScheduleTriggerSpec
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.scheduler.contract.nextCronTriggerAt
import kotlinx.datetime.TimeZone
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.AgentForkRejected
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexAgentSession
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MutableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrAfter
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAt
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.app.sessioncatalog.contract.TaskSessionStatus
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupPage
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionGroupSummary
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksQuery
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedTasksSnapshot
import io.github.stream29.kodex.app.settings.contract.ProviderCapability
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.cli.auth.InMemoryProviderRepository
import io.github.stream29.kodex.cli.auth.ProviderRepository
import io.github.stream29.kodex.cli.sessiontitle.SessionTitleGenerator
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCapabilities
import io.github.stream29.kodex.env.protocol.EnvironmentDescriptor
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.client.OpenAiClient
import io.github.stream29.kodex.openai.client.OpenAiLoginClient
import io.github.stream29.kodex.openai.client.contract.OpenAiAuthStore
import io.github.stream29.kodex.openai.client.contract.OpenAiClient as Client
import io.github.stream29.kodex.openai.client.contract.OpenAiLoginClient as LoginClient
import io.github.stream29.kodex.rpc.models.BackendSettings
import io.github.stream29.kodex.rpc.models.DirectoryListResult
import io.github.stream29.kodex.rpc.models.DirectoryQuery
import io.github.stream29.kodex.rpc.models.DirectoryQueryFailure
import io.github.stream29.kodex.rpc.models.DirectoryValidationResult
import io.github.stream29.kodex.rpc.models.OAuthTarget
import io.github.stream29.kodex.rpc.models.SessionSpawnRequest
import io.github.stream29.kodex.rpc.models.SessionSpawnResult
import io.github.stream29.kodex.rpc.models.SubagentSummary
import io.github.stream29.kodex.rpc.models.SubagentsSnapshot
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.utils.coroutines.cancelAndJoin
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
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
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlin.concurrent.Volatile
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

internal const val FixtureDaemonId: String = "fixture-daemon"
internal val FixtureCwd: AgentCwd = AgentCwd(FixtureDaemonId, "/home/fixture")
internal val FixtureProvider: AgentProviderConfig.Responses =
    AgentProviderConfig.Responses(providerId = "test-provider", model = OpenAiModelId("test-model"))
internal val FixtureAgentSettings: KodexAgentSettings =
    KodexAgentSettings(FixtureCwd, runner = AgentRunnerSettings.fresh(FixtureProvider))

internal suspend fun testLlmProviderRepository(): ProviderRepository =
    InMemoryProviderRepository().apply {
        upsertCodexApi(
            UpsertCodexApiProviderRequest(
                label = "Test Fixture Provider",
                baseUrl = "https://fixture.invalid/v1",
                apiKey = "sk-fixture-0000",
                capabilities = setOf(ProviderCapability.Llm),
            ),
            now = Clock.System.now(),
        )
    }

internal suspend fun BackendGlobalService.spawnTestSession(
    cwd: String = "/home/fixture",
    environmentId: String = FixtureDaemonId,
): AgentId =
    when (val result = spawnSession(SessionSpawnRequest(AgentCwd(environmentId, if (cwd == ".") "/home/fixture" else cwd)))) {
        is SessionSpawnResult.Created -> result.rootAgentId
        is SessionSpawnResult.Rejected -> error("Test session creation failed: ${result.reason}")
    }

internal class TestScheduleRepository(
    private val beforeListDue: suspend () -> Unit = {},
    private val isChildAgent: suspend (AgentId) -> Boolean = { false },
    private val clock: Clock = Clock.System,
) : ScheduleRepository {
    private val mutex = Mutex()
    private val rows = LinkedHashMap<Long, ScheduleRecord>()
    private val fireSeqs = LinkedHashMap<Long, Long>()
    private var nextId = 1L
    internal var onScheduleCreated: (suspend (AgentId) -> Unit)? = null

    private val _nextTriggerAt = MutableStateFlow<Instant?>(null)
    val nextTriggerAt: StateFlow<Instant?> = _nextTriggerAt.asStateFlow()

    private val _changesNonce = MutableStateFlow(0L)
    override val changesNonce: StateFlow<Long> = _changesNonce.asStateFlow()

    suspend fun hasSchedulesFor(agentId: AgentId): Boolean = mutex.withLock {
        rows.values.any { it.agentId == agentId }
    }

    override suspend fun create(
        agentId: AgentId,
        trigger: ScheduleTriggerSpec,
        description: String,
        zone: TimeZone,
    ): ScheduleRecord {
        if (isChildAgent(agentId)) throw NonRootScheduleTargetException(agentId)
        val now = clock.now()
        val (triggerAt, cron, zoneId) = resolveTrigger(trigger, now, zone)
        onScheduleCreated?.invoke(agentId)
        return mutex.withLock {
            val id = nextId++
            val record = ScheduleRecord(
                scheduleId = id,
                agentId = agentId,
                triggerAt = triggerAt,
                cron = cron,
                description = description,
                createdAt = now,
                zoneId = zoneId,
                nextFireEventId = DynamicEventId.Fired(id, 1L).encode(),
            )
            rows[id] = record
            fireSeqs[id] = 1L
            publishLocked()
            record
        }
    }

    override suspend fun list(agentId: AgentId): List<ScheduleRecord> {
        if (isChildAgent(agentId)) throw NonRootScheduleTargetException(agentId)
        return mutex.withLock {
            rows.values.filter { it.agentId == agentId }
                .sortedWith(compareBy<ScheduleRecord> { it.triggerAt }.thenBy { it.scheduleId })
        }
    }

    override suspend fun get(scheduleId: Long): ScheduleRecord? = mutex.withLock { rows[scheduleId] }

    override suspend fun listAll(): List<ScheduleRecord> = mutex.withLock {
        rows.values.sortedWith(compareBy<ScheduleRecord> { it.triggerAt }.thenBy { it.scheduleId })
    }

    override suspend fun update(
        scheduleId: Long,
        trigger: ScheduleTriggerSpec?,
        description: String?,
        zone: TimeZone,
    ): ScheduleRecord? = mutex.withLock {
        val existing = rows[scheduleId] ?: return@withLock null
        val updated = if (trigger != null) {
            val (triggerAt, cron, zoneId) = resolveTrigger(trigger, clock.now(), zone)
            existing.copy(
                triggerAt = triggerAt,
                cron = cron,
                zoneId = zoneId,
                description = description ?: existing.description,
                deadLetterError = null,
            )
        } else {
            existing.copy(description = description ?: existing.description)
        }
        rows[scheduleId] = updated
        publishLocked()
        updated
    }

    suspend fun listDue(now: Instant): List<ScheduleRecord> {
        beforeListDue()
        return mutex.withLock {
            rows.values.filter { it.triggerAt <= now }
                .sortedWith(compareBy<ScheduleRecord> { it.triggerAt }.thenBy { it.scheduleId })
        }
    }

    suspend fun advance(scheduleId: Long, nextTriggerAt: Instant): Boolean = mutex.withLock {
        val existing = rows[scheduleId] ?: return@withLock false
        val nextSeq = (fireSeqs[scheduleId] ?: 1L) + 1L
        fireSeqs[scheduleId] = nextSeq
        rows[scheduleId] = existing.copy(
            triggerAt = nextTriggerAt,
            nextFireEventId = DynamicEventId.Fired(scheduleId, nextSeq).encode(),
        )
        publishLocked()
        true
    }

    override suspend fun delete(scheduleId: Long): Boolean = mutex.withLock {
        val removed = rows.remove(scheduleId) != null
        fireSeqs.remove(scheduleId)
        if (removed) publishLocked()
        removed
    }

    suspend fun deleteForAgents(agentIds: Set<AgentId>) = mutex.withLock {
        val removedIds = rows.values.filter { it.agentId in agentIds }.map { it.scheduleId }
        val removed = rows.values.removeAll { it.agentId in agentIds }
        removedIds.forEach(fireSeqs::remove)
        if (removed) publishLocked()
    }

    private fun resolveTrigger(
        trigger: ScheduleTriggerSpec,
        now: Instant,
        zone: TimeZone,
    ): Triple<Instant, String?, String?> = when (trigger) {
        is ScheduleTriggerSpec.At -> Triple(trigger.triggerAt, null, null)
        is ScheduleTriggerSpec.DelaySeconds -> {
            require(trigger.seconds > 0L) { "Schedule delay must be a positive number of seconds: ${trigger.seconds}" }
            Triple(now + trigger.seconds.seconds, null, null)
        }
        is ScheduleTriggerSpec.Cron -> {
            val trimmed = trigger.expression.trim()
            val next = nextCronTriggerAt(CronExpression(trimmed), now, zone)
            Triple(next, trimmed, zone.id)
        }
    }

    private fun publishLocked() {
        _nextTriggerAt.value = rows.values.minOfOrNull { it.triggerAt }
        _changesNonce.update { it + 1L }
    }
}

/**
 * Stateless in-memory [KodexSessionRepository] test fixture backed directly by
 * [InMemoryKodexAgentStorage] and [InMemoryTurnStore], with zero resident sessions.
 */
internal class StatelessTestSessionRepository(
    scope: CoroutineScope,
    override val turnStore: TurnStore = InMemoryTurnStore(),
    private val checkAdmission: () -> Unit = {},
    private val onDelete: suspend (Set<AgentId>) -> Unit = {},
    private val onGroupsChanged: (Set<AgentCwd>) -> Unit = {},
    private val hasSchedules: suspend (AgentId) -> Boolean = { false },
    private val clock: Clock = Clock.System,
) : KodexSessionRepository {
    override val coroutineContext: CoroutineContext = scope.coroutineContext
    override val openSessions: StateFlow<Map<AgentId, KodexAgentSession>> = MutableStateFlow(emptyMap())

    private val mutex = Mutex()
    private val records = LinkedHashMap<AgentId, StoredAgent>()
    private val storages = LinkedHashMap<AgentId, NotifyingStorage>()
    private val cwds = LinkedHashMap<AgentId, AgentCwd>()
    private val providers = LinkedHashMap<AgentId, AgentProviderConfig>()
    private val archivedAt = LinkedHashMap<AgentId, Instant>()
    private val sessionNames = LinkedHashMap<AgentId, String>()
    val childInitialMessages = LinkedHashMap<AgentId, StableUserMessage>()
    private var nextId = 1

    private inner class NotifyingStorage(
        private val agentIdValue: AgentId,
        val raw: InMemoryKodexAgentStorage,
    ) : MutableObservableKodexAgentStorage by raw {
        private suspend fun afterWrite(previousCwd: AgentCwd?, newCwd: AgentCwd?) {
            turnStore.publishHead(agentIdValue, raw.currentHead())
            val affected = buildSet {
                previousCwd?.let(::add)
                newCwd?.let(::add)
            }
            if (newCwd != null) {
                mutex.withLock {
                    cwds[agentIdValue] = newCwd
                    raw.getSettingsAtOrNull(Int.MAX_VALUE)?.let { providers[agentIdValue] = it.runner.providerConfig }
                }
            }
            val isRoot = mutex.withLock { records[agentIdValue]?.parentAgentId == null }
            if (isRoot && affected.isNotEmpty()) onGroupsChanged(affected)
        }

        override suspend fun commitInitial(expectedRevertClock: RevertClock, commits: List<AgentCommit>, timestamp: Instant) {
            val prev = mutex.withLock { cwds[agentIdValue] }
            raw.commitInitial(expectedRevertClock, commits, timestamp)
            val next = raw.getSettingsAtOrNull(Int.MAX_VALUE)?.cwd ?: prev
            afterWrite(prev, next)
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
        ): Int {
            val prev = mutex.withLock { cwds[agentIdValue] }
            val index = raw.commitIfAt(
                revertClock, turnClock, mainTrackIndex, commits, timestamp, replayThrough,
                expectedLeaseId, pendingDrafts, sourceEventIds,
            )
            val next = raw.getSettingsAtOrNull(Int.MAX_VALUE)?.cwd ?: prev
            afterWrite(prev, next)
            return index
        }

        override suspend fun revertTo(
            expectedRevertClock: RevertClock,
            expectedTurnClock: TurnClock,
            commitIndex: Int,
            expectedLeaseId: String?,
        ): TimelineHead {
            val prev = mutex.withLock { cwds[agentIdValue] }
            val head = raw.revertTo(expectedRevertClock, expectedTurnClock, commitIndex, expectedLeaseId)
            val next = raw.getSettingsAtOrNull(Int.MAX_VALUE)?.cwd ?: prev
            afterWrite(prev, next)
            return head
        }

        override suspend fun patchSettingsIfAt(
            expectedRevertClock: RevertClock,
            expectedTurnClock: TurnClock?,
            trailingCommits: List<AgentCommit>,
            timestamp: Instant,
            expectedLeaseId: String?,
            transform: (KodexAgentSettings) -> KodexAgentSettings?,
        ): Int? {
            val prev = mutex.withLock { cwds[agentIdValue] }
            return raw.patchSettingsIfAt(
                expectedRevertClock, expectedTurnClock, trailingCommits, timestamp, expectedLeaseId, transform,
            )?.also { afterWrite(prev, raw.getSettingsAtOrNull(Int.MAX_VALUE)?.cwd ?: prev) }
        }

        override suspend fun createAskUser(
            questions: RequestUserInputArgs,
            timestamp: Instant,
            deliveryMode: AskUserDeliveryMode,
            expectedRevertClock: RevertClock?,
        ): AskUserEntry = raw.createAskUser(questions, timestamp, deliveryMode, expectedRevertClock).also {
            turnStore.publishHead(agentIdValue, raw.currentHead())
        }

        override suspend fun answerAskUser(
            askId: io.github.stream29.kodex.agentstorage.cleanmodels.AskId,
            response: RequestUserInputResponse,
            timestamp: Instant,
            expectedRevertClock: RevertClock?,
        ): AskUserEntry {
            val answered = raw.answerAskUser(askId, response, timestamp, expectedRevertClock)
            val affected = mutex.withLock {
                val record = records[agentIdValue]
                if (record != null) {
                    val reopened = record.parentAgentId != null && record.completed
                    if (reopened) {
                        records[agentIdValue] = record.copy(
                            completionStatus = null,
                            completionEpoch = record.completionEpoch + 1L,
                        )
                    }
                    val unarchived = record.parentAgentId == null && archivedAt.remove(agentIdValue) != null
                    cwds[record.rootAgentId].takeIf { reopened || unarchived }
                } else {
                    null
                }
            }
            turnStore.publishHead(agentIdValue, raw.currentHead())
            affected?.let { onGroupsChanged(setOf(it)) }
            return answered
        }
    }

    internal suspend fun rawStorageOrNull(agentId: AgentId): InMemoryKodexAgentStorage? =
        mutex.withLock { storages[agentId]?.raw }

    suspend fun seedAgent(
        agentId: AgentId,
        rootAgentId: AgentId,
        parentAgentId: AgentId?,
        initialSettings: KodexAgentSettings,
        completed: Boolean = false,
        sessionName: String? = initialSettings.name,
    ) {
        val settings = if (parentAgentId == null) initialSettings.copy(name = "") else initialSettings
        val raw = InMemoryKodexAgentStorage(settings, agentId)
        val wrapped = NotifyingStorage(agentId, raw)
        mutex.withLock {
            if (agentId.value >= nextId) nextId = agentId.value + 1
            records[agentId] = StoredAgent(agentId, rootAgentId, parentAgentId, completed)
            storages[agentId] = wrapped
            cwds[agentId] = initialSettings.cwd
            providers[agentId] = initialSettings.runner.providerConfig
            sessionNames.remove(agentId)
            if (parentAgentId == null) {
                sessionName?.trim()?.takeIf(String::isNotEmpty)?.let { sessionNames[agentId] = it }
            }
        }
        turnStore.publishHead(agentId, wrapped.currentHead())
        if (parentAgentId == null) onGroupsChanged(setOf(initialSettings.cwd))
    }

    suspend fun updateAgentCwd(agentId: AgentId, nextCwd: AgentCwd) {
        val storage = storages[agentId] ?: error("Agent $agentId not found.")
        val current = storage.getSettingsAt(Int.MAX_VALUE)
        val frontier = storage.currentMainTrackFrontier()
        storage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, listOf(current.copy(cwd = nextCwd)))
    }

    override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = mutex.withLock { records[agentId] }

    override suspend fun getAgentCwd(agentId: AgentId): AgentCwd? = mutex.withLock { cwds[agentId] }

    override suspend fun getAgentStorage(agentId: AgentId): MutableKodexAgentStorage? = mutex.withLock { storages[agentId] }

    override suspend fun getSessionName(rootAgentId: AgentId): String? = mutex.withLock { sessionNames[rootAgentId] }

    override suspend fun renameSession(rootAgentId: AgentId, name: String) {
        checkAdmission()
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Session name must not be blank." }
        val cwd = mutex.withLock {
            if (records[rootAgentId]?.let { it.parentAgentId == null } != true) throw SessionNotFound()
            sessionNames[rootAgentId] = trimmed
            cwds.getValue(rootAgentId)
        }
        onGroupsChanged(setOf(cwd))
    }

    override suspend fun compareAndSetDefaultSessionName(rootAgentId: AgentId, name: String): Boolean {
        checkAdmission()
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Session name must not be blank." }
        val cwd = mutex.withLock {
            if (records[rootAgentId]?.let { it.parentAgentId == null } != true || rootAgentId in sessionNames) return false
            sessionNames[rootAgentId] = trimmed
            cwds.getValue(rootAgentId)
        }
        onGroupsChanged(setOf(cwd))
        return true
    }

    override suspend fun create(cwd: AgentCwd, providerConfig: AgentProviderConfig): AgentId =
        createRoot(cwd, providerConfig)

    private suspend fun createRoot(cwd: AgentCwd, providerConfig: AgentProviderConfig, sessionName: String? = null): AgentId {
        checkAdmission()
        val id = mutex.withLock {
            val allocated = AgentId(nextId++)
            val raw = InMemoryKodexAgentStorage.empty(allocated, cwd, providerConfig)
            records[allocated] = StoredAgent(allocated, allocated, null, completed = false)
            storages[allocated] = NotifyingStorage(allocated, raw)
            cwds[allocated] = cwd
            providers[allocated] = providerConfig
            if (sessionName != null) sessionNames[allocated] = sessionName
            allocated
        }
        onGroupsChanged(setOf(cwd))
        return id
    }

    override suspend fun delete(rootAgentId: AgentId) {
        checkAdmission()
        val (deletedIds, rootCwd) = mutex.withLock {
            val root = records[rootAgentId] ?: return
            if (root.parentAgentId != null) throw SessionNotFound()
            val family = records.values.filter { it.rootAgentId == rootAgentId }.map { it.agentId }.toSet()
            for (member in family) {
                if (member != rootAgentId && turnStore.getTurnState(member) is TurnState.Active) {
                    throw RunningSubagentsPreventDeletion()
                }
            }
            val cwd = cwds[rootAgentId]
            for (member in family) {
                records.remove(member)
                storages.remove(member)
                cwds.remove(member)
                providers.remove(member)
                archivedAt.remove(member)
                sessionNames.remove(member)
            }
            family to cwd
        }
        onDelete(deletedIds)
        rootCwd?.let { onGroupsChanged(setOf(it)) }
    }

    override suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveResult? {
        checkAdmission()
        val (result, changedCwd) = mutex.withLock {
            val record = records[rootAgentId] ?: return null
            if (record.parentAgentId != null) return null
            if (hasSchedules(rootAgentId)) throw SchedulesPreventArchiving()
            val existing = archivedAt[rootAgentId]
            if (existing != null) {
                SessionArchiveResult(SessionLifecycle.Archived(existing), changed = false) to null
            } else {
                val now = clock.now()
                archivedAt[rootAgentId] = now
                SessionArchiveResult(SessionLifecycle.Archived(now), changed = true) to cwds[rootAgentId]
            }
        }
        changedCwd?.let { onGroupsChanged(setOf(it)) }
        return result
    }

    override suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveResult? {
        checkAdmission()
        val (result, changedCwd) = mutex.withLock {
            val record = records[rootAgentId] ?: return null
            if (record.parentAgentId != null) return null
            val removed = archivedAt.remove(rootAgentId) != null
            val lifecycle = SessionLifecycle.fromFacts(archivedAt = null, hasSchedule = hasSchedules(rootAgentId))
            SessionArchiveResult(lifecycle, changed = removed) to cwds[rootAgentId].takeIf { removed }
        }
        changedCwd?.let { onGroupsChanged(setOf(it)) }
        return result
    }

    override suspend fun admitInteractiveControl(
        agentId: AgentId,
        admitTimeout: Duration,
        admit: suspend () -> ControlAdmission,
    ): InteractiveControlAdmissionResult? {
        checkAdmission()
        val (result, changedCwd) = mutex.withLock {
            val record = records[agentId] ?: return null
            val admission = withTimeout(admitTimeout) { admit() }
            if (admission != ControlAdmission.Accepted) {
                return@withLock InteractiveControlAdmissionResult(admission) to null
            }
            val (reopened, reopenedEventId) = if (record.parentAgentId != null && record.completed) {
                val updated = record.copy(completionStatus = null, completionEpoch = record.completionEpoch + 1L)
                records[agentId] = updated
                true to updated.completionEventId
            } else {
                false to null
            }
            val unarchived = record.parentAgentId == null && archivedAt.remove(agentId) != null
            val affected = cwds[record.rootAgentId].takeIf { reopened || unarchived }
            InteractiveControlAdmissionResult(
                admission = admission,
                reopenedAgent = reopened,
                unarchivedSession = unarchived,
                reopenedCompletionEventId = reopenedEventId,
            ) to affected
        }
        changedCwd?.let { onGroupsChanged(setOf(it)) }
        return result
    }

    override suspend fun spawnSubagent(
        parentAgentId: AgentId,
        settings: KodexAgentSettings,
        initialMessage: StableUserMessage,
    ): StoredAgent {
        checkAdmission()
        val child = mutex.withLock {
            val parent = records[parentAgentId] ?: error("Parent agent $parentAgentId not found.")
            val id = AgentId(nextId++)
            val raw = InMemoryKodexAgentStorage(settings, id)
            val record = StoredAgent(id, parent.rootAgentId, parentAgentId, completed = false)
            records[id] = record
            storages[id] = NotifyingStorage(id, raw)
            cwds[id] = settings.cwd
            providers[id] = settings.runner.providerConfig
            childInitialMessages[id] = initialMessage
            record
        }
        turnStore.publishHead(child.agentId, checkNotNull(storages[child.agentId]).currentHead())
        return child
    }

    override suspend fun completeAgent(
        agentId: AgentId,
        outcome: AgentCompletionOutcome,
        reason: String?,
    ): AgentCompletionResult {
        checkAdmission()
        val (result, cwd) = mutex.withLock {
            val child = records.getValue(agentId)
            val parentId = requireNotNull(child.parentAgentId) {
                "Root Session $agentId cannot be completed."
            }
            val transitioned = !child.completed
            val actual = child.completionStatus ?: outcome
            val completionEpoch = child.completionEpoch
            val completionEventId = DynamicEventId.Completed(agentId, completionEpoch).encode()
            records[agentId] = child.copy(completionStatus = actual)
            if (transitioned) {
                val epoch = storages.getValue(parentId).currentHead().revertClock
                turnStore.enqueueControl(
                    parentId,
                    TurnControl.Steer(
                        commandId = "event:$completionEventId",
                        targetEpoch = epoch,
                        events = listOf(StableSubagentCompletedEvent(agentId, outcome, reason, completionEventId)),
                        sourceEventId = completionEventId,
                        ownerAgentId = parentId,
                    ),
                    ControlDeduplicationScope.System,
                )
            }
            AgentCompletionResult(actual, transitioned, completionEpoch, completionEventId) to
                cwds[child.rootAgentId].takeIf { transitioned }
        }
        cwd?.let { onGroupsChanged(setOf(it)) }
        return result
    }

    override suspend fun reopenAgent(agentId: AgentId): Boolean = reopenAgentWithResult(agentId).transitioned

    override suspend fun reopenAgentWithResult(agentId: AgentId): AgentReopenResult {
        checkAdmission()
        val (result, cwd) = mutex.withLock {
            val record = records[agentId] ?: return AgentReopenResult(false)
            require(record.parentAgentId != null) { "Root Session $agentId cannot be reopened." }
            if (!record.completed) {
                return AgentReopenResult(false, record.completionEpoch, record.completionEventId)
            }
            val updated = record.copy(completionStatus = null, completionEpoch = record.completionEpoch + 1L)
            records[agentId] = updated
            AgentReopenResult(true, updated.completionEpoch, updated.completionEventId) to cwds.getValue(record.rootAgentId)
        }
        onGroupsChanged(setOf(cwd))
        return result
    }

    override suspend fun createAgentFork(
        sourceAgentId: AgentId,
        untilExclusive: Int?,
        expectedRevertClock: RevertClock?,
    ): AgentForkCopy? {
        checkAdmission()
        val (source, parentAgentId, sourceSessionName) = mutex.withLock {
            val record = records[sourceAgentId] ?: return null
            Triple(storages.getValue(sourceAgentId), record.parentAgentId, sessionNames[sourceAgentId])
        }
        if (turnStore.getTurnState(sourceAgentId) is TurnState.Active) throw AgentForkRejected.Running()
        val head = source.currentHead()
        if (expectedRevertClock != null && expectedRevertClock != head.revertClock) {
            throw RevertClockMismatchException(expectedRevertClock, head.revertClock)
        }
        if (head.headIndex < 0) throw AgentForkRejected.Uninitialized()
        val endInclusive = if (untilExclusive == null) {
            head.headIndex
        } else {
            if (untilExclusive < 1 || untilExclusive - 1 > head.headIndex) throw AgentForkRejected.Boundary()
            untilExclusive - 1
        }
        val settings = source.getSettingsAtOrNull(endInclusive) ?: throw AgentForkRejected.Uninitialized()
        val sourceTitle = if (parentAgentId == null) sourceSessionName ?: "Session $sourceAgentId"
            else settings.name.trim().ifEmpty { "Agent #$sourceAgentId" }
        val newId = createRoot(settings.cwd, settings.runner.providerConfig, "[fork] $sourceTitle")
        val targetStorage = checkNotNull(getAgentStorage(newId))
        val commits = source.getCommitsIn(0..endInclusive)
        targetStorage.initialize(settings)
        val extra = commits.filter { it.index > 0 }.map { it.commit }
        if (extra.isNotEmpty()) {
            val frontier = targetStorage.currentMainTrackFrontier()
            targetStorage.commitIfAt(frontier.revertClock, frontier.turnClock, frontier.mainTrackIndex, extra)
        }
        return AgentForkCopy(newId, settings)
    }

    override suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> {
        val rootIds = mutex.withLock {
            records.values.filter { it.parentAgentId == null && (includeArchived || it.agentId !in archivedAt) }
                .map { it.agentId }
        }
        return rootIds.map { getEntry(it) }
    }

    override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry {
        val snapshot = mutex.withLock {
            val record = records[rootAgentId]
            if (record == null || record.parentAgentId != null) throw SessionNotFound()
            SessionEntrySnapshot(
                storage = checkNotNull(storages[rootAgentId]),
                raw = checkNotNull(storages[rootAgentId]).raw,
                cwd = checkNotNull(cwds[rootAgentId]),
                provider = checkNotNull(providers[rootAgentId]),
                archivedAt = archivedAt[rootAgentId],
                hasSchedule = hasSchedules(rootAgentId),
                name = sessionNames[rootAgentId],
            )
        }
        val storage = snapshot.storage
        val latest = storage.latestIndex()
        val settings = if (latest >= 0) storage.getSettingsAtOrNull(latest) else null
        val createdAt = if (latest >= 0) storage.getCommitAtOrAfter(0)?.createdAt else null
        val updatedAt = if (latest >= 0) storage.getCommitAtOrBefore(latest)?.createdAt else null
        val running = turnStore.getTurnState(rootAgentId) is TurnState.Active
        val hasError = snapshot.raw.currentFrontierKind().isError
        val entryLifecycle = SessionLifecycle.fromFacts(snapshot.archivedAt, snapshot.hasSchedule)
        return object : KodexSessionEntry {
            override val rootAgentId: AgentId = rootAgentId
            override val name: String? = snapshot.name
            override val createdAt: Instant? = createdAt
            override val lastActivityAt: Instant? = updatedAt
            override val lifecycle: SessionLifecycle = entryLifecycle
            override val hasError: Boolean = hasError
            override val running: Boolean = running
            override val cwd: AgentCwd = settings?.cwd ?: snapshot.cwd
            override val providerConfig: AgentProviderConfig = settings?.runner?.providerConfig ?: snapshot.provider
            override suspend fun archive() {
                archiveSession(rootAgentId) ?: throw SessionNotFound()
            }
            override suspend fun unarchive() {
                unarchiveSession(rootAgentId) ?: throw SessionNotFound()
            }
        }
    }

    suspend fun listSubagentsSnapshot(
        agentId: AgentId, onlineEnvironments: Set<String>, query: io.github.stream29.kodex.rpc.models.SubagentsQuery,
    ): SubagentsSnapshot? {
        val (record, children, parent, selectedLifecycle) = mutex.withLock {
            val self = records[agentId] ?: return null
            val childRecords = if (query.metadataOnly) emptyList() else records.values.filter {
                it.parentAgentId == agentId && (query.includeCompleted || !it.completed)
            }
            val parentRecord = self.parentAgentId?.let { records[it] }
            val lifecycle = if (self.parentAgentId == null) {
                SessionLifecycle.fromFacts(
                    archivedAt = archivedAt[self.rootAgentId],
                    hasSchedule = hasSchedules(self.rootAgentId),
                )
            } else {
                null
            }
            SubagentNeighborhoodSnapshot(self, childRecords, parentRecord, lifecycle)
        }
        val active = turnStore.listActiveAgents()
        suspend fun project(stored: StoredAgent): SubagentSummary {
            val storage = checkNotNull(storages[stored.agentId])
            val latest = storage.latestIndex()
            val settings = if (latest >= 0) storage.getSettingsAtOrNull(latest) else null
            val updatedAt = if (latest >= 0) storage.getCommitAtOrBefore(latest)?.createdAt else null
            val cwd = settings?.cwd ?: checkNotNull(cwds[stored.agentId])
            val provider = settings?.runner?.providerConfig ?: checkNotNull(providers[stored.agentId])
            val running = stored.agentId in active
            val frontier = storage.raw.currentFrontierKind()
            val hasPendingAsk = storage.raw.hasPendingAsk()
            val hasError = frontier.isError
            return SubagentSummary(
                agentId = stored.agentId,
                parentAgentId = stored.parentAgentId,
                rootAgentId = stored.rootAgentId,
                name = if (stored.parentAgentId == null) getSessionName(stored.agentId) else settings?.name,
                cwd = cwd,
                providerConfig = provider,
                running = running,
                completionStatus = stored.completionStatus,
                updatedAt = updatedAt,
                online = cwd.environmentId in onlineEnvironments,
                createdAt = storage.getCommitAtOrBefore(0)?.createdAt,
                hasPendingAsk = hasPendingAsk,
                awaitingEvent = frontier.isAwaitPending,
                hasError = hasError,
            )
        }
        val limit = query.idleLimit ?: 20
        var idle = 0
        val page = children.map { project(it) }.sortedWith(
            compareBy<SubagentSummary> { it.status }.thenByDescending { it.updatedAt }.thenByDescending { it.agentId },
        ).filter { it.status != TaskSessionStatus.Idle || idle++ < limit }
        return SubagentsSnapshot(
            children = page,
            parent = parent?.let { project(it) },
            hiddenIdleCount = (idle - limit).coerceAtLeast(0),
            selected = if (query.metadataOnly) project(record) else null,
            selectedSessionLifecycle = selectedLifecycle,
        )
    }

    override suspend fun openAgent(agentId: AgentId): KodexAgentSession? =
        error("StatelessTestSessionRepository does not open resident sessions.")

    override suspend fun open(rootAgentId: AgentId): KodexAgentSession =
        error("StatelessTestSessionRepository does not open resident sessions.")

    override suspend fun closeSession(rootAgentId: AgentId) = Unit
    override suspend fun closeAllSessions() = Unit
}

private data class SessionEntrySnapshot(
    val storage: MutableKodexAgentStorage,
    val raw: InMemoryKodexAgentStorage,
    val cwd: AgentCwd,
    val provider: AgentProviderConfig,
    val archivedAt: Instant?,
    val hasSchedule: Boolean,
    val name: String?,
)

private data class SubagentNeighborhoodSnapshot(
    val record: StoredAgent,
    val children: List<StoredAgent>,
    val parent: StoredAgent?,
    val selectedSessionLifecycle: SessionLifecycle?,
)

internal class InMemoryBackendPersistence(
    owner: CoroutineScope,
    private val dependencies: KodexAgentDependencies,
    private val checkAdmission: () -> Unit = {},
    turnStore: TurnStore = dependencies.turnStore ?: InMemoryTurnStore(),
    scheduleRepositoryFactory: (isChildAgent: suspend (AgentId) -> Boolean) -> TestScheduleRepository = { isChild ->
        TestScheduleRepository(isChildAgent = isChild, clock = dependencies.clock)
    },
    override val agentSql: BackendAgentSqlService? = null,
    override val acpClientConfigService: AcpClientConfigService? = null,
    override val acpAccountUsageStore: AcpAccountUsageStore? = null,
    override val invocationVerifier: AgentInvocationVerifier = AgentInvocationVerifier { _, _ -> true },
) : BackendPersistence {
    private val persistenceScope: CoroutineScope =
        CoroutineScope(owner.coroutineContext.minusKey(Job) + SupervisorJob())
    private val drainMutex = Mutex()
    private var drainResult: Result<Unit>? = null

    @Volatile
    private var stopping = false
    private var scheduleRunnerJob: Job? = null
    override val runnerFailure: CompletableDeferred<Throwable> = CompletableDeferred()

    private val groupsNonceFlow = MutableStateFlow(1L)
    private val perGroupNonces = MutableStateFlow<Map<AgentCwd, Long>>(emptyMap())
    private val remoteEnvironments = MutableStateFlow(
        listOf(
            EnvironmentDescriptor(
                EnvironmentId(FixtureDaemonId), "Fixture daemon", OsPlatform.Linux, "fixture",
                EnvironmentCapabilities(), EnvironmentStatus.Online, ConnectionGeneration(1),
            ),
        ),
    )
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

    override val scheduleRepository: TestScheduleRepository = scheduleRepositoryFactory { agentId ->
        sessions.getAgentRecord(agentId)?.parentAgentId != null
    }.apply {
        onScheduleCreated = { agentId -> sessions.unarchiveSession(agentId) }
    }

    val sessions: StatelessTestSessionRepository = StatelessTestSessionRepository(
        scope = persistenceScope,
        turnStore = turnStore,
        checkAdmission = ::ensureAdmission,
        onDelete = { deletedIds -> scheduleRepository.deleteForAgents(deletedIds) },
        onGroupsChanged = { affectedGroups ->
            groupsNonceFlow.update { it + 1L }
            perGroupNonces.update { current ->
                val updated = current.toMutableMap()
                for (group in affectedGroups) {
                    updated[group] = (updated[group] ?: 0L) + 1L
                }
                updated
            }
        },
        hasSchedules = { agentId -> scheduleRepository.hasSchedulesFor(agentId) },
        clock = dependencies.clock,
    )

    override val sessionRepository: KodexSessionRepository get() = sessions

    private fun ensureOpen() {
        persistenceScope.ensureActive()
        check(!stopping) { "Backend is stopping." }
    }

    override fun ensureAdmission() {
        ensureOpen()
        checkAdmission()
    }

    override val sessionGroupsNonce: Flow<Long> = groupsNonceFlow.asStateFlow()

    override val unifiedSessionCatalogNonce: Flow<Long> = combine(
        groupsNonceFlow,
        scheduleRepository.changesNonce,
        remoteEnvironments,
    ) { g, s, envs ->
        g * 1_000_003L + s * 1_009L + envs.hashCode()
    }.distinctUntilChanged()

    override suspend fun listSessionGroupHeads(): List<UnifiedSessionGroupSummary> {
        ensureAdmission()
        val entries = sessions.listEntries(includeArchived = true)
        return entries.groupBy { it.cwd }.entries.map { (group, groupEntries) ->
            val partitions = groupEntries.groupBy { it.lifecycle.kind }.mapValues { (_, partEntries) ->
                UnifiedSessionGroupPartition(
                    hasRunning = partEntries.any { it.running },
                    hasError = partEntries.any { it.hasError },
                    latestUpdatedAt = partEntries.mapNotNull { it.lastActivityAt }.maxOrNull(),
                )
            }
            UnifiedSessionGroupSummary(
                environmentId = group.environmentId,
                cwd = group.path,
                partitions = partitions,
            )
        }.sortedWith(
            compareByDescending<UnifiedSessionGroupSummary> { summary ->
                summary.partitions.values.mapNotNull { it.latestUpdatedAt }.maxOrNull()
            }.thenBy { it.environmentId }.thenBy { it.cwd },
        )
    }

    override suspend fun listUnifiedSessionsInGroup(query: UnifiedSessionGroupQuery): UnifiedSessionGroupPage {
        ensureAdmission()
        val envId = query.environmentId.trim()
        val online = getEnvironments().filter { it.status == EnvironmentStatus.Online }.map { it.environmentId.value }.toSet()
        val entries = sessions.listEntries(includeArchived = query.includeArchived)
            .filter {
                it.cwd.environmentId == envId &&
                    (query.cwd == null || it.cwd.path == query.cwd) &&
                    (query.includeScheduled || !it.lifecycle.isScheduled)
            }
            .sortedWith(compareByDescending<KodexSessionEntry> { it.lastActivityAt }.thenByDescending { it.rootAgentId })
        val shown = if (query.limit != null && query.limit!! >= 0) entries.take(query.limit!!) else entries
        val hidden = (entries.size - shown.size).coerceAtLeast(0)
        return UnifiedSessionGroupPage(
            environmentId = envId,
            entries = shown.map {
                val raw = sessions.rawStorageOrNull(it.rootAgentId)
                val frontier = raw?.currentFrontierKind()
                UnifiedSessionEntry(
                    rootAgentId = it.rootAgentId,
                    name = it.name,
                    cwd = it.cwd.path,
                    environmentId = it.cwd.environmentId,
                    lifecycle = it.lifecycle,
                    running = it.running,
                    hasPendingAsk = raw?.hasPendingAsk() == true,
                    awaitingEvent = frontier?.isAwaitPending == true,
                    hasError = it.hasError,
                    environmentOnline = it.cwd.environmentId in online,
                    createdAt = it.createdAt,
                    updatedAt = it.lastActivityAt,
                )
            },
            hiddenCount = hidden,
        )
    }

    override suspend fun listTaskSessions(query: UnifiedTasksQuery): UnifiedTasksSnapshot {
        ensureAdmission()
        return UnifiedTasksSnapshot(emptyList())
    }

    override suspend fun listSubagents(agentId: AgentId, query: io.github.stream29.kodex.rpc.models.SubagentsQuery): SubagentsSnapshot? {
        ensureAdmission()
        val online = getEnvironments().filter { it.status == EnvironmentStatus.Online }.map { it.environmentId.value }.toSet()
        return sessions.listSubagentsSnapshot(agentId, online, query)
    }

    override fun sessionGroupNonce(cwd: AgentCwd): Flow<Long> =
        perGroupNonces.map { it[cwd] ?: 0L }.distinctUntilChanged()

    override suspend fun listSessionGroups(): List<BackendSessionGroupSummary> {
        ensureAdmission()
        val entries = sessions.listEntries(includeArchived = true)
        return entries.groupBy { it.cwd }.entries.map { (groupKey, groupEntries) ->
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

    override suspend fun listManagedSchedules(): List<ManagedScheduleEntry> {
        ensureAdmission()
        val online = getEnvironments().filter { it.status == EnvironmentStatus.Online }.map { it.environmentId.value }.toSet()
        val entriesById = sessions.listEntries(includeArchived = true).associateBy { it.rootAgentId }
        return scheduleRepository.listAll().mapNotNull { record ->
            val entry = entriesById[record.agentId] ?: return@mapNotNull null
            val raw = sessions.rawStorageOrNull(record.agentId)
            ManagedScheduleEntry(
                record = record,
                sessionName = entry.name,
                cwd = entry.cwd.path,
                environmentId = entry.cwd.environmentId,
                environmentOnline = entry.cwd.environmentId in online,
                sessionRunning = entry.running,
                sessionHasPendingAsk = raw?.hasPendingAsk() == true,
                sessionAwaitingEvent = raw?.currentFrontierKind()?.isAwaitPending == true,
                sessionHasError = entry.hasError,
                createdAt = entry.createdAt,
                updatedAt = entry.lastActivityAt,
            )
        }
    }

    override suspend fun listSessionsInGroup(
        cwd: AgentCwd,
        includeArchived: Boolean,
        limit: Int?,
    ): BackendSessionGroupPage {
        ensureAdmission()
        val entries = sessions.listEntries(includeArchived = includeArchived).filter { it.cwd == cwd }.sortedWith(
            compareByDescending<KodexSessionEntry> { it.lastActivityAt }.thenByDescending { it.rootAgentId },
        )
        val shown = if (limit != null && limit >= 0) entries.take(limit) else entries
        val hidden = (entries.size - shown.size).coerceAtLeast(0)
        return BackendSessionGroupPage(entries = shown, hiddenCount = hidden)
    }

    override suspend fun getEnvironments(): List<EnvironmentDescriptor> {
        ensureAdmission()
        return remoteEnvironments.value
    }

    override fun getEnvironmentsFlow(): Flow<List<EnvironmentDescriptor>> = remoteEnvironments.asStateFlow()

    override val environmentShells: BackendEnvironmentShells = InMemoryBackendEnvironmentShells { remoteEnvironments.value }

    override var workspaceFiles: BackendWorkspaceFiles? = null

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
                            val existing = sessions.getAgentRecord(agentId)
                            if (existing == null) {
                                scheduleRepository.delete(record.scheduleId)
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
                                    nextCronTriggerAt(
                                        CronExpression(cronExpr),
                                        maxOf(fireTime, record.triggerAt),
                                        record.zoneId?.let(TimeZone::of) ?: TimeZone.currentSystemDefault(),
                                    )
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

    override suspend fun shutdownSessions(): Unit = withContext(NonCancellable) {
        stopping = true
        scheduleRunnerJob?.cancel()
        scheduleRunnerJob?.join()
        sessions.closeAllSessions()
    }

    override suspend fun closeAndDrain(): Unit = withContext(NonCancellable) {
        drainMutex.withLock {
            val result = drainResult ?: runCatching {
                stopping = true
                scheduleRunnerJob?.cancel()
                closeBackendResources(
                    null,
                    { scheduleRunnerJob?.join() },
                    { sessions.closeAllSessions() },
                    { sessions.turnStore.close() },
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
    openOAuthListener: suspend (CoroutineScope, OAuthTarget, List<String>) -> OAuthLoopbackListener = { _, _, _ ->
        error("OAuth listener not configured in test.")
    },
    turnStore: TurnStore? = null,
    acpClientConfigService: AcpClientConfigService? = null,
    invocationVerifier: AgentInvocationVerifier = AgentInvocationVerifier { _, _ -> true },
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
    turnStore = turnStore,
    providerRepository = providerRepository,
    openOAuthListener = openOAuthListener,
    createPersistence = { owner, dependencies, admission ->
        InMemoryBackendPersistence(
            owner = owner,
            dependencies = dependencies,
            checkAdmission = admission,
            turnStore = turnStore ?: InMemoryTurnStore(),
            acpClientConfigService = acpClientConfigService,
            invocationVerifier = invocationVerifier,
        ).also { onPersistenceCreated(it) }
    },
    block = block,
)
