@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.inmemory

import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.UpdatePlanArgs

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.AwaitId
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserAnswer
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellation
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserCancellationReason
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserDeliveryMode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserEntry
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AskUserSource
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.LlmRequestMeta
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableError
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.isSystemNotice
import io.github.stream29.kodex.agentstorage.contract.ext.selectsRetention
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSpawnTerminalResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableTerminalExitedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.UnstableSnapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyAnswered
import io.github.stream29.kodex.agentstorage.contract.AskUserAlreadyCancelled
import io.github.stream29.kodex.agentstorage.contract.AskUserCreation
import io.github.stream29.kodex.agentstorage.contract.AskUserEntryNotFound
import io.github.stream29.kodex.agentstorage.contract.MainTrackCommitIndex
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.MutableObservableKodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.PendingClearDecision
import io.github.stream29.kodex.agentstorage.contract.PendingRecordMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertReplayTypes
import io.github.stream29.kodex.agentstorage.contract.RevertedPendingEvidence
import io.github.stream29.kodex.agentstorage.contract.executionPositionInGroup
import io.github.stream29.kodex.agentstorage.contract.revertExecutionDecision
import io.github.stream29.kodex.agentstorage.contract.revertedControlSourceIds
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.RevertClockMismatchException
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.TurnErrorAlreadyCommittedException
import io.github.stream29.kodex.agentstorage.contract.TurnStopSnapshot
import io.github.stream29.kodex.agentstorage.contract.TurnClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstorage.contract.validateCommitBatch
import io.github.stream29.kodex.agentstorage.contract.validateStoredCommitBatch
import io.github.stream29.kodex.agentstorage.contract.PendingHistoryTypes
import io.github.stream29.kodex.agentstorage.contract.effectivePendingInGroup
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.spawnterminal.TerminalExecutionStatus
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

private val ReplayDriftTypes: Set<AgentCommitType> =
    AgentCommitType.CleanEventTypes intersect AgentCommitType.NonMainTrackTypes

private class CommitGroup(
    val index: Int,
    val records: List<IndexedAgentCommit>,
    val sourceEventIdsByOrdinal: Map<Int, String> = emptyMap(),
) {
    val isMainTrack = records.any { it.commit.commitType in AgentCommitType.MainTrackTypes }
}

private fun commitGroup(
    index: Int,
    commits: List<AgentCommit>,
    timestamp: Instant,
    sourceEventIdsByOrdinal: Map<Int, String> = emptyMap(),
): CommitGroup = CommitGroup(
    index,
    commits.mapIndexed { ordinal, commit ->
        val stored = if (commit is KodexAgentSettings && (commit.plan.plan.isNotEmpty() || commit.plan.explanation != null)) {
            commit.copy(plan = UpdatePlanArgs(plan = emptyList()))
        } else commit
        IndexedAgentCommit(index, stored, timestamp, ordinal)
    },
    sourceEventIdsByOrdinal,
)

