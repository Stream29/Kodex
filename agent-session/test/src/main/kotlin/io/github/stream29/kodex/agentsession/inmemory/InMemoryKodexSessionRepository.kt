package io.github.stream29.kodex.agentsession.inmemory

import io.github.stream29.kodex.agentstate.contract.AgentState
import io.github.stream29.kodex.agentstate.contract.getStateAt

import io.github.stream29.kodex.agentsession.contract.AgentCompletionResult
import io.github.stream29.kodex.agentsession.contract.AgentReopenResult
import io.github.stream29.kodex.agentstorage.cleanmodels.DynamicEventId
import io.github.stream29.kodex.agentstorage.cleanmodels.EventOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCompletionOutcome
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentCompleted
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAgentReopened

import io.github.stream29.kodex.agentruntime.contract.AgentRuntime
import io.github.stream29.kodex.agentruntime.composition.buildMasterAgentRuntime
import io.github.stream29.kodex.agentruntime.contract.ExecutionReconfigureHooks
import io.github.stream29.kodex.agentschedule.contract.ManagedScheduleEntry
import io.github.stream29.kodex.agentschedule.contract.ScheduleRecord
import io.github.stream29.kodex.agentschedule.contract.ScheduleRepository
import io.github.stream29.kodex.agentsession.contract.AgentForkCopy
import io.github.stream29.kodex.agentsession.contract.AgentForkRejected
import io.github.stream29.kodex.agentsession.contract.AgentNeighborhood
import io.github.stream29.kodex.agentsession.contract.AgentSnapshotReadScope
import io.github.stream29.kodex.agentsession.contract.AskUserApplicationService
import io.github.stream29.kodex.agentsession.contract.InteractiveControlAdmissionResult
import io.github.stream29.kodex.agentsession.contract.KodexAgentDependencies
import io.github.stream29.kodex.agentsession.contract.KodexSessionEntry
import io.github.stream29.kodex.agentsession.contract.RunningSubagentsPreventDeletion
import io.github.stream29.kodex.agentsession.contract.SchedulesPreventArchiving
import io.github.stream29.kodex.agentsession.contract.KodexSessionRepository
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
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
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

private val FixtureCwd = AgentCwd(TestDaemonId, ".")
private val FixtureProvider = AgentProviderConfig.Responses("test-provider", OpenAiModelId("test-model"))

