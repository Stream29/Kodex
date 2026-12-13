package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.agentsession.contract.AgentCompletionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError

import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.AgentForkRejected
import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.AskUserApplicationService
import io.github.stream29.kodex.agentsession.contract.InteractiveControlAdmissionResult
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.SchedulesPreventArchiving
import io.github.stream29.kodex.agentsession.contract.SessionApplicationService
import io.github.stream29.kodex.agentsession.contract.SessionArchiveResult
import io.github.stream29.kodex.agentsession.contract.StoredAgent
import io.github.stream29.kodex.agentsession.contract.StoredAgentSummary
import io.github.stream29.kodex.agentsession.contract.TurnApplicationService
import io.github.stream29.kodex.agentsession.test.TestDaemonId
import io.github.stream29.kodex.agentsession.test.withTestToolSet
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SessionLifecycle
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContinuationInvalid
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.completionScopeKey
import io.github.stream29.kodex.agentstorage.contract.AgentAlreadyCompletedException
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TerminalCompletionPreemptedException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.agentstorage.contract.getCommitExact
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.contract.getSettingsAtOrNull
import io.github.stream29.kodex.agentstorage.contract.getUnstableAtOrNull
import io.github.stream29.kodex.agentstorage.inmemory.InMemoryKodexAgentStorage
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.ControlDeduplicationScope
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.inmemory.InMemoryTurnStore
import io.github.stream29.kodex.app.sessioncatalog.contract.SessionRunnerKind
import io.github.stream29.kodex.app.sessioncatalog.contract.UnifiedSessionEntry
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.rpcexception.SessionNotFound
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val FixtureCwd = AgentCwd(TestDaemonId, ".")
private val FixtureProvider = AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))

/** Timeline, metadata, schedules and pending timeout jobs shared by peer fixture repositories. */
public class InMemorySessionStore {
    internal val mutex = Mutex()
    internal val agents = linkedMapOf<AgentId, SessionNode>()
    internal val schedules = linkedMapOf<Long, ScheduleRecord>()
    internal var nextId = 0
    internal var nextScheduleId = 1L
    internal val roots = MutableStateFlow<List<AgentId>>(emptyList())
    internal val turnStore = InMemoryTurnStore()
    internal val nextTriggerAt = MutableStateFlow<Instant?>(null)
    internal val scheduleChangesNonce = MutableStateFlow(0L)

    internal fun hasSchedulesLocked(rootAgentId: AgentId): Boolean =
        schedules.values.any { it.agentId == rootAgentId }

    internal fun publishScheduleChangeLocked() {
        nextTriggerAt.value = schedules.values.minOfOrNull { it.triggerAt }
        scheduleChangesNonce.value += 1L
    }
}