/** All reads and writes of this timeline are serialized by [mutex]. */
private class InMemoryTimeline(
    val groups: MutableList<CommitGroup>,
    initialExecution: Pair<AgentCwd, AgentProviderConfig>? = null,
) {
    val mutex = Mutex()
    val nonce = MutableStateFlow(1L)
    val tail = MutableStateFlow(groups.lastOrNull()?.index ?: -1)
    var turn = TurnClock(0L)
    var lastStopped = TurnClock(0L)
    var nextAwaitId = 1L
    var askClock: Long = groups.asSequence()
        .flatMap { it.records.asSequence() }
        .mapNotNull { it.commit as? AskUserSnapshot }
        .flatMap { it.entries.asSequence() }
        .maxOfOrNull { it.askId.value } ?: 0L
    var mainIndex: MainTrackCommitIndex = lastMainIndex()
    var execution = latestSettings()?.let { it.cwd to it.runner.providerConfig } ?: initialExecution

    val headIndex: Int get() = groups.lastOrNull()?.index ?: -1
    fun head(): TimelineHead = TimelineHead(RevertClock(nonce.value), headIndex)
    fun frontier(): MainTrackFrontier = MainTrackFrontier(RevertClock(nonce.value), turn, mainIndex)

    fun committedSourceEventIds(candidates: Set<String>): Set<String> {
        if (candidates.isEmpty()) return emptySet()
        val found = HashSet<String>()
        for (group in groups) {
            for (sourceId in group.sourceEventIdsByOrdinal.values) {
                if (sourceId in candidates) found += sourceId
            }
        }
        return found
    }

    fun hasStopError(stopCommandId: String): Boolean =
        groups.any { group ->
            group.records.any { (it.commit as? StableError)?.stopCommandId == stopCommandId }
        }

    fun materializeDrafts(drafts: List<PendingToolDraft>, now: Instant): UnstableSnapshot =
        UnstableSnapshot(
            drafts.map { draft ->
                when (draft) {
                    is PendingToolDraft.Ready -> draft.record
                    is PendingToolDraft.Await -> {
                        check(nextAwaitId < Long.MAX_VALUE) { "InMemory AwaitId is exhausted." }
                        draft.intent.anchor(now, AwaitId(nextAwaitId++))
                    }
                }
            },
        )

    fun requireRevertClock(expected: RevertClock?) {
        val actual = RevertClock(nonce.value)
        if (expected != null && expected != actual) throw RevertClockMismatchException(expected, actual)
    }

    fun requireFrontier(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        replayThrough: Int? = null,
        expectedLeaseId: String? = null,
        selectsRetention: Boolean = false,
    ) {
        if (replayThrough != null) {
            val expectedMain = requireNotNull(mainTrackIndex) {
                "replayThrough requires a non-null mainTrackIndex."
            }
            require(replayThrough >= expectedMain) {
                "replayThrough ($replayThrough) must be >= mainTrackIndex ($expectedMain)."
            }
        }
        requireRevertClock(revertClock)
        val stopped = expectedLeaseId != null && turnClock == turn && turnClock.value > 0 && lastStopped == turnClock
        if (turnClock != turn || (mainTrackIndex != null && mainTrackIndex != mainIndex) || stopped) {
            throw MainTrackFrontierMismatchException(turnClock, mainTrackIndex, frontier(), stopped = stopped)
        }
        if (replayThrough != null && headIndex > replayThrough && ReplayDriftTypes.isNotEmpty()) {
            val drifted = positionsIn((replayThrough + 1)..headIndex).any { position ->
                groups[position].records.any { it.commit.commitType in ReplayDriftTypes }
            }
            val progressDrift = !drifted && selectsRetention && positionsIn((replayThrough + 1)..headIndex).any { position ->
                groups[position].records.any { (it.commit as? StableMessageCommit)?.isSystemNotice == false }
            }
            if (drifted || progressDrift) {
                throw MainTrackFrontierMismatchException(
                    turnClock,
                    mainTrackIndex,
                    frontier(),
                    expectedReplayThrough = replayThrough,
                    actualHeadIndex = headIndex,
                    progressDrift = progressDrift,
                )
            }
        }
    }

    inline fun <reified T : AgentCommit> latestRecord(): IndexedAgentCommit? =
        groups.asReversed().firstNotNullOfOrNull { group -> group.records.lastOrNull { it.commit is T } }

    fun latestSettings(): KodexAgentSettings? = latestRecord<KodexAgentSettings>()?.commit as? KodexAgentSettings

    fun latestPendingCommit(): IndexedAgentCommit? =
        groups.lastOrNull { group -> group.records.any { it.commit.commitType in PendingHistoryTypes } }
            ?.records?.effectivePendingInGroup()

    fun latestPending(): List<PendingRecord> =
        (latestPendingCommit()?.commit as? UnstableSnapshot)?.events.orEmpty()

    private fun latestAskUsers(): List<AskUserEntry> =
        (latestRecord<AskUserSnapshot>()?.commit as? AskUserSnapshot)?.entries.orEmpty()

    private fun syncExecution(settings: KodexAgentSettings?) {
        if (settings != null) execution = settings.cwd to settings.runner.providerConfig
    }

    private fun lastMainIndex(): MainTrackCommitIndex = groups.lastOrNull { it.isMainTrack }?.index ?: -1

    private fun positionAtOrAfter(index: Int): Int =
        groups.binarySearchBy(index) { it.index }.let { if (it < 0) -it - 1 else it }

    fun positionsIn(range: IntRange): IntRange {
        val endExclusive = if (range.last == Int.MAX_VALUE) groups.size else positionAtOrAfter(range.last + 1)
        return positionAtOrAfter(range.first) until endExclusive
    }

    private fun resolveSourceEventIds(
        commits: List<AgentCommit>,
        explicitSourceEventIds: Map<Int, String>,
    ): Map<Int, String> {
        val candidatesByEvent = LinkedHashMap<String, MutableList<Pair<Int, Boolean>>>()
        for ((ordinal, commit) in commits.withIndex()) {
            val inferred = when (commit) {
                is StableSpawnTerminal -> {
                    val out = (commit.result as? StableSpawnTerminalResult.Output)?.value
                    val ref = out?.terminalId
                    if (ref != null && out.status != TerminalExecutionStatus.Running) {
                        DynamicEventId.Exited(ref).encode() to true
                    } else null
                }
                is StableTerminalExitedEvent -> commit.terminalId?.let { DynamicEventId.Exited(it).encode() to false }
                is StableSubagentCompletedEvent -> commit.completionEventId?.let { it to false }
                else -> null
            }
            val eventId = explicitSourceEventIds[ordinal] ?: inferred?.first ?: continue
            val isTerminalToolAbsorber = inferred?.second == true && explicitSourceEventIds[ordinal] == null
            candidatesByEvent.getOrPut(eventId) { mutableListOf() }.add(ordinal to isTerminalToolAbsorber)
        }
        if (candidatesByEvent.isEmpty()) return emptyMap()
        val alreadyCommitted = committedSourceEventIds(candidatesByEvent.keys)
        val assigned = LinkedHashMap<Int, String>()
        for ((eventId, entries) in candidatesByEvent) {
            if (eventId in alreadyCommitted) continue
            val winner = entries.firstOrNull { it.second } ?: entries.first()
            assigned[winner.first] = eventId
        }
        return assigned
    }

    fun append(
        commits: List<AgentCommit>,
        timestamp: Instant,
        turnClockForError: TurnClock? = null,
        explicitSourceEventIds: Map<Int, String> = emptyMap(),
    ): CommitGroup {
        check(headIndex < Int.MAX_VALUE) { "Agent storage index is exhausted." }
        validateCommitBatch(commits, ::latestPending)
        val resolvedSourceIds = resolveSourceEventIds(commits, explicitSourceEventIds)
        val persisted = if (turnClockForError == null) commits else commits.map {
            if (it is StableError) it.copy(turnClock = turnClockForError.value, revertClock = nonce.value) else it
        }
        val group = commitGroup(headIndex + 1, persisted, timestamp, resolvedSourceIds)
        groups.add(group)
        if (group.isMainTrack) mainIndex = group.index
        syncExecution(commits.filterIsInstance<KodexAgentSettings>().singleOrNull())
        commits.filterIsInstance<AskUserSnapshot>().singleOrNull()?.let { snapshot ->
            askClock = maxOf(askClock, snapshot.entries.maxOfOrNull { it.askId.value } ?: 0L)
        }
        tail.value = group.index
        return group
    }

    fun revertTo(commitIndex: Int, resume: Boolean?, commandId: String?, timestamp: Instant = Clock.System.now()) {
        check(nonce.value < Long.MAX_VALUE) { "Agent storage revert clock is exhausted." }
        val end = if (commitIndex == Int.MAX_VALUE) groups.size else positionAtOrAfter(commitIndex + 1)
        val retained = groups.subList(0, end).asReversed()
        val retainedPending = (retained.firstOrNull { group -> group.records.any { it.commit.commitType in PendingHistoryTypes } }
            ?.records?.effectivePendingInGroup()?.commit as? UnstableSnapshot)?.events.orEmpty()
        val retainedState = retained.firstNotNullOfOrNull { group ->
            group.records.executionPositionInGroup { it.commit.commitType }?.commit
        }
        val decision = revertExecutionDecision(
            resume, commandId, retainedState?.commitType,
            retainedSettings = resume == true && retained.any { group -> group.records.any { it.commit is KodexAgentSettings } },
            hasReplayableHistory = resume == true && retained.any { group -> group.records.any { it.commit.commitType in RevertReplayTypes } },
            hasPending = retainedPending.isNotEmpty(),
        )
        val nextEpoch = RevertClock(nonce.value + 1)
        val retainedAsks = retained.firstNotNullOfOrNull { group ->
            group.records.asReversed().firstNotNullOfOrNull { it.commit as? AskUserSnapshot }?.entries
        }.orEmpty()
        val askSnapshot = if (retainedAsks.any { it.isPending && it.deliveryMode == AskUserDeliveryMode.SynchronousCli }) {
            val cancellation = AskUserCancellation(
                AskUserCancellationReason.WaiterDisconnected,
                timestamp,
                resolvedEpoch = nextEpoch,
            )
            AskUserSnapshot(retainedAsks.map { entry ->
                if (entry.isPending && entry.deliveryMode == AskUserDeliveryMode.SynchronousCli) {
                    entry.copy(cancelled = cancellation)
                } else {
                    entry
                }
            })
        } else null
        val commits = buildList {
            askSnapshot?.let(::add)
            if (retainedPending.isNotEmpty()) {
                val evidence = RevertedPendingEvidence(groups.subList(end, groups.size).asSequence()
                    .flatMap { it.records.asSequence() }.map { it.commit }.filter { it.commitType in RevertedPendingEvidence.types })
                add(UnstableSnapshot(emptyList()))
                retainedPending.mapNotNullTo(this) { evidence.settle(it) }
            }
            decision?.let(::add)
            if (isEmpty() && commandId != null) add(StableMessageCommit("History reverted.", systemNotice = true))
        }
        if (commits.isNotEmpty()) {
            check((retained.firstOrNull()?.index ?: -1) < Int.MAX_VALUE) { "Agent storage index is exhausted." }
            validateCommitBatch(commits) { retainedPending }
        }
        groups.subList(end, groups.size).clear()
        mainIndex = lastMainIndex()
        syncExecution(latestSettings())
        if (commits.isNotEmpty()) {
            val ids = revertedControlSourceIds(commits, commandId, decision)
            append(commits, timestamp, explicitSourceEventIds = ids)
        } else tail.value = headIndex
        nonce.value = nextEpoch.value
    }
}