/** Timeline, metadata, schedules and pending timeout jobs shared by peer fixture repositories. */
public class InMemorySessionStore {
    internal val mutex = Mutex()
    internal val agents = linkedMapOf<AgentId, SessionNode>()
    internal val schedules = linkedMapOf<Long, ScheduleRecord>()
    internal val scheduleFireSeqs = linkedMapOf<Long, Long>()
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
) : KodexSessionRepository, TurnApplicationService, AskUserApplicationService, CoroutineScope by scope {
    private val dependencies = KodexAgentDependencies(
        client = dependencies.client,
        modelCatalog = dependencies.modelCatalog,
        contextSettings = dependencies.contextSettings,
        clock = dependencies.clock,
        turnStore = dependencies.turnStore,
        toolSetFactory = dependencies.toolSetFactory,
        remoteContextProvider = dependencies.remoteContextProvider,
        additionalToolSpecs = dependencies.additionalToolSpecs,
        providerResolver = dependencies.providerResolver,
        modelResolver = dependencies.modelResolver,
        acpProviderFactory = dependencies.acpProviderFactory,
        loadAgentPath = dependencies.loadAgentPath,
        readAgentState = ::readAgentState,
        availableShellsProvider = dependencies.availableShellsProvider,
    ).withTestToolSet()
    public override val turnStore: TurnStore = dependencies.turnStore ?: store.turnStore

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
        return SessionNode(StoredAgent(id, parent?.rootAgentId ?: id, parent?.agentId),
            InMemoryKodexAgentStorage.empty(id, cwd, provider))
    }

    public override suspend fun create(cwd: AgentCwd, providerConfig: AgentProviderConfig): AgentId =
        locked { newNode(cwd, providerConfig).also(::install).identity.agentId }
            .also { onSessionGroupsChanged(setOf(cwd)) }

    public override suspend fun getAgentRecord(agentId: AgentId): StoredAgent? = locked { store.agents[agentId]?.identity }

    public override suspend fun readAgentState(agentId: AgentId): AgentState? = locked {
        val node = store.agents[agentId] ?: return@locked null
        node.pendingMutex.withLock { node.storage.durableState() }
    }

    public override suspend fun getAgentCwd(agentId: AgentId): AgentCwd? = locked { store.agents[agentId]?.storage?.getWorkspace() }
    public override suspend fun getAgentStorage(agentId: AgentId): KodexAgentStorage? = storageOrNull(agentId)

    public override suspend fun <T> withAgentReadSnapshot(
        agentId: AgentId,
        block: suspend AgentSnapshotReadScope.() -> T,
    ): T? = locked {
        val node = store.agents[agentId] ?: return@locked null
        val agent = agentId
        var open = true
        val scope = object : AgentSnapshotReadScope {
            override val storage: KodexAgentStorage = node.storage.withAccess({
                check(open && isActive) { "Agent snapshot is closed." }
            })

            override suspend fun readNeighborhood(
                agentId: AgentId,
                includeChildren: Boolean,
                activeAgentIds: Set<AgentId>,
            ): AgentNeighborhood? {
                check(open && isActive) { "Agent snapshot is closed." }
                require(agentId == agent)
                return neighborhoodLocked(agentId, includeChildren)
            }
        }
        try {
            scope.block()
        } finally {
            open = false
        }
    }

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
            node.pendingMutex.withLock {
                val reopened = node.reopenChildLocked()
                val unarchived = node.identity.parentAgentId == null && node.archivedAt != null
                if (unarchived) node.archivedAt = null
                InteractiveControlAdmissionResult(
                    admission = admission,
                    reopenedAgent = reopened,
                    unarchivedSession = unarchived,
                    reopenedCompletionEventId = node.identity.completionEventId.takeIf { reopened },
                ) to if (reopened || unarchived) node.storage.getWorkspace() else null
            }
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
        checkNotNull(newRuntime(agentId)).drainControls(onLeaseAcquired)
    }

    /** An uncached execution entry point, also used to exercise standalone operations such as compact. */
    public override suspend fun newRuntime(agentId: AgentId): AgentRuntime? {
        val (storage, isSubagent) = locked {
            val node = store.agents[agentId] ?: return@locked null
            node.handle() to (node.identity.parentAgentId != null)
        } ?: return null
        return buildMasterAgentRuntime(
            storage = storage,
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
            val storage = node.storage
            storage.createAskUser(questions, dependencies.clock.now(), deliveryMode).also {
                turnStore.publishHead(agentId, storage.currentHead())
            } to storage.getWorkspace()
        }.let { (ask, cwd) ->
            onSessionGroupsChanged(setOf(cwd))
            ask
        }

    public override suspend fun answer(
        agentId: AgentId,
        askId: AskId,
        response: RequestUserInputResponse,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry =
        locked {
            val node = checkNotNull(store.agents[agentId])
            val storage = node.storage
            val entry = storage.answerAskUser(askId, response, dependencies.clock.now(), expectedRevertClock = expectedRevertClock)
            softReopenAndUnarchiveOnAnswerLocked(node)
            val head = storage.currentHead()
            turnStore.publishHead(agentId, head)
            if (entry.deliveryMode == AskUserDeliveryMode.SteerTurn) {
                val eventId = DynamicEventId.Resolved(agentId, head.revertClock, askId).encode()
                turnStore.enqueueControl(
                    agentId,
                    TurnControl.Steer(
                        commandId = "event:$eventId",
                        targetEpoch = head.revertClock,
                        events = listOf(StableAskUserEvent(askId, entry.questions, response)),
                        sourceEventId = eventId,
                        ownerAgentId = agentId,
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
            node.reopenChildLocked()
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
        agentId: AgentId,
        outcome: AgentCompletionOutcome,
        reason: String?,
    ): AgentCompletionResult {
        val (result, group) = locked {
            val node = checkNotNull(store.agents[agentId]) { "Missing Agent $agentId." }
            node.pendingMutex.withLock {
                requireNotNull(node.identity.parentAgentId) { "Root Session $agentId cannot be completed." }
                val previous = node.storage.durableState() as? AgentState.Completed
                val group = if (previous == null) {
                    val index = node.appendMarkerLocked(StableAgentCompleted(outcome, reason))
                    node.notifyParentLocked(index)
                } else null
                AgentCompletionResult(
                    outcome = previous?.outcome() ?: outcome,
                    transitioned = previous == null,
                    completionEventId = node.identity.completionEventId,
                ) to group
            }
        }
        group?.let { onSessionGroupsChanged(setOf(it)) }
        return result
    }

    private fun AgentState.Completed.outcome(): AgentCompletionOutcome = when (this) {
        AgentState.Completed.Success -> AgentCompletionOutcome.Success
        is AgentState.Completed.Failure -> AgentCompletionOutcome.Failure
    }

    // Caller holds store.mutex, then pendingMutex.
    private suspend fun SessionNode.appendMarkerLocked(marker: AgentCommit): Int {
        val frontier = storage.currentMainTrackFrontier()
        val index = storage.commitIfAt(
            frontier.revertClock, frontier.turnClock, null, listOf(marker), dependencies.clock.now(),
        )
        turnStore.publishHead(identity.agentId, storage.currentHead())
        return index
    }

    private suspend fun SessionNode.reopenChildLocked(): Boolean {
        if (identity.parentAgentId == null || storage.durableState() !is AgentState.Completed) return false
        appendMarkerLocked(StableAgentReopened())
        return true
    }

    private suspend fun SessionNode.notifyParentLocked(index: Int): AgentCwd? {
        val parentId = identity.parentAgentId ?: return null
        val parent = store.agents.getValue(parentId)
        val epoch = storage.currentHead().revertClock
        val result = storage.getStateAt(epoch, index) as? AgentState.Completed ?: return null
        val row = storage.getCommitExact(index, AgentCommitType.StateHistoryTypes, epoch).lastOrNull()
            ?.takeIf { it.commit.commitType in ResultTypes } ?: return null
        // In-memory rows have no SQL id. The revert clock distinguishes reused indices.
        val source = "completion-commit:${identity.agentId.value}:${epoch.value}:$index:${row.ordinal}"
        val event = StableSubagentCompletedEvent(
            identity.agentId, result.outcome(), (result as? AgentState.Completed.Failure)?.reason, identity.completionEventId,
        )
        turnStore.enqueueControl(
            parentId,
            TurnControl.Steer(
                commandId = "event:$source",
                targetEpoch = parent.storage.currentHead().revertClock,
                events = listOf(event),
                sourceEventId = source,
                ownerAgentId = parentId,
            ),
            ControlDeduplicationScope.System,
        )
        return parent.storage.getWorkspace()
    }

    public override suspend fun reopenAgent(agentId: AgentId): Boolean =
        reopenAgentWithResult(agentId).transitioned

    public override suspend fun reopenAgentWithResult(agentId: AgentId): AgentReopenResult {
        val (result, group) = locked {
            val node = store.agents[agentId] ?: return@locked AgentReopenResult(false) to null
            require(node.identity.parentAgentId != null) { "Root Session $agentId cannot be reopened." }
            node.pendingMutex.withLock {
                val reopened = node.reopenChildLocked()
                AgentReopenResult(
                    transitioned = reopened,
                    completionEventId = node.identity.completionEventId,
                ) to if (reopened) node.storage.getWorkspace() else null
            }
        }
        group?.let { onSessionGroupsChanged(setOf(it)) }
        return result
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
        val target = SessionNode(StoredAgent(id, id, null), InMemoryKodexAgentStorage.importCommits(id, forkRows(rows)))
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
        val phase = storage.durableState()
        val hasLease = isRunning(id)
        return object : KodexSessionEntry {
            override val rootAgentId = id
            override val cwd = cwd
            override val providerConfig = provider
            override val name = name
            override val createdAt = created
            override val lastActivityAt = updated
            override val lifecycle = lifecycle
            override val state = phase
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
        val identity = StoredAgent(agentId, rootAgentId, parentAgentId)
        val node = SessionNode(identity, storage)
        if (parentAgentId == null) node.sessionName = sessionName?.trim()?.takeIf(String::isNotEmpty)
        install(node)
        store.nextId = maxOf(store.nextId, agentId.value + 1)
        identity to cwd
    }.let { (identity, cwd) ->
        if (identity.parentAgentId == null) onSessionGroupsChanged(setOf(cwd))
        identity
    }

    public suspend fun readAgentMetadata(agentIds: List<AgentId>): Map<AgentId, AgentNeighborhood> = locked {
        buildMap {
            for (id in agentIds) neighborhoodLocked(id, includeChildren = false)?.let { put(id, it) }
        }
    }

    public suspend fun readAgentNeighborhood(agentId: AgentId, includeChildren: Boolean = true): AgentNeighborhood? =
        locked { neighborhoodLocked(agentId, includeChildren) }

    private suspend fun neighborhoodLocked(agentId: AgentId, includeChildren: Boolean): AgentNeighborhood? {
        val selected = store.agents[agentId]?.identity ?: return null
        val selectedSessionLifecycle = if (selected.parentAgentId == null) {
            store.agents[selected.rootAgentId]?.let {
                SessionLifecycle.fromFacts(it.archivedAt, store.hasSchedulesLocked(it.identity.agentId))
            } ?: SessionLifecycle.Active
        } else {
            null
        }
        suspend fun SessionNode.summary(): StoredAgentSummary {
            val (cwd, provider) = storage.getExecutionBinding()
            val latest = storage.latestIndex()
            val phase = storage.durableState()
            val name = if (identity.parentAgentId == null) sessionName
                else if (latest >= 0) storage.getSettingsAtOrNull(latest)?.name else null
            return StoredAgentSummary(
                identity = identity,
                name = name,
                cwd = cwd,
                providerConfig = provider,
                updatedAt = storage.getCommitAtOrBefore(latest)?.createdAt,
                createdAt = if (latest >= 0) storage.getCommitExact(0).firstOrNull()?.createdAt else null,
                state = phase,
                hasPendingAsk = storage.hasPendingAsk(),
            )
        }
        if (!includeChildren) return AgentNeighborhood(
            children = emptyList(),
            parent = store.agents[selected.parentAgentId]?.summary(),
            selected = store.agents[agentId]?.summary(),
            selectedSessionLifecycle = selectedSessionLifecycle,
        )
        return AgentNeighborhood(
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
                sessionRunning = session.running,
                createdAt = session.createdAt, updatedAt = session.updatedAt,
                sessionHasPendingAsk = session.hasPendingAsk, sessionAwaitingEvent = session.awaitingEvent,
                sessionHasError = session.hasError,
                environmentOnline = session.environmentOnline,
            )
        }
    }

    internal suspend fun unifiedEntries(targets: Set<AgentId>, online: Set<String>): List<UnifiedSessionEntry> = locked {
        store.roots.value.map { id ->
            val node = root(id)
            val entry = node.toEntry()
            val ask = node.storage.hasPendingAsk()
            val lifecycle = SessionLifecycle.fromFacts(node.archivedAt, id in targets)
            val acp = entry.providerConfig as? AgentProviderConfig.Acp
            UnifiedSessionEntry(
                rootAgentId = id, runnerKind = if (acp == null) SessionRunnerKind.Responses else SessionRunnerKind.Acp,
                name = entry.name, cwd = entry.cwd.path, environmentId = entry.cwd.environmentId,
                lifecycle = lifecycle, running = entry.running,
                hasPendingAsk = ask, awaitingEvent = entry.state is AgentState.AwaitPending, hasError = entry.hasError,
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

        private suspend fun <T : Int?> appendBatch(commits: List<AgentCommit>, action: suspend () -> T): T {
            if (commits.none { it.commitType in ResultTypes }) return node.pendingMutex.withLock { action() }
            val (index, group) = locked {
                node.pendingMutex.withLock {
                    val written = action()
                    val parentGroup = written?.let {
                        if (commits.any { it.commitType == AgentCommitType.Error || it.commitType == AgentCommitType.TurnAborted }) {
                            node.cancelTimeouts()
                        }
                        node.notifyParentLocked(it)
                    }
                    written to parentGroup
                }
            }
            group?.let { onSessionGroupsChanged(setOf(it)) }
            return index
        }

        override suspend fun beginTurn(
            expectedTurnClock: TurnClock?,
            verifyLease: (() -> Unit)?,
        ) = node.pendingMutex.withLock {
            storage.beginTurn(expectedTurnClock, verifyLease)
        }

        override suspend fun stopTurn(turnClock: TurnClock) =
            node.pendingMutex.withLock { storage.stopTurn(turnClock) }

        override suspend fun commitInitial(expectedRevertClock: RevertClock, commits: List<AgentCommit>, timestamp: Instant) =
            mutation {
                node.pendingMutex.withLock {
                    storage.commitInitial(expectedRevertClock, commits, timestamp)
                    scheduleTimeouts(expectedRevertClock, commits)
                }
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
            suspend fun commit(): Int {
                val hadUnstableChange = pendingDrafts != null || commits.any { it is UnstableSnapshot }
                val previousPending = if (hadUnstableChange) {
                    storage.currentHead().headIndex.takeIf { it >= 0 }?.let { storage.getUnstableAtOrNull(it) }.orEmpty()
                } else {
                    null
                }
                return storage.commitIfAt(
                    revertClock = revertClock,
                    turnClock = turnClock,
                    mainTrackIndex = mainTrackIndex,
                    commits = commits,
                    timestamp = timestamp,
                    replayThrough = replayThrough,
                    expectedLeaseId = expectedLeaseId,
                    pendingDrafts = pendingDrafts,
                    sourceEventIds = sourceEventIds,
                ).also { committedIdx ->
                    if (hadUnstableChange) {
                        val nextPending = storage.getUnstableAtOrNull(committedIdx).orEmpty()
                        syncTimeouts(revertClock, checkNotNull(previousPending), nextPending)
                    }
                }
            }
            return mutation { appendBatch(commits) { commit() } }
        }

        private fun syncTimeouts(
            revertClock: RevertClock,
            previousPending: List<PendingRecord>,
            nextPending: List<PendingRecord>,
        ) {
            val previousAwaits = previousPending.filterIsInstance<PendingAwaitRecord>()
            val nextAwaits = nextPending.filterIsInstance<PendingAwaitRecord>()
            val previousByCallId = previousAwaits.associateBy { it.callId }
            val nextByCallId = nextAwaits.associateBy { it.callId }
            for (previous in previousAwaits) {
                val next = nextByCallId[previous.callId]
                if (next == null || next.timeoutAt == null || next.timeoutAt != previous.timeoutAt) {
                    node.timeouts.remove(awaitTimeoutId(revertClock, previous.callId))?.cancel()
                }
            }
            for (next in nextAwaits) {
                val previous = previousByCallId[next.callId]
                if (next.timeoutAt != null && (previous == null || previous.timeoutAt != next.timeoutAt)) {
                    scheduleTimeout(revertClock, next)
                }
            }
        }

        private fun scheduleTimeouts(revertClock: RevertClock, commits: List<AgentCommit>) {
            commits.filterIsInstance<UnstableSnapshot>().forEach { snapshot ->
                snapshot.events.filterIsInstance<PendingAwaitRecord>().forEach { scheduleTimeout(revertClock, it) }
            }
        }

        override suspend fun addPendingIfAt(
            revertClock: RevertClock,
            turnClock: TurnClock,
            pending: PendingRecord,
            timestamp: Instant,
            expectedLeaseId: String?,
        ) = mutation {
            node.pendingMutex.withLock {
                storage.addPendingIfAt(revertClock, turnClock, pending, timestamp, expectedLeaseId).also {
                    if (pending is PendingAwaitRecord) scheduleTimeout(revertClock, pending)
                }
            }
        }

        override suspend fun patchSettingsIfAt(
            expectedRevertClock: RevertClock,
            expectedTurnClock: TurnClock?,
            trailingCommits: List<AgentCommit>,
            timestamp: Instant,
            expectedLeaseId: String?,
            transform: (KodexAgentSettings) -> KodexAgentSettings?,
        ): Int? {
            val before = storage.getWorkspace()
            return appendBatch(trailingCommits) {
                val snapshot = trailingCommits.filterIsInstance<UnstableSnapshot>().lastOrNull()
                val previousPending = if (snapshot != null) {
                    storage.currentHead().headIndex.takeIf { it >= 0 }?.let { storage.getUnstableAtOrNull(it) }.orEmpty()
                } else {
                    null
                }
                storage.patchSettingsIfAt(
                    expectedRevertClock,
                    expectedTurnClock,
                    trailingCommits,
                    timestamp,
                    expectedLeaseId,
                    transform,
                )?.also {
                    if (snapshot != null) {
                        syncTimeouts(expectedRevertClock, checkNotNull(previousPending), snapshot.events)
                    }
                }
            }?.also { notifyChange(setOf(before, storage.getWorkspace())) }
        }

        // Called with pendingMutex held so delivery cannot race settlement, replacement or revert.
        private fun scheduleTimeout(revertClock: RevertClock, pending: PendingAwaitRecord) {
            val deadline = pending.timeoutAt ?: return
            val key = awaitTimeoutId(revertClock, pending.callId)
            if (node.timeouts[key]?.isActive == true) return
            val wait = (deadline - dependencies.clock.now()).coerceAtLeast(Duration.ZERO)
            val awaitId = when (pending) {
                is PendingAwait -> pending.awaitId
                is PendingSpawnTerminalAwait -> pending.awaitId
            }
            node.timeouts[key] = launch {
                delay(wait)
                node.pendingMutex.withLock {
                    node.timeouts.remove(key)
                    val control: TurnControl = if (awaitId != null) {
                        TurnControl.BuiltinAwaitEvent(
                            commandId = "wait:${awaitId.value}",
                            targetEpoch = revertClock,
                            awaitId = awaitId,
                            callId = pending.callId,
                            outcome = EventOutcome.TimedOut(DynamicEventId.Timeout(awaitId).encode(), deadline),
                        )
                    } else {
                        TurnControl.AwaitTimeout(key, revertClock, pending.callId)
                    }
                    turnStore.enqueueControl(
                        node.identity.agentId,
                        control,
                        ControlDeduplicationScope.System,
                    )
                }
            }
        }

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
        ): Int = mutation {
            appendBatch(trailingCommits) {
                storage.settlePendingIfAt(
                    revertClock = revertClock,
                    turnClock = turnClock,
                    pending = pending,
                    completed = completed,
                    timestamp = timestamp,
                    trailingCommits = trailingCommits,
                    expectedLeaseId = expectedLeaseId,
                    sourceEventIds = sourceEventIds,
                    patchSettings = patchSettings,
                ).also {
                    if (pending is PendingAwaitRecord) node.timeouts.remove(awaitTimeoutId(revertClock, pending.callId))?.cancel()
                    scheduleTimeouts(revertClock, trailingCommits)
                }
            }
        }

        override suspend fun replacePendingIfAt(
            revertClock: RevertClock,
            turnClock: TurnClock,
            oldPending: PendingRecord,
            newPending: PendingRecord,
            timestamp: Instant,
            expectedLeaseId: String?,
        ) = mutation {
            node.pendingMutex.withLock {
                storage.replacePendingIfAt(revertClock, turnClock, oldPending, newPending, timestamp, expectedLeaseId).also {
                    if (oldPending is PendingAwaitRecord) {
                        node.timeouts.remove(awaitTimeoutId(revertClock, oldPending.callId))?.cancel()
                    }
                    if (newPending is PendingAwaitRecord) scheduleTimeout(revertClock, newPending)
                }
            }
        }

        override suspend fun revertTo(
            expectedRevertClock: RevertClock,
            expectedTurnClock: TurnClock,
            commitIndex: Int,
            expectedLeaseId: String?,
        ): TimelineHead = mutation {
            node.pendingMutex.withLock {
                storage.revertTo(expectedRevertClock, expectedTurnClock, commitIndex, expectedLeaseId).also {
                    node.cancelTimeouts()
                }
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
        ) = createAskUser(questions, timestamp, deliveryMode, expectedRevertClock, null).entry

        override suspend fun createAskUser(
            questions: RequestUserInputArgs, timestamp: Instant, deliveryMode: AskUserDeliveryMode,
            expectedRevertClock: RevertClock?,
            source: io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource?,
        ) = mutation {
            locked {
                storage.createAskUser(questions, timestamp, deliveryMode, expectedRevertClock, source)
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

private suspend fun InMemoryKodexAgentStorage.durableState(): AgentState {
    val head = currentHead()
    return getStateAt(head.revertClock, head.headIndex)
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

private val ResultTypes = AgentCommitType.TurnTerminalTypes + AgentCommitType.AgentCompleted

internal class SessionNode(val identity: StoredAgent, val storage: InMemoryKodexAgentStorage) {
    val deleted = MutableStateFlow(false)
    val pendingMutex = Mutex()
    val timeouts = mutableMapOf<String, Job>()
    var archivedAt: Instant? = null
    var sessionName: String? = null

    fun cancelTimeouts() {
        timeouts.values.forEach { it.cancel() }
        timeouts.clear()
    }
}

private fun awaitTimeoutId(epoch: RevertClock, callId: String) = "await-timeout:${epoch.value}:$callId"

private fun forkRows(rows: List<IndexedAgentCommit>): List<IndexedAgentCommit> {
    val checkpoint = rows.lastOrNull { it.commit.commitType in AgentCommitType.CompactionCheckpointTypes }
        // A switch can still need pre-boundary inputs, execution state and readback history.
        ?.takeUnless { it.commit.commitType == AgentCommitType.SwitchBoundary }
    val from = checkpoint?.index ?: 0
    val retained = rows.filter { it.index == 0 || it.index >= from }
    fun sanitizeAsk(snapshot: AskUserSnapshot): AskUserSnapshot = AskUserSnapshot(
        snapshot.entries.mapNotNull { entry ->
            val ans = entry.answer ?: return@mapNotNull null
            entry.copy(answer = ans.copy(resolvedEpoch = null), cancelled = null)
        },
    )
    fun sanitizeUnstable(snapshot: UnstableSnapshot): UnstableSnapshot = UnstableSnapshot(
        snapshot.events.filterNot { it is PendingAwaitRecord || it is PendingSpawnTerminal },
    )
    val result = retained.mapNotNull { row ->
        val commit = when (val original = row.commit) {
            is UnstableSnapshot -> sanitizeUnstable(original)
            is AskUserSnapshot -> sanitizeAsk(original)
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
                is UnstableSnapshot -> sanitizeUnstable(original)
                is AskUserSnapshot -> sanitizeAsk(original)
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