/** The test host scope owns delayed timeout delivery jobs; no runtime or Turn lease is retained. */
public class InMemoryKodexSessionRepository internal constructor(
    scope: CoroutineScope,
    dependencies: KodexAgentDependencies,
    private val store: InMemorySessionStore,
    private val onDelete: suspend (Set<AgentId>) -> Unit,
    private val onSessionGroupsChanged: suspend (Set<AgentCwd>) -> Unit,
    private val executionReconfigureHooks: ExecutionReconfigureHooks,
) : SessionApplicationService, TurnApplicationService, AskUserApplicationService, CoroutineScope by scope {
    private val dependencies = KodexAgentDependencies(
        client = dependencies.client,
        modelCatalog = dependencies.modelCatalog,
        contextSettings = dependencies.contextSettings,
        clock = dependencies.clock,
        turnStore = dependencies.turnStore,
        toolSetFactory = dependencies.toolSetFactory,
        remoteContextProvider = dependencies.remoteContextProvider,
        additionalToolSpecs = dependencies.additionalToolSpecs,
        registeredEnvironmentNames = dependencies.registeredEnvironmentNames,
        providerResolver = dependencies.providerResolver,
        modelResolver = dependencies.modelResolver,
        acpProviderFactory = dependencies.acpProviderFactory,
        loadAgentPath = dependencies.loadAgentPath,
        readCompletionStatus = { getAgentRecord(it)?.completionStatus },
        hasPendingCompletionForTerminal = ::hasPendingCompletionForTerminal,
    ).withTestToolSet()
    public val turnStore: TurnStore = dependencies.turnStore ?: store.turnStore

    private suspend fun <T> locked(action: suspend () -> T): T = store.mutex.withLock {
        check(isActive) { "Session repository is closed." }
        action()
    }

    private fun root(id: AgentId): SessionNode =
        requireNotNull(store.agents[id]?.takeIf { it.identity.parentAgentId == null }) { "No root session for $id." }

    private fun install(node: SessionNode) {
        val id = node.identity.agentId
        check(id !in store.agents) { "Agent $id already exists." }
        store.agents[id] = node
        if (node.identity.parentAgentId == null) store.roots.value = (store.roots.value + id).sorted()
    }

    private fun newNode(
        cwd: AgentCwd,
        provider: AgentProviderConfig,
        parent: StoredAgent? = null,
    ): SessionNode {
        val id = AgentId(store.nextId++)
        return SessionNode(StoredAgent(id, parent?.rootAgentId ?: id, parent?.agentId, false),
            InMemoryKodexAgentStorage.empty(id, cwd, provider))
    }

    public override suspend fun create(cwd: AgentCwd, providerConfig: AgentProviderConfig): AgentId =
        locked { newNode(cwd, providerConfig).also(::install).identity.agentId }
            .also { onSessionGroupsChanged(setOf(cwd)) }

    public override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = locked { store.agents[agentId]?.identity }
    public suspend fun hasPendingCompletionForTerminal(agentId: AgentId, terminalId: EnvironmentTerminalRef): Boolean =
        locked {
            val node = store.agents[agentId] ?: return@locked false
            node.pendingMutex.withLock { terminalId in node.completionGuards }
        }

    public override suspend fun getAgentCwd(agentId: AgentId): AgentCwd? = locked { store.agents[agentId]?.storage?.getWorkspace() }
    public override suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage? = storageOrNull(agentId)

    /** Mutable test setup handle, guarded by repository and Agent lifetime, not by turn lifetime. */
    public suspend fun storageOrNull(agentId: AgentId): MutableObservableKodexAgentStorage? =
        locked { store.agents[agentId]?.handle() }

    private fun SessionNode.handle(): MutableObservableKodexAgentStorage = SessionTimeline(
        this,
        storage.withAccess({ check(isActive && !deleted.value) { "Agent timeline is closed." } }),
        if (identity.parentAgentId == null) onSessionGroupsChanged else { _ -> },
    )

    private suspend fun isRunning(id: AgentId) = turnStore.getTurnState(id) is TurnState.Active

    public override suspend fun enqueue(
        agentId: AgentId,
        control: TurnControl,
        deduplicationScope: ControlDeduplicationScope,
    ): ControlAdmission = locked {
        check(agentId in store.agents) { "Missing Agent $agentId." }
        turnStore.enqueueControl(agentId, control, deduplicationScope)
    }

    public override suspend fun archiveSession(rootAgentId: AgentId): SessionArchiveResult? {
        val (result, cwd) = locked {
            val node = store.agents[rootAgentId]?.takeIf { it.identity.parentAgentId == null }
                ?: return@locked null to null
            if (store.hasSchedulesLocked(rootAgentId)) throw SchedulesPreventArchiving()
            val existing = node.archivedAt
            if (existing != null) {
                SessionArchiveResult(SessionLifecycle.Archived(existing), changed = false) to null
            } else {
                val now = dependencies.clock.now()
                node.archivedAt = now
                SessionArchiveResult(SessionLifecycle.Archived(now), changed = true) to node.storage.getWorkspace()
            }
        }
        cwd?.let { onSessionGroupsChanged(setOf(it)) }
        return result
    }

    public override suspend fun unarchiveSession(rootAgentId: AgentId): SessionArchiveResult? {
        val (result, cwd) = locked {
            val node = store.agents[rootAgentId]?.takeIf { it.identity.parentAgentId == null }
                ?: return@locked null to null
            val hasSchedule = store.hasSchedulesLocked(rootAgentId)
            if (node.archivedAt == null) {
                SessionArchiveResult(SessionLifecycle.fromFacts(null, hasSchedule), changed = false) to null
            } else {
                node.archivedAt = null
                SessionArchiveResult(SessionLifecycle.fromFacts(null, hasSchedule), changed = true) to
                    node.storage.getWorkspace()
            }
        }
        cwd?.let { onSessionGroupsChanged(setOf(it)) }
        return result
    }

    public override suspend fun admitInteractiveControl(
        agentId: AgentId,
        admitTimeout: Duration,
        admit: suspend () -> ControlAdmission,
    ): InteractiveControlAdmissionResult? {
        val (result, cwd) = locked {
            val node = store.agents[agentId] ?: return@locked null to null
            val admission = withTimeout(admitTimeout) { admit() }
            if (admission != ControlAdmission.Accepted) {
                return@locked InteractiveControlAdmissionResult(admission = admission) to null
            }
            val (reopened, unarchived, group) = node.pendingMutex.withLock {
                val wasCompleted = node.identity.completed
                if (wasCompleted) {
                    node.identity = node.identity.copy(completionStatus = null)
                    node.completionGuards.remove(null)
                }
                val wasArchived = node.identity.parentAgentId == null && node.archivedAt != null
                if (wasArchived) {
                    node.archivedAt = null
                }
                val affected = if (wasCompleted || wasArchived) node.storage.getWorkspace() else null
                Triple(wasCompleted, wasArchived, affected)
            }
            InteractiveControlAdmissionResult(
                admission = admission,
                reopenedAgent = reopened,
                unarchivedSession = unarchived,
            ) to group
        }
        cwd?.let { onSessionGroupsChanged(setOf(it)) }
        return result
    }

    public override suspend fun stop(agentId: AgentId, expectedLeaseId: TurnLeaseId?): StopResult = locked {
        check(agentId in store.agents) { "Missing Agent $agentId." }
        turnStore.signalCancel(agentId, expectedLeaseId)
    }

    /** Runs one wakeup through the production TurnRunner, without retaining an execution owner. */
    public suspend fun drainControls(agentId: AgentId, onLeaseAcquired: () -> Unit = {}) {
        newRuntime(agentId).drainControls(onLeaseAcquired)
    }

    /** An uncached execution entry point, also used to exercise standalone operations such as compact. */
    public suspend fun newRuntime(agentId: AgentId): AgentRuntime {
        val (storage, isSubagent) = locked {
            val node = checkNotNull(store.agents[agentId]) { "Missing Agent $agentId." }
            node.handle() to (node.identity.parentAgentId != null)
        }
        return buildMasterAgentRuntime(
            storage = storage,
            answerAskUser = { askId, response -> answer(agentId, askId, response) },
            dependencies = dependencies,
            turnStore = turnStore,
            executionReconfigureHooks = executionReconfigureHooks,
            isSubagent = isSubagent,
        )
    }

    public override suspend fun create(
        agentId: AgentId, questions: RequestUserInputArgs, deliveryMode: AskUserDeliveryMode,
    ): AskUserEntry =
        locked {
            val node = checkNotNull(store.agents[agentId])
            if (node.identity.completed) throw AgentAlreadyCompletedException(agentId)
            val storage = node.storage
            storage.createAskUser(questions, dependencies.clock.now(), deliveryMode).also {
                turnStore.publishHead(agentId, storage.currentHead())
            } to storage.getWorkspace()
        }.let { (ask, cwd) ->
            onSessionGroupsChanged(setOf(cwd))
            ask
        }

    public override suspend fun answer(
        agentId: AgentId, askId: AskId, response: RequestUserInputResponse,
    ): AskUserEntry =
        locked {
            val node = checkNotNull(store.agents[agentId])
            val storage = node.storage
            val entry = storage.answerAskUser(askId, response, dependencies.clock.now())
            softReopenAndUnarchiveOnAnswerLocked(node)
            val head = storage.currentHead()
            turnStore.publishHead(agentId, head)
            if (entry.deliveryMode == AskUserDeliveryMode.SteerTurn) {
                turnStore.enqueueControl(
                    agentId,
                    TurnControl.Steer(
                        "ask-answer:${agentId.value}:${head.revertClock.value}:${askId.value}", head.revertClock,
                        listOf(StableAskUserEvent(askId, entry.questions, response)),
                    ),
                    ControlDeduplicationScope.System,
                )
            }
            entry to storage.getWorkspace()
        }.let { (ask, cwd) ->
            onSessionGroupsChanged(setOf(cwd))
            ask
        }

    private suspend fun softReopenAndUnarchiveOnAnswerLocked(node: SessionNode) {
        node.pendingMutex.withLock {
            if (node.identity.completed) {
                node.identity = node.identity.copy(completionStatus = null)
                node.completionGuards.remove(null)
            }
            if (node.identity.parentAgentId == null && node.archivedAt != null) {
                node.archivedAt = null
            }
        }
    }

    public override suspend fun spawnSubagent(
        parentAgentId: AgentId,
        settings: KodexAgentSettings,
        initialMessage: StableUserMessage,
    ): StoredAgent = locked {
        val parent = checkNotNull(store.agents[parentAgentId])
        check(!parent.identity.completed) { "Parent Agent $parentAgentId is complete." }
        val frontier = parent.storage.currentMainTrackFrontier()
        check(frontier.mainTrackIndex >= 0) { "Parent Agent $parentAgentId is not initialized." }
        val child = newNode(settings.cwd, settings.runner.providerConfig, parent.identity)
        child.storage.initialize(settings)
        parent.storage.commitIfAt(frontier.revertClock, frontier.turnClock, null,
            listOf(StableSubagentCreatedEvent(child.identity.agentId, settings.name.orEmpty())), dependencies.clock.now())
        install(child)
        val id = child.identity.agentId
        turnStore.publishHead(parentAgentId, parent.storage.currentHead())
        turnStore.publishHead(id, child.storage.currentHead())
        turnStore.enqueueControl(
            id,
            TurnControl.Steer(
                "agent:${id.value}:initial", child.storage.currentHead().revertClock, listOf(initialMessage),
            ),
            ControlDeduplicationScope.System,
        )
        child.identity to parent.storage.getWorkspace()
    }.let { (child, cwd) ->
        onSessionGroupsChanged(setOf(cwd))
        child
    }

    public override suspend fun completeAgent(
        agentId: AgentId, outcome: AgentCompletionOutcome, reason: String?,
        callerTerminalId: EnvironmentTerminalRef?,
    ): AgentCompletionResult = completeAgent(agentId, outcome, reason, callerTerminalId, enqueueSelfCleanup = true)

    private suspend fun completeAgent(
        agentId: AgentId, outcome: AgentCompletionOutcome, reason: String?,
        callerTerminalId: EnvironmentTerminalRef?, enqueueSelfCleanup: Boolean,
    ): AgentCompletionResult {
        val (result, group) = locked {
            val node = checkNotNull(store.agents[agentId]) { "Missing Agent $agentId." }
            node.pendingMutex.withLock {
                completeLocked(node, outcome, reason, callerTerminalId, enqueueSelfCleanup)
            }
        }
        group?.let { onSessionGroupsChanged(setOf(it)) }
        return result
    }

    // Caller holds store.mutex, then node.pendingMutex.
    @OptIn(ExperimentalUuidApi::class)
    private suspend fun completeLocked(
        node: SessionNode, outcome: AgentCompletionOutcome, reason: String?,
        callerTerminalId: EnvironmentTerminalRef?, enqueueSelfCleanup: Boolean,
    ): Pair<AgentCompletionResult, AgentCwd?> {
        val agentId = node.identity.agentId
        val parent = node.identity.parentAgentId?.let { store.agents.getValue(it) }
        val previous = node.identity.completionStatus
        val transitioned = previous == null
        node.identity = node.identity.copy(completionStatus = previous ?: outcome)
        node.cancelTimeouts()
        if (transitioned && enqueueSelfCleanup) {
            val head = node.storage.currentHead()
            val pending = node.storage.pendingAt(head.headIndex)
            val keys = pending.map { it.completionScopeKey() }.distinct().sorted()
            if (callerTerminalId != null || keys.isNotEmpty() || node.storage.getExecutionBinding().second is AgentProviderConfig.Acp) {
                val authorization = CompletionAuthorization(keys, head.headIndex)
                if (keys.isNotEmpty()) {
                    val terminal = callerTerminalId?.takeIf { id ->
                        pending.any { it is PendingSpawnTerminal || it is PendingSpawnTerminalAwait && it.terminalId == id }
                    }
                    node.completionGuards[terminal] = authorization
                }
                enqueueCompletionCleanup(agentId, head.revertClock, callerTerminalId, authorization)
            }
        }
        val cancelled = node.storage.cancelPendingAskUsers(AskUserCancellationReason.AgentCompleted).isNotEmpty()
        if (transitioned && parent != null && !parent.identity.completed) {
            val epoch = parent.storage.currentHead().revertClock
            turnStore.enqueueControl(
                parent.identity.agentId,
                TurnControl.Steer(
                    "agent:${agentId.value}:completed:${Uuid.generateV7()}", epoch,
                    listOf(StableSubagentCompletedEvent(agentId, outcome, reason)),
                ),
                ControlDeduplicationScope.System,
            )
        }
        return AgentCompletionResult(previous ?: outcome, transitioned, cancelled) to
            if (transitioned || cancelled) (parent ?: node).storage.getWorkspace() else null
    }

    @OptIn(ExperimentalUuidApi::class)
    private suspend fun enqueueCompletionCleanup(
        agentId: AgentId, epoch: RevertClock, terminalId: EnvironmentTerminalRef?, authorization: CompletionAuthorization,
    ) {
        turnStore.enqueueControl(
            agentId,
            TurnControl.ClearPending(
                commandId = "complete-clear-pending:${agentId.value}:${Uuid.generateV7()}",
                targetEpoch = epoch,
                includeAwaits = true,
                completedByTerminalId = terminalId,
                fromCompletion = true,
                allowedPendingKeys = authorization.keys,
                completionHeadIndex = authorization.headIndex,
            ),
            ControlDeduplicationScope.System,
        )
    }

    public override suspend fun reopenAgent(agentId: AgentId): Boolean {
        val group = locked {
            val node = store.agents[agentId]
                ?.takeIf { it.identity.completed } ?: return@locked null
            node.pendingMutex.withLock {
                node.identity = node.identity.copy(completionStatus = null)
                node.completionGuards.remove(null)
                node.storage.getWorkspace()
            }
        } ?: return false
        onSessionGroupsChanged(setOf(group))
        return true
    }

    public override suspend fun createAgentFork(
        sourceAgentId: AgentId,
        untilExclusive: Int?,
        expectedRevertClock: RevertClock?,
    ): AgentForkCopy? = locked {
        val sourceNode = store.agents[sourceAgentId] ?: return@locked null
        val source = sourceNode.storage
        val head = source.currentHead()
        if (expectedRevertClock != null && head.revertClock != expectedRevertClock) {
            throw RevertClockMismatchException(expectedRevertClock, head.revertClock)
        }
        if (isRunning(sourceAgentId)) throw AgentForkRejected.Running()
        if (head.headIndex < 0) throw AgentForkRejected.Uninitialized()
        if (untilExclusive != null && (untilExclusive <= 0 || untilExclusive - 1 > head.headIndex)) {
            throw AgentForkRejected.Boundary()
        }
        val last = untilExclusive?.minus(1) ?: head.headIndex
        val rows = source.getCommitsIn(0..last, expectedRevertClock = head.revertClock)
        if (rows.none { it.index == 0 && it.commit is KodexAgentSettings }) throw AgentForkRejected.Uninitialized()
        val settings = rows.last { it.commit is KodexAgentSettings }.commit as KodexAgentSettings
        val sourceTitle = if (sourceNode.identity.parentAgentId == null) {
            sourceNode.sessionName ?: settings.name.trim().ifEmpty { "Session $sourceAgentId" }
        } else {
            settings.name.trim().ifEmpty { "Agent #$sourceAgentId" }
        }
        val id = AgentId(store.nextId++)
        val target = SessionNode(StoredAgent(id, id, null, false), InMemoryKodexAgentStorage.importCommits(id, forkRows(rows)))
        target.sessionName = "[fork] $sourceTitle"
        install(target)
        AgentForkCopy(id, settings)
    }?.also { onSessionGroupsChanged(setOf(it.boundarySettings.cwd)) }

    public override suspend fun listEntries(includeArchived: Boolean): List<KodexSessionEntry> = locked {
        store.roots.value.mapNotNull { id -> root(id).takeIf { includeArchived || it.archivedAt == null }?.toEntry() }
    }

    public override suspend fun getEntry(rootAgentId: AgentId): KodexSessionEntry = locked { root(rootAgentId).toEntry() }

    private suspend fun SessionNode.toEntry(): KodexSessionEntry {
        val id = identity.agentId
        val (cwd, provider) = storage.getExecutionBinding()
        val latest = storage.latestIndex()
        val settingsName = if (latest >= 0) storage.getSettingsAtOrNull(latest)?.name?.trim()?.ifEmpty { null } else null
        val name = sessionName ?: settingsName
        val created = if (latest >= 0) {
            storage.getCommitExact(0).firstOrNull()?.createdAt?.takeUnless { it == Instant.DISTANT_PAST }
        } else null
        val updated = storage.getCommitAtOrBefore(latest)?.createdAt?.takeUnless { it == Instant.DISTANT_PAST }
        val lifecycle = SessionLifecycle.fromFacts(archivedAt, store.hasSchedulesLocked(id))
        val outcome = identity.completionStatus
        val frontierError = storage.currentFrontierKind().isError
        val hasLease = isRunning(id)
        return object : KodexSessionEntry {
            override val rootAgentId = id
            override val cwd = cwd
            override val providerConfig = provider
            override val name = name
            override val createdAt = created
            override val lastActivityAt = updated
            override val lifecycle = lifecycle
            override val completionStatus = outcome
            override val hasError = frontierError
            override val running = hasLease
            override suspend fun archive() { archiveSession(id) }
            override suspend fun unarchive() { unarchiveSession(id) }
        }
    }

    public override suspend fun getSessionName(rootAgentId: AgentId): String? = locked {
        store.agents[rootAgentId]?.sessionName
    }

    public override suspend fun renameSession(rootAgentId: AgentId, name: String) {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Session name must not be blank." }
        val cwd = locked {
            val node = store.agents[rootAgentId]?.takeIf { it.identity.parentAgentId == null } ?: throw SessionNotFound()
            node.sessionName = trimmed
            node.storage.getWorkspace()
        }
        onSessionGroupsChanged(setOf(cwd))
    }

    public override suspend fun compareAndSetDefaultSessionName(rootAgentId: AgentId, name: String): Boolean {
        val trimmed = name.trim()
        require(trimmed.isNotEmpty()) { "Session name must not be blank." }
        val cwd = locked {
            val node = store.agents[rootAgentId]?.takeIf { it.identity.parentAgentId == null } ?: return@locked null
            if (!node.sessionName.isNullOrBlank()) return@locked null
            node.sessionName = trimmed
            node.storage.getWorkspace()
        } ?: return false
        onSessionGroupsChanged(setOf(cwd))
        return true
    }

    public override suspend fun delete(rootAgentId: AgentId) {
        val (ids, cwd) = locked {
            val root = root(rootAgentId)
            val family = store.agents.values.filter { it.identity.rootAgentId == rootAgentId }
            if (family.any { it !== root && isRunning(it.identity.agentId) }) throw RunningSubagentsPreventDeletion()
            val active = turnStore.getTurnState(rootAgentId) as? TurnState.Active
            if (active != null) turnStore.signalCancel(rootAgentId, active.leaseId)
            val cwd = root.storage.getWorkspace()
            val ids = family.mapTo(linkedSetOf()) { node ->
                val id = node.identity.agentId
                node.pendingMutex.withLock {
                    node.deleted.value = true
                    node.storage.currentHead() // Barrier for writes that already passed the guard.
                    node.cancelTimeouts()
                }
                store.agents.remove(id)
                id
            }
            if (store.schedules.values.removeAll { it.agentId in ids }) {
                store.publishScheduleChangeLocked()
            }
            store.roots.value -= rootAgentId
            ids to cwd
        }
        onDelete(ids)
        onSessionGroupsChanged(setOf(cwd))
    }

    /** Seeds a root or child without introducing a spawn wakeup. */
    public suspend fun seedAgent(
        agentId: AgentId,
        rootAgentId: AgentId = agentId,
        parentAgentId: AgentId? = null,
        initialSettings: KodexAgentSettings? = null,
        sessionName: String? = initialSettings?.name,
    ): StoredAgent = locked {
        val cwd = initialSettings?.cwd ?: FixtureCwd
        val provider = initialSettings?.runner?.providerConfig ?: FixtureProvider
        val storage = InMemoryKodexAgentStorage.empty(agentId, cwd, provider)
        if (initialSettings != null) {
            storage.initialize(if (parentAgentId == null) initialSettings.copy(name = "") else initialSettings)
        }
        val identity = StoredAgent(agentId, rootAgentId, parentAgentId, false)
        val node = SessionNode(identity, storage)
        if (parentAgentId == null) node.sessionName = sessionName?.trim()?.takeIf(String::isNotEmpty)
        install(node)
        store.nextId = maxOf(store.nextId, agentId.value + 1)
        identity to cwd
    }.let { (identity, cwd) ->
        if (identity.parentAgentId == null) onSessionGroupsChanged(setOf(cwd))
        identity
    }

    public suspend fun readAgentNeighborhood(agentId: AgentId, metadataOnly: Boolean = false): AgentNeighborhood? = locked {
        val selected = store.agents[agentId]?.identity ?: return@locked null
        val selectedRoot = store.agents[selected.rootAgentId]
        val selectedSessionLifecycle = selectedRoot?.let {
            SessionLifecycle.fromFacts(it.archivedAt, store.hasSchedulesLocked(it.identity.agentId))
        } ?: SessionLifecycle.Active
        suspend fun SessionNode.summary(): StoredAgentSummary {
            val (cwd, provider) = storage.getExecutionBinding()
            val latest = storage.latestIndex()
            val name = if (identity.parentAgentId == null) sessionName
                else if (latest >= 0) storage.getSettingsAtOrNull(latest)?.name else null
            return StoredAgentSummary(
                identity = identity,
                name = name,
                cwd = cwd,
                providerConfig = provider,
                updatedAt = storage.getCommitAtOrBefore(latest)?.createdAt,
                createdAt = if (latest >= 0) storage.getCommitExact(0).firstOrNull()?.createdAt else null,
                frontierKind = storage.currentFrontierKind(),
                hasPendingAsk = storage.hasPendingAsk(),
            )
        }
        if (metadataOnly) return@locked AgentNeighborhood(
            children = emptyList(),
            parent = store.agents[selected.parentAgentId]?.summary(),
            selected = store.agents[agentId]?.summary(),
            selectedSessionLifecycle = selectedSessionLifecycle,
        )
        AgentNeighborhood(
            children = store.agents.values.filter { it.identity.parentAgentId == agentId }.map { it.summary() }
                .sortedWith(compareByDescending<StoredAgentSummary> { it.updatedAt }.thenByDescending { it.identity.agentId }),
            parent = store.agents[selected.parentAgentId]?.summary(),
            selectedSessionLifecycle = selectedSessionLifecycle,
        )
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun runningRoots(): Flow<Set<AgentId>> = store.roots.flatMapLatest { roots ->
        if (roots.isEmpty()) flowOf(emptySet())
        else combine(roots.map { id -> turnStore.subscribeTurnState(id).map { state -> id.takeIf { state is TurnState.Active } } }) {
            it.filterNotNull().toSet()
        }
    }.distinctUntilChanged()

    public suspend fun listManagedSchedules(schedules: ScheduleRepository, online: Set<String> = emptySet()): List<ManagedScheduleEntry> {
        val records = schedules.listAll()
        val catalog = unifiedEntries(records.mapTo(hashSetOf()) { it.agentId }, online).associateBy { it.rootAgentId }
        return records.mapNotNull { record ->
            val session = catalog[record.agentId] ?: return@mapNotNull null
            ManagedScheduleEntry(record).copy(
                sessionName = session.name, cwd = session.cwd, environmentId = session.environmentId,
                sessionCompletionStatus = session.completionStatus, sessionRunning = session.running,
                createdAt = session.createdAt, updatedAt = session.updatedAt,
                sessionHasPendingAsk = session.hasPendingAsk, sessionHasError = session.hasError,
                environmentOnline = session.environmentOnline,
            )
        }
    }

    internal suspend fun unifiedEntries(targets: Set<AgentId>, online: Set<String>): List<UnifiedSessionEntry> = locked {
        store.roots.value.map { id ->
            val node = root(id)
            val entry = node.toEntry()
            val frontier = node.storage.currentFrontierKind()
            val ask = node.storage.hasPendingAsk()
            val waiting = frontier.isAwaitPending
            val hasError = frontier.isError
            val lifecycle = SessionLifecycle.fromFacts(node.archivedAt, id in targets)
            val acp = entry.providerConfig as? AgentProviderConfig.Acp
            UnifiedSessionEntry(
                rootAgentId = id, runnerKind = if (acp == null) SessionRunnerKind.Responses else SessionRunnerKind.Acp,
                name = entry.name, cwd = entry.cwd.path, environmentId = entry.cwd.environmentId,
                lifecycle = lifecycle, completionStatus = entry.completionStatus, running = entry.running,
                hasPendingAsk = ask, awaitingEvent = waiting, hasError = hasError,
                environmentOnline = entry.cwd.environmentId in online, createdAt = entry.createdAt,
                updatedAt = entry.lastActivityAt, clientConfigId = acp?.clientConfigId,
            )
        }.sortedWith(compareByDescending<UnifiedSessionEntry> { it.updatedAt }.thenByDescending { it.rootAgentId })
    }

    private inner class SessionTimeline(
        private val node: SessionNode,
        private val storage: InMemoryKodexAgentStorage,
        private val notifyChange: suspend (Set<AgentCwd>) -> Unit,
    ) : MutableObservableKodexAgentStorage by storage {
        private suspend fun <T> mutation(action: suspend () -> T): T {
            val before = storage.getWorkspace()
            return action().also { notifyChange(setOf(before, storage.getWorkspace())) }
        }

        override suspend fun beginTurn() = node.pendingMutex.withLock { storage.beginTurn() }

        override suspend fun commitInitial(expectedRevertClock: RevertClock, commits: List<AgentCommit>, timestamp: Instant) =
            mutation {
                node.pendingMutex.withLock {
                    storage.commitInitial(expectedRevertClock, commits, timestamp)
                    scheduleTimeouts(expectedRevertClock, commits)
                }
            }

        override suspend fun commitIfAt(
            revertClock: RevertClock, turnClock: TurnClock, mainTrackIndex: MainTrackCommitIndex?,
            commits: List<AgentCommit>, timestamp: Instant,
        ): Int {
            suspend fun commit() =
                storage.commitIfAt(revertClock, turnClock, mainTrackIndex, commits, timestamp).also {
                    scheduleTimeouts(revertClock, commits)
                    if (commits.any { it is UnstableSnapshot && it.events.isEmpty() }) node.completionGuards.clear()
                }
            val failure = commits.filterIsInstance<StableError>().lastOrNull()
            if (failure == null) return mutation { node.pendingMutex.withLock { commit() } }
            val (index, group) = mutation {
                locked {
                    node.pendingMutex.withLock {
                        val written = commit()
                        node.cancelTimeouts()
                        val group = if (node.identity.parentAgentId != null) {
                            completeLocked(
                                node, AgentCompletionOutcome.Failure, failure.message, null, enqueueSelfCleanup = false,
                            ).second
                        } else {
                            null
                        }
                        written to group
                    }
                }
            }
            group?.let { onSessionGroupsChanged(setOf(it)) }
            return index
        }

        private fun scheduleTimeouts(revertClock: RevertClock, commits: List<AgentCommit>) {
            commits.filterIsInstance<UnstableSnapshot>().forEach { snapshot ->
                snapshot.events.filterIsInstance<PendingAwaitRecord>().forEach { scheduleTimeout(revertClock, it) }
            }
        }

        override suspend fun addPendingIfAt(
            revertClock: RevertClock, turnClock: TurnClock, pending: PendingRecord, timestamp: Instant,
        ) = mutation {
            node.pendingMutex.withLock {
                storage.addPendingIfAt(revertClock, turnClock, pending, timestamp).also {
                    if (pending is PendingAwaitRecord) scheduleTimeout(revertClock, pending)
                }
            }
        }

        override suspend fun patchSettingsIfAt(
            expectedRevertClock: RevertClock, expectedTurnClock: TurnClock?, trailingCommits: List<AgentCommit>,
            timestamp: Instant, transform: (KodexAgentSettings) -> KodexAgentSettings?,
        ): Int? {
            val before = storage.getWorkspace()
            return node.pendingMutex.withLock {
                storage.patchSettingsIfAt(expectedRevertClock, expectedTurnClock, trailingCommits, timestamp, transform)
                    ?.also { scheduleTimeouts(expectedRevertClock, trailingCommits) }
            }?.also { notifyChange(setOf(before, storage.getWorkspace())) }
        }

        // Called with pendingMutex held so delivery cannot race settlement, replacement or revert.
        private fun scheduleTimeout(revertClock: RevertClock, pending: PendingAwaitRecord) {
            val deadline = pending.timeoutAt ?: return
            val key = awaitTimeoutId(revertClock, pending.callId)
            if (node.timeouts[key]?.isActive == true) return
            val wait = (deadline - dependencies.clock.now()).coerceAtLeast(Duration.ZERO)
            node.timeouts[key] = launch {
                delay(wait)
                node.pendingMutex.withLock {
                    node.timeouts.remove(key)
                    turnStore.enqueueControl(
                        node.identity.agentId,
                        TurnControl.AwaitTimeout(key, revertClock, pending.callId),
                        ControlDeduplicationScope.System,
                    )
                }
            }
        }

        override suspend fun settlePendingIfAt(
            revertClock: RevertClock, turnClock: TurnClock, pending: PendingRecord,
            completed: AgentCommit.CompletedTool?, timestamp: Instant, trailingCommits: List<AgentCommit>,
            patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        ): Int = settlePending(revertClock, turnClock, pending, completed, timestamp, trailingCommits, patchSettings)

        override suspend fun settlePendingIfNotCompletedByTerminal(
            revertClock: RevertClock, turnClock: TurnClock, pending: PendingRecord,
            completed: AgentCommit.CompletedTool?, timestamp: Instant, trailingCommits: List<AgentCommit>,
            patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
            rejectIfTerminalGuarded: EnvironmentTerminalRef, rejectIfCompleted: Boolean,
        ): Int = settlePending(
            revertClock, turnClock, pending, completed, timestamp, trailingCommits, patchSettings,
            rejectIfTerminalGuarded, rejectIfCompleted,
        )

        private suspend fun settlePending(
            revertClock: RevertClock, turnClock: TurnClock, pending: PendingRecord,
            completed: AgentCommit.CompletedTool?, timestamp: Instant, trailingCommits: List<AgentCommit>,
            patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
            rejectIfTerminalGuarded: EnvironmentTerminalRef? = null, rejectIfCompleted: Boolean = false,
        ): Int = mutation {
            node.pendingMutex.withLock {
                if (rejectIfTerminalGuarded != null) {
                    val frontier = storage.currentMainTrackFrontier()
                    if (frontier.revertClock == revertClock && frontier.turnClock == turnClock &&
                        ((rejectIfCompleted && node.identity.completed) || rejectIfTerminalGuarded in node.completionGuards)
                    ) {
                        throw TerminalCompletionPreemptedException(rejectIfTerminalGuarded)
                    }
                }
                storage.settlePendingIfAt(revertClock, turnClock, pending, completed, timestamp, trailingCommits, patchSettings).also {
                    if (pending is PendingAwaitRecord) node.timeouts.remove(awaitTimeoutId(revertClock, pending.callId))?.cancel()
                    if (pending is PendingSpawnTerminalAwait) node.completionGuards.remove(pending.terminalId)
                    if (node.completionGuards.isNotEmpty() && storage.pendingAt(it).isEmpty()) node.completionGuards.clear()
                    scheduleTimeouts(revertClock, trailingCommits)
                }
            }
        }

        override suspend fun replacePendingIfAt(
            revertClock: RevertClock, turnClock: TurnClock, oldPending: PendingRecord, newPending: PendingRecord,
            timestamp: Instant,
        ) = mutation {
            node.pendingMutex.withLock {
                storage.replacePendingIfAt(revertClock, turnClock, oldPending, newPending, timestamp).also {
                    if (oldPending is PendingAwaitRecord) {
                        node.timeouts.remove(awaitTimeoutId(revertClock, oldPending.callId))?.cancel()
                    }
                    if (newPending is PendingAwaitRecord) scheduleTimeout(revertClock, newPending)
                }
            }
        }

        override suspend fun revertTo(expectedRevertClock: RevertClock, expectedTurnClock: TurnClock, commitIndex: Int): TimelineHead =
            mutation {
                node.pendingMutex.withLock {
                    val guards = node.completionGuards.toMap()
                    val frames = if (node.identity.completed && guards.isNotEmpty() && commitIndex >= -1) {
                        val boundaries = guards.values.map { it.headIndex } + commitIndex
                        val lower = boundaries.min()
                        val upper = boundaries.max()
                        if (lower >= upper) emptyList() else storage.getFirstCommitsIn(
                            (lower + 1)..upper, AgentCommitType.UnstableTypes, expectedRevertClock = expectedRevertClock,
                        ).map { row ->
                            row.index to (row.commit as UnstableSnapshot).events.mapTo(mutableSetOf()) { it.completionScopeKey() }
                        }
                    } else emptyList()
                    storage.revertTo(expectedRevertClock, expectedTurnClock, commitIndex).also { head ->
                        node.cancelTimeouts()
                        if (guards.isNotEmpty()) renewCompletionGuards(guards, frames, head)
                    }
                }
            }

        private suspend fun renewCompletionGuards(
            guards: Map<EnvironmentTerminalRef?, CompletionAuthorization>,
            frames: List<Pair<Int, Set<String>>>,
            head: TimelineHead,
        ) {
            val surviving = storage.pendingAt(head.headIndex)
            val terminals = surviving.filterIsInstance<PendingSpawnTerminalAwait>().mapTo(mutableSetOf()) { it.terminalId }
            val renewed = linkedMapOf<EnvironmentTerminalRef?, MutableSet<String>>()
            for ((terminal, authorization) in guards) {
                val preservedTerm = terminal?.takeIf { it in terminals }
                val preservedKeys = if (node.identity.completed) {
                    val allowed = authorization.keys.toHashSet()
                    val lower = minOf(head.headIndex, authorization.headIndex)
                    val upper = maxOf(head.headIndex, authorization.headIndex)
                    val intervening = frames.filter { (index, _) -> index > lower && index <= upper }
                    surviving.mapNotNull { pending ->
                        pending.completionScopeKey().takeIf { key ->
                            key in allowed && (pending is PendingSpawnTerminalAwait || intervening.all { (_, keys) -> key in keys })
                        }
                    }
                } else emptyList()
                if (preservedTerm != null || preservedKeys.isNotEmpty()) {
                    renewed.getOrPut(preservedTerm) { mutableSetOf() }.addAll(preservedKeys)
                }
            }
            node.completionGuards.clear()
            for ((terminal, keys) in renewed) {
                val authorization = CompletionAuthorization(keys.sorted(), head.headIndex)
                node.completionGuards[terminal] = authorization
                enqueueCompletionCleanup(node.identity.agentId, head.revertClock, terminal, authorization)
            }
        }

        override suspend fun appendMessageCommit(message: String, timestamp: Instant, expectedRevertClock: RevertClock?) =
            mutation {
                storage.appendMessageCommit(message, timestamp, expectedRevertClock).also {
                    turnStore.publishHead(node.identity.agentId, storage.currentHead())
                }
            }

        override suspend fun createAskUser(
            questions: RequestUserInputArgs, timestamp: Instant, deliveryMode: AskUserDeliveryMode,
            expectedRevertClock: RevertClock?,
        ) = mutation {
            locked {
                if (node.identity.completed) throw AgentAlreadyCompletedException(node.identity.agentId)
                storage.createAskUser(questions, timestamp, deliveryMode, expectedRevertClock)
            }
        }

        override suspend fun answerAskUser(
            askId: AskId, response: RequestUserInputResponse, timestamp: Instant, expectedRevertClock: RevertClock?,
        ) = mutation {
            locked {
                storage.answerAskUser(askId, response, timestamp, expectedRevertClock).also {
                    softReopenAndUnarchiveOnAnswerLocked(node)
                }
            }
        }
    }
}

/** Creates a repository with no per-Agent coroutine scopes or resident runtime table. */
public fun CoroutineScope.InMemoryKodexSessionRepository(
    dependencies: KodexAgentDependencies,
    store: InMemorySessionStore = InMemorySessionStore(),
    onDelete: suspend (Set<AgentId>) -> Unit = {},
    onSessionGroupsChanged: suspend (Set<AgentCwd>) -> Unit = {},
    executionReconfigureHooks: ExecutionReconfigureHooks = ExecutionReconfigureHooks.NoOp,
): InMemoryKodexSessionRepository =
    InMemoryKodexSessionRepository(this, dependencies, store, onDelete, onSessionGroupsChanged, executionReconfigureHooks)

internal class SessionNode(var identity: StoredAgent, val storage: InMemoryKodexAgentStorage) {
    val deleted = MutableStateFlow(false)
    val pendingMutex = Mutex()
    val timeouts = mutableMapOf<String, Job>()
    val completionGuards = mutableMapOf<EnvironmentTerminalRef?, CompletionAuthorization>()
    var archivedAt: Instant? = null
    var sessionName: String? = null

    fun cancelTimeouts() {
        timeouts.values.forEach { it.cancel() }
        timeouts.clear()
    }
}

internal data class CompletionAuthorization(val keys: List<String>, val headIndex: Int)

private suspend fun KodexAgentStorage.pendingAt(index: Int): List<PendingRecord> =
    if (index < 0) emptyList() else getUnstableAtOrNull(index).orEmpty()

private fun awaitTimeoutId(epoch: RevertClock, callId: String) = "await-timeout:${epoch.value}:$callId"

private fun forkRows(rows: List<IndexedAgentCommit>): List<IndexedAgentCommit> {
    val checkpoint = rows.lastOrNull { it.commit.commitType in AgentCommitType.CompactionCheckpointTypes }
    val from = checkpoint?.index ?: 0
    val retained = rows.filter { it.index == 0 || it.index >= from }
    val result = retained.mapNotNull { row ->
        val commit = when (val original = row.commit) {
            is UnstableSnapshot -> UnstableSnapshot(original.events.filterNot { it is PendingAwaitRecord })
            is AskUserSnapshot -> AskUserSnapshot(original.entries.filter { it.answer != null })
            else -> original.takeUnless {
                it.commitType in AgentCommitType.ContinuationTypes || it.commitType == AgentCommitType.EventSubagentCreated
            }
        }
        commit?.let { row.copy(commit = it) }
    }.toMutableList()
    if (checkpoint != null && from > 0) {
        val group = retained.filter { it.index == from }
        var ordinal = group.maxOf { it.ordinal }
        for (type in listOf(AgentCommitType.SettingsSnapshot, AgentCommitType.AskUserSnapshot, AgentCommitType.UnstableSnapshot)) {
            if (group.any { it.commit.commitType == type }) continue
            val prior = rows.lastOrNull { it.index < from && it.commit.commitType == type } ?: continue
            val commit = when (val original = prior.commit) {
                is UnstableSnapshot -> UnstableSnapshot(original.events.filterNot { it is PendingAwaitRecord })
                is AskUserSnapshot -> AskUserSnapshot(original.entries.filter { it.answer != null })
                else -> original
            }
            result += prior.copy(index = from, ordinal = ++ordinal, createdAt = checkpoint.createdAt, commit = commit)
        }
    }
    val tail = retained.last()
    val ordinal = maxOf(tail.ordinal, result.filter { it.index == tail.index }.maxOfOrNull { it.ordinal } ?: -1)
    result += tail.copy(ordinal = ordinal + 1, commit = StableContinuationInvalid("fork"))
    return result.sortedWith(compareBy<IndexedAgentCommit> { it.index }.thenBy { it.ordinal })
}