/** Process-local mutable storage for tests and transient agent sessions. */
public actual class InMemoryKodexAgentStorage private constructor(
    private val timeline: InMemoryTimeline,
    public actual override val agentId: AgentId?,
    private val requireAccess: () -> Unit,
    private val onUnstableChanged: (IndexedAgentCommit?) -> Unit,
) : MutableObservableKodexAgentStorage {
    public actual override val cacheNonce: StateFlow<Long> = timeline.nonce.asStateFlow()
    public actual override val latestIndexFlow: StateFlow<Int> = timeline.tail.asStateFlow()

    public actual constructor(initialSettings: KodexAgentSettings, agentId: AgentId?) : this(
        InMemoryTimeline(mutableListOf(initialGroup(initialSettings))),
        agentId,
        requireAccess = {},
        onUnstableChanged = {},
    )

    public actual fun withAccess(
        requireAccess: () -> Unit,
        onUnstableChanged: (IndexedAgentCommit?) -> Unit,
    ): InMemoryKodexAgentStorage = InMemoryKodexAgentStorage(
        timeline,
        agentId,
        requireAccess = { this.requireAccess(); requireAccess() },
        onUnstableChanged = { snapshot -> this.onUnstableChanged(snapshot); onUnstableChanged(snapshot) },
    )

    private suspend inline fun <T> access(block: InMemoryTimeline.() -> T): T {
        currentCoroutineContext().ensureActive()
        return timeline.mutex.withLock {
            currentCoroutineContext().ensureActive()
            requireAccess()
            timeline.block()
        }
    }

    public actual override suspend fun currentHead(): TimelineHead = access { head() }
    public actual override suspend fun currentMainTrackFrontier(): MainTrackFrontier = access { frontier() }
    public actual override suspend fun lastErrorTurnClock(): TurnClock? = access {
        val error = latestRecord<StableError>()?.commit as? StableError
        error?.turnClock?.takeIf { error.revertClock == nonce.value }?.let(::TurnClock)
    }
    public actual override suspend fun currentTurnStop(): TurnStopSnapshot = access { TurnStopSnapshot(turn, lastStopped) }
    public actual override suspend fun findCommittedSourceEventIds(
        sourceEventIds: Set<String>,
        expectedRevertClock: RevertClock?,
    ): Set<String> = access {
        requireRevertClock(expectedRevertClock)
        committedSourceEventIds(sourceEventIds)
    }
    public actual override suspend fun hasStopErrorCommand(
        stopCommandId: String,
        expectedRevertClock: RevertClock?,
    ): Boolean = access {
        requireRevertClock(expectedRevertClock)
        hasStopError(stopCommandId)
    }
    public actual suspend fun hasPendingAsk(): Boolean = access { askUsers().any { it.isPending } }

    public actual override suspend fun beginTurn(
        expectedTurnClock: TurnClock?,
        verifyLease: (() -> Unit)?,
    ): Pair<TimelineHead, MainTrackFrontier> = access {
        if (expectedTurnClock != null && expectedTurnClock != turn) {
            throw MainTrackFrontierMismatchException(expectedTurnClock, null, frontier())
        }
        check(turn.value < Long.MAX_VALUE) { "GENERATION_EXHAUSTED: Agent storage turn clock is exhausted." }
        verifyLease?.invoke()
        lastStopped = turn
        turn = TurnClock(turn.value + 1L)
        head() to frontier()
    }

    public actual override suspend fun stopTurn(turnClock: TurnClock): Boolean = access {
        if (turn == turnClock && lastStopped != turn) {
            lastStopped = turn
            true
        } else {
            false
        }
    }

    public actual suspend fun getWorkspace(): AgentCwd = getExecutionBinding().first

    public actual suspend fun getExecutionBinding(): Pair<AgentCwd, AgentProviderConfig> =
        access { checkNotNull(execution) }

    public actual override suspend fun countCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        expectedRevertClock: RevertClock?,
    ): Int = access {
        requireRevertClock(expectedRevertClock)
        if (range.isEmpty() || types.isEmpty()) return@access 0
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        positionsIn(range).sumOf { position -> groups[position].records.count { it.commit.commitType in types } }
    }

    public actual override suspend fun getFirstCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = page(range, types, limit, expectedRevertClock, newest = false)

    public actual override suspend fun getLastCommitsIn(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = page(range, types, limit, expectedRevertClock, newest = true)

    private suspend fun page(
        range: IntRange,
        types: Set<AgentCommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
        newest: Boolean,
    ): List<IndexedAgentCommit> = access {
        requireRevertClock(expectedRevertClock)
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (limit == 0 || range.isEmpty() || types.isEmpty()) return@access emptyList()
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        val positions = positionsIn(range)
        val matchingGroups = (if (newest) positions.reversed() else positions).asSequence()
            .map { position -> groups[position].records.filter { it.commit.commitType in types } }
            .filter { it.isNotEmpty() }
            .take(limit)
            .toList()
        (if (newest) matchingGroups.asReversed() else matchingGroups).flatten()
    }

    public actual override suspend fun summarizeWorkIntervals(ranges: List<WorkIntervalRange>): List<WorkIntervalSummary> =
        access {
            ranges.map { range ->
                var firstIndex: Int? = null
                var lastIndex: Int? = null
                var lastCreatedAt: Instant? = null
                var itemCount = 0
                var messageCommitCount = 0
                for (position in positionsIn(range.toIntRange())) {
                    for (record in groups[position].records) {
                        val type = record.commit.commitType
                        if (type !in AgentCommitType.WorkSpanTypes) continue
                        if (type in AgentCommitType.WorkTypes) itemCount++
                        if (type in AgentCommitType.MessageCommitTypes) messageCommitCount++
                        if (firstIndex == null) firstIndex = record.index
                        lastIndex = record.index
                        if (lastCreatedAt == null || record.createdAt > lastCreatedAt) lastCreatedAt = record.createdAt
                    }
                }
                WorkIntervalSummary(firstIndex, lastIndex, itemCount, lastCreatedAt, messageCommitCount)
            }
        }

    private fun InMemoryTimeline.appendNotifying(
        commits: List<AgentCommit>,
        timestamp: Instant,
        turnClockForError: TurnClock? = null,
        explicitSourceEventIds: Map<Int, String> = emptyMap(),
    ): Int {
        val group = append(commits, timestamp, turnClockForError, explicitSourceEventIds)
        if (group.records.any { it.commit.commitType in PendingHistoryTypes }) {
            onUnstableChanged(group.records.effectivePendingInGroup())
        }
        return group.index
    }

    public actual override suspend fun commitInitial(
        expectedRevertClock: RevertClock,
        commits: List<AgentCommit>,
        timestamp: Instant,
    ): Unit = access {
        require(commits.none { it is StableError }) { "StableError can only be written through commitIfAt." }
        requireRevertClock(expectedRevertClock)
        check(mainIndex == -1) { "AgentStorage is already initialized." }
        appendNotifying(commits, timestamp)
    }

    public actual override suspend fun commitIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        commits: List<AgentCommit>,
        timestamp: Instant,
        replayThrough: Int?,
        expectedLeaseId: String?,
        pendingDrafts: List<PendingToolDraft>?,
        sourceEventIds: Map<Int, String>,
    ): Int = access {
        requireRevertClock(revertClock)
        if (turnClock == turn && commits.filterIsInstance<StableError>().any { error ->
                val last = latestRecord<StableError>()?.commit as? StableError
                error.stopCommandId?.let(::hasStopError) == true ||
                    (error.stopCommandId == null && last?.turnClock == turn.value && last.revertClock == nonce.value)
            }
        ) throw TurnErrorAlreadyCommittedException()
        requireFrontier(revertClock, turnClock, mainTrackIndex, replayThrough, expectedLeaseId, commits.selectsRetention)
        val effectiveCommits = if (pendingDrafts != null) {
            require(commits.none { it is UnstableSnapshot }) {
                "pendingDrafts cannot be combined with an explicit UnstableSnapshot."
            }
            commits + materializeDrafts(pendingDrafts, timestamp)
        } else {
            commits
        }
        appendNotifying(effectiveCommits, timestamp, turnClockForError = turnClock, explicitSourceEventIds = sourceEventIds)
    }

    public actual override suspend fun addPendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): Int = access {
        requireFrontier(revertClock, turnClock, mainTrackIndex = null, expectedLeaseId = expectedLeaseId)
        appendNotifying(listOf(UnstableSnapshot(latestPending() + pending)), timestamp)
    }

    public actual override suspend fun settlePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        completed: AgentCommit.CompletedTool?,
        timestamp: Instant,
        trailingCommits: List<AgentCommit>,
        expectedLeaseId: String?,
        sourceEventIds: Map<Int, String>,
        patchSettings: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        clearDecision: PendingClearDecision?,
    ): Int = access {
        require(trailingCommits.none { it is StableError }) { "StableError can only be written through commitIfAt." }
        requireFrontier(revertClock, turnClock, mainTrackIndex = null, expectedLeaseId = expectedLeaseId)
        if (clearDecision != null && !clearDecision.matches(pending)) throw PendingRecordMismatchException()
        val remaining = editPending(pending) { removeAt(it) }
        val settings = settingsPatch(patchSettings, trailingCommits)
        val prefix = listOfNotNull(UnstableSnapshot(remaining), completed, settings)
        val finish = clearDecision?.finish(remaining)
        val commits = prefix + trailingCommits + listOfNotNull(finish?.position)
        val shiftedSourceIds = buildMap {
            for ((idx, id) in sourceEventIds) put(idx + prefix.size, id)
            if (finish != null) put(if (finish.position == null) 0 else commits.lastIndex, finish.sourceEventId)
        }
        appendNotifying(commits, timestamp, explicitSourceEventIds = shiftedSourceIds)
    }

    public actual override suspend fun replacePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        oldPending: PendingRecord,
        newPending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): Int = access {
        requireFrontier(revertClock, turnClock, mainTrackIndex = null, expectedLeaseId = expectedLeaseId)
        val updated = editPending(oldPending) { set(it, newPending) }
        appendNotifying(listOf(UnstableSnapshot(updated)), timestamp)
    }

    private inline fun InMemoryTimeline.editPending(
        pending: PendingRecord,
        edit: MutableList<PendingRecord>.(Int) -> Unit,
    ): List<PendingRecord> {
        val events = latestPending()
        val position = events.indexOf(pending)
        if (position < 0) throw PendingRecordMismatchException()
        return events.toMutableList().apply { edit(position) }
    }

    public actual override suspend fun patchSettingsIfAt(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock?,
        trailingCommits: List<AgentCommit>,
        timestamp: Instant,
        expectedLeaseId: String?,
        transform: (KodexAgentSettings) -> KodexAgentSettings?,
    ): Int? = access {
        require(trailingCommits.none { it is StableError }) { "StableError can only be written through commitIfAt." }
        if (expectedTurnClock == null) requireRevertClock(expectedRevertClock)
        else requireFrontier(expectedRevertClock, expectedTurnClock, mainTrackIndex = null, expectedLeaseId = expectedLeaseId)
        val commits = listOfNotNull(settingsPatch(transform, trailingCommits)) + trailingCommits
        if (commits.isEmpty()) null else appendNotifying(commits, timestamp)
    }

    private fun InMemoryTimeline.settingsPatch(
        transform: ((KodexAgentSettings) -> KodexAgentSettings?)?,
        trailingCommits: List<AgentCommit>,
    ): KodexAgentSettings? {
        require(trailingCommits.none { it is KodexAgentSettings }) { "Settings must be changed through the patch." }
        if (transform == null) return null
        val current = checkNotNull(latestSettings()) { "No settings snapshot to patch." }
        val updated = transform(current) ?: return null
        require(updated.cwd == current.cwd && updated.runner.providerConfig == current.runner.providerConfig) {
            "Settings patch must not change the execution binding."
        }
        return updated.takeUnless { it == current }
    }

    public actual override suspend fun revertTo(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        commitIndex: Int,
        expectedLeaseId: String?,
        resume: Boolean?,
        commandId: String?,
        verifyLease: (() -> Unit)?,
    ): TimelineHead = access {
        require(commitIndex >= -1) { "Revert boundary $commitIndex must be at least -1." }
        requireFrontier(expectedRevertClock, expectedTurnClock, mainTrackIndex = null, expectedLeaseId = expectedLeaseId)
        require(commitIndex <= headIndex) { "Revert boundary $commitIndex exceeds the current history head." }
        verifyLease?.invoke()
        revertTo(commitIndex, resume, commandId)
        onUnstableChanged(latestPendingCommit())
        head()
    }

    public actual override suspend fun appendMessageCommit(
        message: String,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
        todo: List<PlanItemArg>?,
    ): IndexedAgentCommit = access {
        requireRevertClock(expectedRevertClock)
        append(listOf(StableMessageCommit(message, todo = todo?.toList())), timestamp).records.single()
    }

    public actual override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
        source: AskUserSource?,
    ): AskUserCreation = access {
        requireRevertClock(expectedRevertClock)
        val entries = askUsers()
        if (source != null) {
            entries.firstOrNull { it.source == source }?.let { return@access AskUserCreation(it, created = false) }
        }
        check(askClock < Long.MAX_VALUE) { "Agent storage AskId is exhausted." }
        val entry = AskUserEntry(AskId(askClock + 1), questions, createdAt = timestamp, deliveryMode = deliveryMode, source = source)
        append(listOf(AskUserSnapshot(entries + entry)), timestamp)
        AskUserCreation(entry, created = true)
    }

    public actual override suspend fun answerAskUser(
        askId: AskId,
        response: RequestUserInputResponse,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry = access {
        requireRevertClock(expectedRevertClock)
        val currentEpoch = RevertClock(nonce.value)
        val entries = askUsers()
        val position = entries.indexOfFirst { it.askId == askId }
        if (position < 0) throw AskUserEntryNotFound(askId)
        val entry = entries[position]
        if (entry.cancelled != null) throw AskUserAlreadyCancelled(askId)
        if (entry.answer != null) throw AskUserAlreadyAnswered(askId)
        val answered = entry.copy(answer = AskUserAnswer(response, timestamp, resolvedEpoch = currentEpoch))
        append(listOf(AskUserSnapshot(entries.toMutableList().apply { set(position, answered) })), timestamp)
        answered
    }

    public actual override suspend fun cancelAskUser(
        askId: AskId,
        reason: AskUserCancellationReason,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry? = access {
        requireRevertClock(expectedRevertClock)
        val currentEpoch = RevertClock(nonce.value)
        val entries = askUsers()
        val position = entries.indexOfFirst { it.askId == askId && it.isPending }
        if (position < 0) return@access null
        val cancelled = entries[position].copy(cancelled = AskUserCancellation(reason, timestamp, resolvedEpoch = currentEpoch))
        append(listOf(AskUserSnapshot(entries.toMutableList().apply { set(position, cancelled) })), timestamp)
        cancelled
    }

    public actual override suspend fun cancelPendingAskUsers(
        reason: AskUserCancellationReason,
        timestamp: Instant,
    ): List<AskUserEntry> = access {
        val currentEpoch = RevertClock(nonce.value)
        val cancellation = AskUserCancellation(reason, timestamp, resolvedEpoch = currentEpoch)
        val cancelled = mutableListOf<AskUserEntry>()
        val updated = askUsers().map { entry ->
            if (entry.isPending) entry.copy(cancelled = cancellation).also { cancelled.add(it) } else entry
        }
        if (cancelled.isEmpty()) return@access emptyList()
        append(listOf(AskUserSnapshot(updated)), timestamp)
        cancelled
    }

    private fun InMemoryTimeline.askUsers(): List<AskUserEntry> =
        (latestRecord<AskUserSnapshot>()?.commit as? AskUserSnapshot)?.entries.orEmpty()

    public actual companion object {
        public actual fun empty(agentId: AgentId?): InMemoryKodexAgentStorage =
            InMemoryKodexAgentStorage(InMemoryTimeline(mutableListOf()), agentId, {}, {})

        public actual fun empty(agentId: AgentId?, cwd: AgentCwd, providerConfig: AgentProviderConfig): InMemoryKodexAgentStorage =
            InMemoryKodexAgentStorage(InMemoryTimeline(mutableListOf(), cwd to providerConfig), agentId, {}, {})

        public actual fun importCommits(agentId: AgentId?, commits: List<IndexedAgentCommit>): InMemoryKodexAgentStorage {
            val groups = commits.groupBy { it.index }.entries.sortedBy { it.key }.mapTo(mutableListOf()) { (index, rows) ->
                require(index >= 0) { "Index $index must be non-negative." }
                val ordered = rows.sortedBy { it.ordinal }
                require(ordered.first().ordinal >= 0 && ordered.zipWithNext().all { (a, b) -> a.ordinal < b.ordinal }) {
                    "Index $index must have distinct non-negative ordinals."
                }
                validateStoredCommitBatch(ordered.map { it.commit })
                CommitGroup(index, ordered)
            }
            return InMemoryKodexAgentStorage(InMemoryTimeline(groups), agentId, {}, {})
        }
    }
}

@OptIn(ExperimentalUuidApi::class)
private fun initialGroup(initialSettings: KodexAgentSettings): CommitGroup {
    val windowId = Uuid.generateV7().toString()
    val settings = initialSettings.copy(
        threadId = initialSettings.threadId.ifEmpty { Uuid.generateV7().toString() },
        turnId = initialSettings.turnId.ifEmpty { Uuid.generateV7().toString() },
        windowNumber = 0,
        firstWindowId = windowId,
        previousWindowId = null,
        windowId = windowId,
    )
    return commitGroup(0, listOf(settings, LlmRequestMeta.Initialization(0L)), Clock.System.now())
}
