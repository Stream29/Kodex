@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.inmemory

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminal
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingSpawnTerminalAwait
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.selectsRetention
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.github.stream29.kodex.tool.requestuserinput.requireValidRequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.requireValidRequestUserInputResponse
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

private class CommitGroup(
    val index: Long,
    val records: List<IndexedAgentCommit>,
    val sourceEventIdsByPart: Map<Int, String> = emptyMap(),
) {
    val types = records.map { it.commit.commitType }
    val isMainTrack = types.any { it !in CommitType.NonMainTrackCommitTypes }

    // Imported groups can be sparse. Never increment a part number to form an exclusive bound.
    fun offsetAfter(part: Int): Int = records.binarySearchBy(part) { it.partIndex }
        .let { if (it < 0) -it - 1 else it + 1 }
}

private fun normalizeCommitForStorage(commit: AgentCommit): AgentCommit {
    val decoded = commit.commitType.decodePayloadJson(commit.encodePayloadJson())
    return if (commit is KodexAgentSettings && decoded is KodexAgentSettings) {
        decoded.copy(name = commit.name.sanitizePostgresText())
    } else {
        decoded
    }
}

private fun commitGroup(
    index: Long,
    commits: List<AgentCommit>,
    timestamp: Instant,
    sourceEventIdsByPart: Map<Int, String> = emptyMap(),
): CommitGroup = CommitGroup(
    index,
    commits.mapIndexed { partIndex, commit ->
        IndexedAgentCommit(index, normalizeCommitForStorage(commit), timestamp, partIndex)
    },
    sourceEventIdsByPart,
)

private fun Instant.isValidTerminalBindingInstant(): Boolean =
    this != Instant.DISTANT_PAST && this != Instant.DISTANT_FUTURE

private fun validateTerminalPendingReplacement(
    oldPending: PendingRecord,
    newPending: PendingRecord,
    commitTimestamp: Instant,
) {
    when {
        oldPending is PendingSpawnTerminal && newPending is PendingSpawnTerminal -> {
            require(
                newPending.callId == oldPending.callId &&
                    newPending.itemId == oldPending.itemId &&
                    newPending.arguments == oldPending.arguments,
            ) {
                "PendingSpawnTerminal replacement must preserve call identity and arguments."
            }
            val oldRef = oldPending.terminalId
            val oldStartedAt = oldPending.startedAt
            val newRef = newPending.terminalId
            val newStartedAt = newPending.startedAt
            if (oldRef != null) {
                check(oldStartedAt != null && oldStartedAt.isValidTerminalBindingInstant()) {
                    "Persisted bound PendingSpawnTerminal missing valid startedAt for call=${oldPending.callId} terminal=${oldRef.value}."
                }
                require(
                    newRef == oldRef &&
                        newPending.dispatchTicket == oldPending.dispatchTicket &&
                        newStartedAt == oldStartedAt,
                ) {
                    "Already-bound PendingSpawnTerminal must not change terminalId, dispatchTicket, or startedAt."
                }
            } else if (newRef != null) {
                require(newStartedAt != null && newStartedAt.isValidTerminalBindingInstant()) {
                    "PendingSpawnTerminal binding requires a finite startedAt."
                }
                require(newStartedAt == commitTimestamp) {
                    "PendingSpawnTerminal binding startedAt ($newStartedAt) must match commit timestamp ($commitTimestamp)."
                }
            }
        }
        oldPending is PendingSpawnTerminal && newPending is PendingSpawnTerminalAwait -> {
            val oldRef = requireNotNull(oldPending.terminalId) {
                "PendingSpawnTerminal must be bound before transitioning to PendingSpawnTerminalAwait."
            }
            val oldStartedAt = oldPending.startedAt
            check(oldStartedAt != null && oldStartedAt.isValidTerminalBindingInstant()) {
                "Persisted bound PendingSpawnTerminal missing valid startedAt for call=${oldPending.callId} terminal=${oldRef.value}."
            }
            require(
                newPending.callId == oldPending.callId &&
                    newPending.itemId == oldPending.itemId &&
                    newPending.arguments == oldPending.arguments &&
                    newPending.terminalId == oldRef,
            ) {
                "PendingSpawnTerminalAwait must preserve bound call identity, arguments, and terminalId."
            }
            require(newPending.startedAt == oldStartedAt) {
                "PendingSpawnTerminalAwait startedAt (${newPending.startedAt}) must preserve persisted binding startedAt ($oldStartedAt)."
            }
        }
        oldPending is PendingSpawnTerminalAwait && newPending is PendingSpawnTerminalAwait -> {
            check(oldPending.startedAt.isValidTerminalBindingInstant()) {
                "Persisted PendingSpawnTerminalAwait has invalid startedAt for call=${oldPending.callId} terminal=${oldPending.terminalId.value}."
            }
            require(
                newPending.callId == oldPending.callId &&
                    newPending.itemId == oldPending.itemId &&
                    newPending.arguments == oldPending.arguments &&
                    newPending.terminalId == oldPending.terminalId,
            ) {
                "PendingSpawnTerminalAwait replacement must preserve call identity, arguments, and terminalId."
            }
            require(newPending.startedAt == oldPending.startedAt) {
                "PendingSpawnTerminalAwait replacement must preserve persisted startedAt (${oldPending.startedAt})."
            }
        }
        oldPending is PendingSpawnTerminal -> {
            throw IllegalArgumentException(
                "PendingSpawnTerminal can only be bound or transitioned to PendingSpawnTerminalAwait.",
            )
        }
        oldPending is PendingSpawnTerminalAwait -> {
            throw IllegalArgumentException(
                "PendingSpawnTerminalAwait cannot be replaced with ${newPending::class.simpleName}.",
            )
        }
        newPending is PendingSpawnTerminal -> {
            val newStartedAt = newPending.startedAt
            if (newStartedAt != null) {
                require(newStartedAt.isValidTerminalBindingInstant()) {
                    "PendingSpawnTerminal requires a finite startedAt."
                }
            }
        }
        newPending is PendingSpawnTerminalAwait -> {
            require(newPending.startedAt.isValidTerminalBindingInstant()) {
                "PendingSpawnTerminalAwait requires a finite startedAt."
            }
        }
    }
}

private fun validateTerminalPendingSnapshotTransition(
    previous: () -> List<PendingRecord>,
    next: List<PendingRecord>,
    commitTimestamp: Instant,
) {
    if (next.none { it is PendingSpawnTerminal || it is PendingSpawnTerminalAwait }) return
    val priorTerminals = previous().mapNotNull { record ->
        when (record) {
            is PendingSpawnTerminal -> (record.callId to record.itemId) to record
            is PendingSpawnTerminalAwait -> (record.callId to record.itemId) to record
            else -> null
        }
    }.groupBy({ it.first }, { it.second })
    for (item in next) {
        when (item) {
            is PendingSpawnTerminal -> {
                val prior = priorTerminals[item.callId to item.itemId]?.singleOrNull()
                if (prior != null) {
                    validateTerminalPendingReplacement(prior, item, commitTimestamp)
                } else {
                    val itemStartedAt = item.startedAt
                    if (itemStartedAt != null) {
                        require(itemStartedAt.isValidTerminalBindingInstant()) {
                            "PendingSpawnTerminal requires a finite startedAt."
                        }
                    }
                }
            }
            is PendingSpawnTerminalAwait -> {
                val prior = priorTerminals[item.callId to item.itemId]?.singleOrNull()
                if (prior != null) {
                    validateTerminalPendingReplacement(prior, item, commitTimestamp)
                } else {
                    require(item.startedAt.isValidTerminalBindingInstant()) {
                        "PendingSpawnTerminalAwait requires a finite startedAt."
                    }
                }
            }
            else -> Unit
        }
    }
}

/** All reads and writes of this timeline are serialized by [mutex]. */
private class InMemoryTimeline(
    val owner: AgentId?,
    val groups: MutableList<CommitGroup>,
    initialExecution: Pair<AgentCwd, RecordedLlmConfig>? = null,
) {
    val mutex = Mutex()
    val revertClock = MutableStateFlow(0L)
    val tail = MutableStateFlow(groups.lastOrNull()?.index ?: 0L)
    var turn = TurnClock(0L)
    var turnStatus: TurnStatus = TurnStatus.Parked
    var cancellingHandoffPending: Boolean = false
    var askClock: Long = groups.asSequence()
        .flatMap { it.records.asSequence() }
        .mapNotNull { it.commit as? AskUserSnapshot }
        .flatMap { it.entries.asSequence() }
        .maxOfOrNull { it.askId.value } ?: 0L
    var mainIndex: MainTrackCommitIndex = lastMainIndex()
    var execution = latestSettings()?.let { it.cwd to it.runner.providerConfig } ?: initialExecution
    // Narrow manual compaction receipts: survive revertTo, never copied on fork, deleted with timeline.
    val manualCompactionReceipts = mutableMapOf<Pair<AgentId, String>, ManualCompactionReceipt>()
    // Private per-agent K slot; never serialized in history and never copied on fork.
    val acpCursor = InMemoryAcpSessionCursor()

    val headIndex: Long get() = groups.lastOrNull()?.index ?: 0L
    fun headPosition(): HistoryPosition? = groups.lastOrNull()?.records?.lastOrNull()?.position
    fun lastStoppedClock(): TurnClock =
        if (turnStatus == TurnStatus.Open) TurnClock((turn.value - 1L).coerceAtLeast(0L)) else turn
    fun head(): TimelineHead = TimelineHead(RevertClock(revertClock.value), headIndex)
    fun frontier(): MainTrackFrontier = MainTrackFrontier(RevertClock(revertClock.value), turn, mainIndex)
    fun turnHandoffStatus(): TurnHandoffStatus = TurnHandoffStatus(
        revertClock = RevertClock(revertClock.value),
        turnClock = turn,
        turnOpen = turnStatus != TurnStatus.Parked,
        cancellingHandoffPending = cancellingHandoffPending,
    )
    fun pendingBoundary(): PendingBoundary {
        val commit = latestPendingCommit()
        val items = (commit?.commit as? Snapshot.PendingTools)?.items.orEmpty()
        return PendingBoundary(commit?.position, items)
    }
    fun currentBoundary(): ExecutionBoundary = ExecutionBoundary(
        frontier = frontier(),
        head = headPosition(),
        status = turnStatus,
        pending = pendingBoundary(),
    )

    fun groupAtExactIndex(commitIndex: Long): CommitGroup? {
        val pos = positionAtOrAfter(commitIndex)
        return if (pos in groups.indices && groups[pos].index == commitIndex) groups[pos] else null
    }

    private fun endExclusiveFor(throughIndex: Long): Int =
        if (throughIndex <= 0L) 0 else if (throughIndex == Long.MAX_VALUE) groups.size else positionAtOrAfter(throughIndex + 1L)

    fun headPositionAt(throughIndex: Long): HistoryPosition? {
        val end = endExclusiveFor(throughIndex)
        return if (end <= 0) null else groups[end - 1].records.lastOrNull()?.position
    }

    fun mainTrackIndexAt(throughIndex: Long): MainTrackCommitIndex {
        val end = endExclusiveFor(throughIndex)
        for (i in end - 1 downTo 0) {
            if (groups[i].isMainTrack) return groups[i].index
        }
        return 0L
    }

    fun pendingBoundaryAt(throughIndex: Long): PendingBoundary {
        val end = endExclusiveFor(throughIndex)
        for (i in end - 1 downTo 0) {
            val record = groups[i].records.lastOrNull { it.commit is Snapshot.PendingTools }
            if (record != null) {
                return PendingBoundary(record.position, (record.commit as Snapshot.PendingTools).items)
            }
        }
        return PendingBoundary(null, emptyList())
    }

    fun committedSourceEventIds(candidates: Set<String>): Set<String> {
        if (candidates.isEmpty()) return emptySet()
        val found = HashSet<String>()
        for (group in groups) {
            for (sourceId in group.sourceEventIdsByPart.values) {
                if (sourceId in candidates) found += sourceId
            }
        }
        return found
    }

    fun committedSourceEventIdsBefore(throughIndex: Long, candidates: Set<String>): Set<String> {
        if (throughIndex <= 0L || candidates.isEmpty()) return emptySet()
        val end = endExclusiveFor(throughIndex)
        val found = HashSet<String>()
        for (i in 0 until end) {
            for (sourceId in groups[i].sourceEventIdsByPart.values) {
                if (sourceId in candidates) found += sourceId
            }
        }
        return found
    }

    fun findCommitIndexBySourceEventId(sourceEventId: String): Long? {
        for (group in groups) {
            if (group.sourceEventIdsByPart.values.any { it == sourceEventId }) {
                return group.index
            }
        }
        return null
    }

    fun findSourceRow(sourceEventId: String, throughIndex: Long = headIndex): IndexedAgentCommit? {
        for (group in groups.asReversed()) {
            if (group.index > throughIndex) continue
            val part = group.sourceEventIdsByPart.entries.firstOrNull { it.value == sourceEventId }?.key ?: continue
            return group.records.single { it.partIndex == part }
        }
        return null
    }

    fun findSourceRowAtOrBefore(sourceEventId: String, through: HistoryPosition): IndexedAgentCommit? {
        for (group in groups.asReversed()) {
            if (group.index > through.commitIndex) continue
            val part = group.sourceEventIdsByPart.entries.firstOrNull { (partIndex, value) ->
                value == sourceEventId && HistoryPosition(group.index, partIndex) <= through
            }?.key ?: continue
            return group.records.single { it.partIndex == part }
        }
        return null
    }

    fun materializeDrafts(drafts: List<PendingToolDraft>, now: Instant): Snapshot.PendingTools =
        Snapshot.PendingTools(
            drafts.map { draft ->
                when (draft) {
                    is PendingToolDraft.Ready -> draft.record
                    is PendingToolDraft.Await -> draft.intent.anchor(now)
                }
            },
        )

    fun requireRevertClock(expected: RevertClock?) {
        val actual = RevertClock(revertClock.value)
        if (expected != null && expected != actual) throw RevertClockMismatchException(expected, actual)
    }

    fun requireBoundary(expected: ExecutionBoundary, requireOpen: Boolean = false) {
        requireRevertClock(expected.frontier.revertClock)
        val actual = currentBoundary()
        val expectsOpen = requireOpen || expected.status == TurnStatus.Open
        val stopped = expectsOpen &&
            actual.frontier.turnClock == expected.frontier.turnClock &&
            expected.frontier.turnClock.value > 0L &&
            actual.status != TurnStatus.Open
        if (actual.frontier.turnClock != expected.frontier.turnClock ||
            actual.status != expected.status ||
            (requireOpen && actual.status != TurnStatus.Open) ||
            actual.frontier.mainTrackIndex != expected.frontier.mainTrackIndex
        ) {
            throw MainTrackFrontierMismatchException(
                expected.frontier.turnClock,
                expected.frontier.mainTrackIndex,
                actual.frontier,
                stopped = stopped,
            )
        }
        if (actual.head != expected.head || actual.pending != expected.pending) {
            throw MainTrackFrontierMismatchException(
                expected.frontier.turnClock,
                expected.frontier.mainTrackIndex,
                actual.frontier,
                expectedReplayThrough = (expected.head?.commitIndex ?: 0L).takeIf { actual.head != expected.head },
                actualHeadIndex = (actual.head?.commitIndex ?: 0L).takeIf { actual.head != expected.head },
            )
        }
    }

    fun requireFrontier(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        replayThrough: Long? = null,
        expectedLeaseId: String? = null,
        selectsRetention: Boolean = false,
        expectedPending: List<PendingRecord>? = null,
    ) {
        if (replayThrough != null) {
            val expectedMain = requireNotNull(mainTrackIndex) {
                "replayThrough requires a non-null mainTrackIndex."
            }
            require(replayThrough >= expectedMain) {
                "replayThrough ($replayThrough) must be >= mainTrackIndex ($expectedMain)."
            }
        }
        if (expectedPending != null) {
            requireNotNull(mainTrackIndex) {
                "expectedPending requires a non-null mainTrackIndex."
            }
            requireNotNull(replayThrough) {
                "expectedPending requires a non-null replayThrough."
            }
        }
        requireRevertClock(revertClock)
        val stopped = expectedLeaseId != null && turnClock == turn && turnClock.value > 0L && turnStatus != TurnStatus.Open
        if (turnClock != turn || (mainTrackIndex != null && mainTrackIndex != mainIndex) || stopped) {
            throw MainTrackFrontierMismatchException(turnClock, mainTrackIndex, frontier(), stopped = stopped)
        }
        if (expectedPending != null) {
            val expectedHead = requireNotNull(replayThrough) {
                "expectedPending requires a non-null replayThrough."
            }
            if (headIndex != expectedHead || latestPending() != expectedPending) {
                throw MainTrackFrontierMismatchException(
                    turnClock,
                    mainTrackIndex,
                    frontier(),
                    expectedReplayThrough = expectedHead.takeIf { headIndex != expectedHead },
                    actualHeadIndex = headIndex.takeIf { headIndex != expectedHead },
                )
            }
        }
        if (replayThrough != null && headIndex > replayThrough && selectsRetention) {
            val progressDrift = positionsIn((replayThrough + 1)..headIndex).any { position ->
                groups[position].records.any { it.commit is CompactionRetainedItem && it.commit.commitType == CommitType.IndexEventNoSteer }
            }
            if (progressDrift) {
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

    fun askUsersAt(throughIndex: Long): List<AskUserEntry> {
        val end = endExclusiveFor(throughIndex)
        for (i in end - 1 downTo 0) {
            val snapshot = groups[i].records.asReversed().firstNotNullOfOrNull { it.commit as? AskUserSnapshot }
            if (snapshot != null) return snapshot.entries
        }
        return emptyList()
    }

    fun askUsersAt(through: HistoryPosition): List<AskUserEntry> {
        val end = endExclusiveFor(through.commitIndex)
        for (i in end - 1 downTo 0) {
            val snapshot = groups[i].records.asReversed().firstNotNullOfOrNull { record ->
                if (record.position <= through) record.commit as? AskUserSnapshot else null
            }
            if (snapshot != null) return snapshot.entries
        }
        return emptyList()
    }

    fun readAcpQuestionsLocked(
        expected: ExecutionBoundary,
        cursor: AcpSessionCursor,
    ): AcpQuestionObligations {
        val head = expected.head ?: return AcpQuestionObligations(null, emptySet(), emptySet())
        return resolveAcpQuestionObligations(
            owner = owner,
            expected = expected,
            cursor = cursor,
            askEntries = askUsersAt(head),
            hasSourceThroughHead = { key, bound -> findSourceRowAtOrBefore(key, bound) != null },
        )
    }

    fun sealOpenTurnLocked(
        turnClock: TurnClock,
        target: TurnStatus,
        timestamp: Instant = Clock.System.now(),
    ): Boolean {
        require(target != TurnStatus.Open) { "sealOpenTurnLocked target must not be Open." }
        if (turnClock.value <= 0L || turn != turnClock || turnStatus != TurnStatus.Open) return false
        if (acpCursor.current == null) {
            val filtered = withdrawAllPendingAcpNativeAsks(askUsersAt(Long.MAX_VALUE))
            if (filtered != null) {
                append(listOf(AskUserSnapshot(filtered)), timestamp)
            }
        }
        turnStatus = target
        acpCursor.onTurnSealed()
        return true
    }

    fun latestSettings(): KodexAgentSettings? = latestRecord<KodexAgentSettings>()?.commit as? KodexAgentSettings

    fun latestPendingCommit(): IndexedAgentCommit? = latestRecord<Snapshot.PendingTools>()

    fun latestPending(): List<PendingRecord> =
        (latestPendingCommit()?.commit as? Snapshot.PendingTools)?.items.orEmpty()

    fun latestStateRecord(): IndexedAgentCommit? =
        groups.asReversed().firstNotNullOfOrNull { group ->
            group.records
                .filterNot { it.commit is CompactionPoint }
                .executionPositionInGroup { it.commit.commitType }
        }

    fun findMatchingFailureReceiptLocked(
        currentRevertClock: RevertClock,
        turnClock: TurnClock,
    ): IndexedAgentCommit? {
        if (turnClock.value <= 0L) return null
        val receiptId = turnFailureReceiptSourceEventId(currentRevertClock, turnClock)
        val row = findSourceRow(receiptId) ?: return null
        return row.takeIf { it.commit is Completed.Failure }
    }

    fun findProvenSuccessWonCommitIndexLocked(
        currentRevertClock: RevertClock,
        successLowerBoundFor: (RevertClock) -> MainTrackCommitIndex?,
    ): MainTrackCommitIndex? {
        val lowerBound = successLowerBoundFor(currentRevertClock) ?: return null
        require(lowerBound >= 0L) {
            "successLowerBound must be non-negative, got $lowerBound."
        }
        if (latestPending().isNotEmpty()) return null
        val stateRecord = latestStateRecord() ?: return null
        val isCompletedSuccess = when (stateRecord.commit.commitType) {
            CommitType.CompletedSuccess,
            CommitType.AssistantMessageFinal,
            CommitType.CompactionPoint,
            -> true
            else -> false
        }
        if (!isCompletedSuccess) return null
        return stateRecord.commitIndex.takeIf { it > lowerBound }
    }

    private fun syncExecution(settings: KodexAgentSettings?) {
        if (settings != null) execution = settings.cwd to settings.runner.providerConfig
    }

    private fun lastMainIndex(): MainTrackCommitIndex = groups.lastOrNull { it.isMainTrack }?.index ?: 0L

    private fun positionAtOrAfter(index: Long): Int =
        groups.binarySearchBy(index) { it.index }.let { if (it < 0) -it - 1 else it }

    fun positionsIn(range: LongRange): IntRange {
        val endExclusive = if (range.last == Long.MAX_VALUE) groups.size else positionAtOrAfter(range.last + 1)
        return positionAtOrAfter(range.first) until endExclusive
    }

    fun parts(
        through: Long,
        types: Set<CommitType>,
        after: HistoryPosition?,
        throughPart: Int,
        limit: Int,
        newest: Boolean,
    ): List<IndexedAgentCommit> {
        require(throughPart >= 0 && limit >= 0)
        if (through == 0L || types.isEmpty() || limit == 0) return emptyList()
        if (after != null && after >= HistoryPosition(through, throughPart)) return emptyList()
        val positions = positionsIn((after?.commitIndex ?: 1L)..through)
        val result = mutableListOf<IndexedAgentCommit>()
        for (i in if (newest) positions.reversed() else positions) {
            val group = groups[i]
            val start = if (after != null && group.index == after.commitIndex) group.offsetAfter(after.partIndex) else 0
            val end = if (group.index == through) group.offsetAfter(throughPart) else group.records.size
            val offsets = start until end
            for (offset in if (newest) offsets.reversed() else offsets) {
                if (group.types[offset] !in types) continue
                result.add(group.records[offset])
                if (result.size == limit) break
            }
            if (result.size == limit) break
        }
        if (newest) result.reverse()
        return result
    }

    private fun terminalSource(eventId: String): String = if (owner == null) eventId else "event:$eventId:$owner"

    private fun inferTerminalSource(commit: AgentCommit): InferredSourceCandidate? =
        inferTerminalExitSource(commit) { ref -> terminalSource(DynamicEventId.Exited(ref).encode()) }

    private fun resolveSourceEventIds(
        commits: List<AgentCommit>,
        explicitSourceEventIds: Map<Int, String>,
    ): Map<Int, String> {
        val candidates = collectBatchSourceEventIdCandidates(commits, explicitSourceEventIds, ::inferTerminalSource)
        if (candidates.isEmpty()) return emptyMap()
        return resolveBatchSourceEventIds(
            commits = commits,
            explicitSourceEventIds = explicitSourceEventIds,
            committedSourceEventIds = committedSourceEventIds(candidates),
            inferSource = ::inferTerminalSource,
        )
    }

    fun resolveSourceEventIdsBefore(
        throughIndex: Long,
        commits: List<AgentCommit>,
        explicitSourceEventIds: Map<Int, String>,
    ): Map<Int, String> {
        val candidates = collectBatchSourceEventIdCandidates(commits, explicitSourceEventIds, ::inferTerminalSource)
        if (candidates.isEmpty()) return emptyMap()
        return resolveBatchSourceEventIds(
            commits = commits,
            explicitSourceEventIds = explicitSourceEventIds,
            committedSourceEventIds = committedSourceEventIdsBefore(throughIndex, candidates),
            inferSource = ::inferTerminalSource,
        )
    }

    fun append(
        commits: List<AgentCommit>,
        timestamp: Instant,
        explicitSourceEventIds: Map<Int, String> = emptyMap(),
    ): CommitGroup {
        check(headIndex < Long.MAX_VALUE) { "Agent storage index is exhausted." }
        val persisted = validateCommitBatch(commits, ::latestPending)
        return appendValidated(persisted, timestamp, explicitSourceEventIds)
    }

    fun appendValidated(
        persisted: List<AgentCommit>,
        timestamp: Instant,
        explicitSourceEventIds: Map<Int, String> = emptyMap(),
    ): CommitGroup {
        check(headIndex < Long.MAX_VALUE) { "Agent storage index is exhausted." }
        persisted.filterIsInstance<Snapshot.PendingTools>().singleOrNull()?.let { pendingSnapshot ->
            validateTerminalPendingSnapshotTransition(
                previous = ::latestPending,
                next = pendingSnapshot.items,
                commitTimestamp = timestamp,
            )
        }
        val resolvedSourceIds = resolveSourceEventIds(commits = persisted, explicitSourceEventIds = explicitSourceEventIds)
        val group = commitGroup(headIndex + 1, persisted, timestamp, resolvedSourceIds)
        groups.add(group)
        if (group.isMainTrack) mainIndex = group.index
        syncExecution(persisted.filterIsInstance<KodexAgentSettings>().singleOrNull())
        persisted.filterIsInstance<AskUserSnapshot>().singleOrNull()?.let { snapshot ->
            askClock = maxOf(askClock, snapshot.entries.maxOfOrNull { it.askId.value } ?: 0L)
        }
        tail.value = group.index
        return group
    }

    fun revertTo(
        commitIndex: Long,
        resume: Boolean,
        commandId: String?,
        timestamp: Instant = Clock.System.now(),
        verifyLease: ((Long) -> Unit)? = null,
    ) {
        require(commitIndex >= 1L) { "Revert boundary $commitIndex must be >= 1." }
        val end = if (commitIndex == Long.MAX_VALUE) groups.size else positionAtOrAfter(commitIndex + 1)
        val retained = groups.subList(0, end).asReversed()
        verifyLease?.invoke(retained.firstOrNull()?.index ?: 0L)
        check(revertClock.value < Long.MAX_VALUE) { "Agent storage revert clock is exhausted." }
        val hasInitialSettings = groups.firstOrNull { it.index == 1L }?.records?.any { it.commit is KodexAgentSettings } == true
        val retainedPending = retained.firstNotNullOfOrNull { group ->
            group.records.lastOrNull { it.commit is Snapshot.PendingTools }?.commit as? Snapshot.PendingTools
        }?.items.orEmpty()
        val retainedState = retained.firstNotNullOfOrNull { group ->
            group.records
                .filterNot { it.commit is CompactionPoint }
                .executionPositionInGroup { it.commit.commitType }
                ?.commit
        }
        val decision = revertExecutionDecision(
            resume, retainedState?.commitType,
            retainedSettings = hasInitialSettings,
            hasReplayableHistory = resume && retained.any { group -> group.records.any { it.commit.commitType in CommitType.StateHistoryCommitTypes && !it.commit.commitType.isLifecycleDecision } },
            hasPending = retainedPending.isNotEmpty(),
        )
        val nextRevertClock = RevertClock(revertClock.value + 1)
        val retainedSettings = if (hasInitialSettings) {
            retained.firstNotNullOfOrNull { group ->
                group.records.lastOrNull { it.commit is KodexAgentSettings }?.commit as? KodexAgentSettings
            }
        } else {
            null
        }
        val hasRetainedPrivateContent = retained.any { group ->
            group.index in 1L..commitIndex &&
                group.records.any { it.commit.commitType in RevertPrivateContentCommitTypes }
        }
        val minInvalidThrough = HistoryPosition(commitIndex, Int.MAX_VALUE)
        val nextPrivateInvalidThrough = retainedSettings?.let {
            if (hasRetainedPrivateContent && (it.privateInvalidThrough == null || it.privateInvalidThrough!! < minInvalidThrough)) {
                minInvalidThrough
            } else {
                it.privateInvalidThrough
            }
        }
        val nextPausedThrough = retainedSettings?.pausedThrough?.takeIf { it <= commitIndex }
        val updatedSettings = retainedSettings?.takeIf {
            nextPrivateInvalidThrough != it.privateInvalidThrough || nextPausedThrough != it.pausedThrough
        }?.copy(
            privateInvalidThrough = nextPrivateInvalidThrough,
            pausedThrough = nextPausedThrough,
        )
        val retainedAsks = retained.firstNotNullOfOrNull { group ->
            group.records.asReversed().firstNotNullOfOrNull { it.commit as? AskUserSnapshot }?.entries
        }.orEmpty()
        val keptAsks = filterRetainedAsksOnRevert(retainedAsks) ?: retainedAsks
        val cursor = retained.firstNotNullOfOrNull { group ->
            group.records.lastOrNull { it.commit is Continuation || it.commit is CompactionPoint }?.commit
        }
        val commits = buildList<AgentCommit> {
            if (keptAsks !== retainedAsks) add(AskUserSnapshot(keptAsks))
            if (cursor is Continuation && cursor !is Continuation.Invalid) {
                add(Continuation.Invalid("revert"))
            }
            if (retainedPending.isNotEmpty()) {
                val evidence = RevertedPendingEvidence(groups.subList(end, groups.size).asSequence()
                    .flatMap { it.records.asSequence() }.map { it.commit }.filter { it.commitType in RevertedPendingEvidence.types })
                add(Snapshot.PendingTools(emptyList()))
                retainedPending.mapNotNullTo(this) { evidence.settle(it) }
            }
            updatedSettings?.let(::add)
            decision?.let(::add)
            if (isEmpty() && commandId != null) add(IndexEvent.NoSteer.ProgressNote("History reverted.", systemNotice = true))
        }
        val ids = if (commits.isEmpty()) emptyMap() else revertedControlSourceIds(commits, commandId, decision)
        if (commits.isNotEmpty()) {
            check((retained.firstOrNull()?.index ?: 0L) < Long.MAX_VALUE) { "Agent storage index is exhausted." }
            validateCommitBatch(commits) { retainedPending }
            if (ids.isNotEmpty()) {
                val seen = HashSet<String>(ids.size)
                for (sourceEventId in ids.values) {
                    if (!seen.add(sourceEventId)) {
                        throw DuplicateSourceEventException(sourceEventId)
                    }
                }
                for (group in groups.subList(0, end)) {
                    if (group.index !in 1L..commitIndex) continue
                    for (sourceEventId in group.sourceEventIdsByPart.values) {
                        if (sourceEventId in seen) {
                            throw DuplicateSourceEventException(sourceEventId)
                        }
                    }
                }
            }
        }
        groups.subList(end, groups.size).clear()
        acpCursor.clearAll()
        mainIndex = lastMainIndex()
        syncExecution(latestSettings())
        if (commits.isNotEmpty()) {
            append(commits, timestamp, explicitSourceEventIds = ids)
        } else tail.value = headIndex
        revertClock.value = nextRevertClock.value
    }
}

/** Process-local mutable storage for tests and transient agent sessions. */
public actual class InMemoryKodexAgentStorage private constructor(
    private val timeline: InMemoryTimeline,
    public actual override val agentId: AgentId?,
    private val requireAccess: () -> Unit,
    private val onUnstableChanged: (IndexedAgentCommit?) -> Unit,
) : MutableKodexAgentStorage {
    public actual val revertClockFlow: StateFlow<Long> = timeline.revertClock.asStateFlow()
    public actual val latestIndexFlow: StateFlow<Long> = timeline.tail.asStateFlow()

    public actual constructor(initialSettings: KodexAgentSettings, agentId: AgentId?) : this(
        InMemoryTimeline(agentId, mutableListOf(initialGroup(initialSettings))),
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
    public actual override suspend fun currentTurnStop(): TurnStopSnapshot = access { TurnStopSnapshot(turn, lastStoppedClock()) }
    public actual override suspend fun currentTurnHandoffStatus(): TurnHandoffStatus = access { turnHandoffStatus() }
    public actual override suspend fun executionBoundary(): ExecutionBoundary = access { currentBoundary() }
    public actual override suspend fun readAcpCursor(expected: ExecutionBoundary): AcpSessionCursor? = access {
        requireBoundary(expected)
        acpCursor.current
    }
    public actual override suspend fun readAcpQuestions(
        expected: ExecutionBoundary,
        cursor: AcpSessionCursor,
    ): AcpQuestionObligations = access {
        requireBoundary(expected)
        readAcpQuestionsLocked(expected, cursor)
    }
    public actual override suspend fun takeAcpCursorIfAt(
        expected: ExecutionBoundary,
        cursor: AcpSessionCursor,
        expectedLeaseId: String,
        preReclaim: ManualCompactionPreReclaimSource?,
    ): Unit {
        require(expected.status == TurnStatus.Open) { "takeAcpCursorIfAt requires an Open ExecutionBoundary." }
        require(expectedLeaseId.isNotBlank()) { "expectedLeaseId must not be blank." }
        access {
            requireBoundary(expected, requireOpen = true)
            val obligations = readAcpQuestionsLocked(expected, cursor)
            acpCursor.requireTakeable(cursor, expected, frontier(), obligations)
            if (preReclaim != null) {
                val orderedPreReclaimIds = manualCompactionPreReclaimSourceIds(preReclaim.commandId).values
                val committedPreReclaim = committedSourceEventIds(orderedPreReclaimIds.toSet())
                val existingConflict = preReclaim.sourceEventId.takeIf { it in committedPreReclaim }
                    ?: orderedPreReclaimIds.firstOrNull { it in committedPreReclaim }
                if (existingConflict != null) throw DuplicateSourceEventException(existingConflict)
                val preCommits = listOf(Continuation.Invalid(CompactionDetachInvalidationReason))
                val preSources = manualCompactionPreReclaimSourceMap(preCommits, preReclaim)
                append(preCommits, Clock.System.now(), explicitSourceEventIds = preSources)
            }
            acpCursor.clearOnTake()
        }
    }
    public actual override suspend fun commitExecutionIfAt(write: ExecutionWrite): Long {
        require(write.pendingDrafts == null || write.commits.none { it is Snapshot.PendingTools }) {
            "pendingDrafts cannot be combined with an explicit Snapshot.PendingTools."
        }
        return access {
            requireBoundary(write.expected, requireOpen = true)
            val acpChange = write.acp
            if (acpChange != null) {
                acpCursor.requireMatches(acpChange.expected, write.expected, frontier())
            }
            val timestamp = Clock.System.now()
            val effectiveCommits = write.pendingDrafts?.let { drafts ->
                write.commits + materializeDrafts(drafts, timestamp)
            } ?: write.commits
            val withAskEffects = if (acpChange != null && acpChange.questions != AcpNativeAskBatchEffect.None) {
                applyAcpNativeAskBatchEffect(effectiveCommits, acpChange.questions, askUsers())
            } else {
                effectiveCommits
            }
            val persisted = validateCommitBatch(withAskEffects, ::latestPending)
            check(headIndex < Long.MAX_VALUE) { "Agent storage index is exhausted." }
            if (acpChange != null) {
                acpCursor.validateReplacement(acpChange.replacement, HistoryPosition(headIndex + 1L, persisted.lastIndex))
            }
            val group = appendValidatedNotifying(persisted, timestamp, explicitSourceEventIds = write.sourceEventIds)
            if (acpChange != null) {
                acpCursor.applyChange(acpChange)
            }
            group.index
        }
    }
    public actual override suspend fun reconcileExecution(write: ExecutionWrite): ExecutionWriteResult {
        require(write.pendingDrafts == null || write.commits.none { it is Snapshot.PendingTools }) {
            "pendingDrafts cannot be combined with an explicit Snapshot.PendingTools."
        }
        return access {
            val expected = write.expected
            val actual = currentBoundary()
            if (actual.frontier.revertClock != expected.frontier.revertClock) {
                return@access ExecutionWriteResult.Unknown
            }
            if (actual.head == expected.head) {
                return@access if (actual.frontier.mainTrackIndex == expected.frontier.mainTrackIndex &&
                    actual.pending == expected.pending
                ) {
                    ExecutionWriteResult.NotWritten
                } else {
                    ExecutionWriteResult.Unknown
                }
            }
            if (actual.frontier.turnClock != expected.frontier.turnClock) {
                return@access ExecutionWriteResult.Unknown
            }
            val expectedHeadIndex = expected.head?.commitIndex ?: 0L
            if (headIndex <= expectedHeadIndex) {
                return@access ExecutionWriteResult.Unknown
            }
            if (headPositionAt(expectedHeadIndex) != expected.head ||
                mainTrackIndexAt(expectedHeadIndex) != expected.frontier.mainTrackIndex ||
                pendingBoundaryAt(expectedHeadIndex) != expected.pending
            ) {
                return@access ExecutionWriteResult.Unknown
            }
            val candidateIndex = expectedHeadIndex + 1L
            val candidateGroup = groupAtExactIndex(candidateIndex)
                ?: return@access ExecutionWriteResult.Unknown
            val candidateTimestamp = candidateGroup.records.first().createdAt
            val baseCommits = write.pendingDrafts?.let { drafts ->
                write.commits + materializeDrafts(drafts, candidateTimestamp)
            } ?: write.commits
            val acpChange = write.acp
            val withAskEffects = if (acpChange != null && acpChange.questions != AcpNativeAskBatchEffect.None) {
                applyAcpNativeAskBatchEffect(baseCommits, acpChange.questions, askUsersAt(expectedHeadIndex))
            } else {
                baseCommits
            }
            val expectedPersisted = try {
                validateCommitBatch(withAskEffects) { expected.pending.items }
            } catch (_: IllegalArgumentException) {
                null
            }
            val expectedSources = expectedPersisted?.let {
                try {
                    resolveSourceEventIdsBefore(expectedHeadIndex, it, write.sourceEventIds)
                } catch (_: DuplicateSourceEventException) {
                    null
                }
            }
            val groupMatches = expectedPersisted != null &&
                expectedSources != null &&
                candidateGroup.records.size == expectedPersisted.size &&
                candidateGroup.sourceEventIdsByPart == expectedSources &&
                expectedPersisted.indices.all { partIndex ->
                    val record = candidateGroup.records[partIndex]
                    record.partIndex == partIndex &&
                        record.commit == normalizeCommitForStorage(expectedPersisted[partIndex])
                }
            if (groupMatches) {
                if (acpChange == null) {
                    return@access ExecutionWriteResult.Written(candidateIndex)
                }
                val candidateHead = candidateGroup.records.last().position
                if (actual.head == candidateHead || actual.frontier.mainTrackIndex == mainTrackIndexAt(candidateIndex)) {
                    return@access if (acpCursor.current == acpChange.replacement) {
                        ExecutionWriteResult.Written(candidateIndex)
                    } else {
                        ExecutionWriteResult.Unknown
                    }
                }
                return@access if (write.sourceEventIds.isNotEmpty()) {
                    ExecutionWriteResult.Written(candidateIndex)
                } else {
                    ExecutionWriteResult.Unknown
                }
            }
            if (write.sourceEventIds.isNotEmpty() &&
                committedSourceEventIds(write.sourceEventIds.values.toSet()).isNotEmpty()
            ) {
                return@access ExecutionWriteResult.Unknown
            }
            ExecutionWriteResult.NotWritten
        }
    }
    public actual override suspend fun sealTurnIfAt(
        expected: ExecutionBoundary,
        target: TurnStatus,
    ): Boolean {
        require(target != TurnStatus.Open) { "sealTurnIfAt target must be Parked or Interrupted." }
        return access {
            if (currentBoundary() != expected || cancellingHandoffPending) return@access false
            when (expected.status) {
                TurnStatus.Open -> sealOpenTurnLocked(expected.frontier.turnClock, target)
                TurnStatus.Interrupted -> if (target == TurnStatus.Parked) {
                    turnStatus = TurnStatus.Parked
                    acpCursor.onTurnSealed()
                    true
                } else {
                    false
                }
                TurnStatus.Parked -> false
            }
        }
    }
    public actual override suspend fun findSourceRow(sourceEventId: String, through: TimelineHead): IndexedAgentCommit? = access {
        requireRevertClock(through.revertClock)
        findSourceRow(sourceEventId, through.headIndex)
    }
    public actual override suspend fun findCommittedSourceEventIds(
        sourceEventIds: Set<String>,
        expectedRevertClock: RevertClock?,
    ): Set<String> = access {
        requireRevertClock(expectedRevertClock)
        committedSourceEventIds(sourceEventIds)
    }
    public actual override suspend fun getManualCompactionReceipt(
        agentId: AgentId,
        commandId: String,
    ): ManualCompactionReceipt? {
        if (this.agentId != null) {
            require(agentId == this.agentId) {
                "Requested receipt agentId (${agentId.value}) does not match storage agentId (${this.agentId.value})."
            }
        }
        require(commandId.isNotBlank() && '\u0000' !in commandId) {
            "commandId must be non-blank without NUL."
        }
        return access { manualCompactionReceipts[agentId to commandId] }
    }
    public actual suspend fun hasPendingAsk(): Boolean = access { askUsers().any { it.isPending } }

    public actual override suspend fun beginTurn(
        expectedTurnClock: TurnClock?,
        verifyLease: (() -> Unit)?,
    ): Pair<TimelineHead, MainTrackFrontier> = access {
        if (expectedTurnClock != null && expectedTurnClock != turn) {
            throw MainTrackFrontierMismatchException(expectedTurnClock, null, frontier())
        }
        check(!cancellingHandoffPending) {
            "Cancelling handoff is still pending for turn ${turn.value}."
        }
        check(turn.value < Long.MAX_VALUE) { "GENERATION_EXHAUSTED: Agent storage turn clock is exhausted." }
        verifyLease?.invoke()
        if (turnStatus == TurnStatus.Open) {
            sealOpenTurnLocked(turn, TurnStatus.Parked)
        }
        turn = TurnClock(turn.value + 1L)
        turnStatus = TurnStatus.Open
        head() to frontier()
    }

    public actual override suspend fun stopTurn(turnClock: TurnClock): Boolean = access {
        sealOpenTurnLocked(turnClock, TurnStatus.Parked)
    }

    public actual suspend fun preSealTurnStop(
        turnClock: TurnClock,
        isCancelling: Boolean,
        successLowerBoundFor: (RevertClock) -> MainTrackCommitIndex?,
    ): TurnHandoffStatus = access {
        if (turnClock.value <= 0L || turn != turnClock) {
            return@access turnHandoffStatus()
        }
        val lockedRevertClock = RevertClock(revertClock.value)
        val hasReceipt = findMatchingFailureReceiptLocked(lockedRevertClock, turnClock) != null
        val hasSuccessWon = if (isCancelling && !hasReceipt && !cancellingHandoffPending) {
            findProvenSuccessWonCommitIndexLocked(lockedRevertClock, successLowerBoundFor) != null
        } else {
            false
        }
        if (turnStatus == TurnStatus.Open) {
            sealOpenTurnLocked(turnClock, TurnStatus.Parked)
        } else if (turnStatus == TurnStatus.Interrupted) {
            turnStatus = TurnStatus.Parked
            acpCursor.onTurnSealed()
        }
        if (!cancellingHandoffPending && isCancelling && !hasReceipt && !hasSuccessWon) {
            cancellingHandoffPending = true
        }
        turnHandoffStatus()
    }

    public actual suspend fun getWorkspace(): AgentCwd = getExecutionBinding().first

    public actual suspend fun getExecutionBinding(): Pair<AgentCwd, RecordedLlmConfig> =
        access { checkNotNull(execution) }

    public actual override suspend fun countCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        expectedRevertClock: RevertClock?,
    ): Int = access {
        requireRevertClock(expectedRevertClock)
        if (range.isEmpty() || types.isEmpty()) return@access 0
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        positionsIn(range).sumOf { position -> groups[position].records.count { it.commit.commitType in types } }
    }

    public actual override suspend fun getFirstCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = page(range, types, limit, expectedRevertClock, newest = false)

    public actual override suspend fun getLastCommitsIn(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> = page(range, types, limit, expectedRevertClock, newest = true)

    public actual override suspend fun readCommitParts(
        through: TimelineHead,
        types: Set<CommitType>,
        afterExclusive: HistoryPosition?,
        throughPartIndex: Int,
        limit: Int,
        direction: CommitGroupPageDirection,
    ): List<IndexedAgentCommit> = access {
        requireRevertClock(through.revertClock)
        parts(through.headIndex, types, afterExclusive, throughPartIndex, limit, direction == CommitGroupPageDirection.Last)
    }

    public actual override suspend fun readCommitGroupPage(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        direction: CommitGroupPageDirection,
        expectedRevertClock: RevertClock?,
    ): CommitGroupPage {
        require(limit >= 0) { "Limit $limit must be non-negative." }
        return access {
            requireRevertClock(expectedRevertClock)
            if (range.isEmpty() || types.isEmpty()) return@access CommitGroupPage(emptyList(), hasMore = false)
            require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
            val positions = positionsIn(range)
            val orderedPositions = when (direction) {
                CommitGroupPageDirection.First -> positions
                CommitGroupPageDirection.Last -> positions.reversed()
            }
            val visible = mutableListOf<List<IndexedAgentCommit>>()
            var hasMore = false
            for (position in orderedPositions) {
                val records = groups[position].records
                if (visible.size < limit) {
                    val matching = records.filter { it.commit.commitType in types }
                    if (matching.isNotEmpty()) {
                        visible += matching
                    }
                } else if (records.any { it.commit.commitType in types }) {
                    hasMore = true
                    break
                }
            }
            if (direction == CommitGroupPageDirection.Last) {
                visible.reverse()
            }
            CommitGroupPage(visible, hasMore)
        }
    }

    public actual override suspend fun getFirstHistoryCommitsIn(
        range: LongRange,
        scope: HistoryProjectionScope,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> =
        pageByPredicate(range, limit, expectedRevertClock, newest = false) { scope.matches(it.commit) }

    public actual override suspend fun getLastHistoryCommitsIn(
        range: LongRange,
        scope: HistoryProjectionScope,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> =
        pageByPredicate(range, limit, expectedRevertClock, newest = true) { scope.matches(it.commit) }

    public actual override suspend fun getFirstHistoryCommitsIn(
        span: PositionSpan,
        scope: HistoryProjectionScope,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> =
        pageBySpanPredicate(span, limit, expectedRevertClock, newest = false) { scope.matches(it.commit) }

    public actual override suspend fun getLastHistoryCommitsIn(
        span: PositionSpan,
        scope: HistoryProjectionScope,
        limit: Int,
        expectedRevertClock: RevertClock?,
    ): List<IndexedAgentCommit> =
        pageBySpanPredicate(span, limit, expectedRevertClock, newest = true) { scope.matches(it.commit) }

    public actual override suspend fun summarizeWorkIntervals(
        ranges: List<PositionSpan>,
        expectedRevertClock: RevertClock?,
    ): List<WorkIntervalSummary> {
        if (ranges.isEmpty()) {
            if (expectedRevertClock != null) access { requireRevertClock(expectedRevertClock) }
            return emptyList()
        }
        return access {
            requireRevertClock(expectedRevertClock)
            ranges.map { range ->
                var firstPosition: HistoryPosition? = null
                var lastPosition: HistoryPosition? = null
                var itemCount = 0
                var progressNoteCount = 0
                var lastCreatedAt: Instant? = null
                for (position in positionsIn(range.firstInclusive.commitIndex..range.lastInclusive.commitIndex)) {
                    for (record in groups[position].records) {
                        if (record.position !in range) continue
                        val isWork = HistoryProjectionScope.WorkItems.matches(record.commit)
                        val isNote = HistoryProjectionScope.ProgressNotes.matches(record.commit)
                        if (!isWork && !isNote) continue
                        if (firstPosition == null) firstPosition = record.position
                        lastPosition = record.position
                        if (isWork) itemCount++
                        if (isNote) progressNoteCount++
                        val current = lastCreatedAt
                        if (current == null || record.createdAt > current) lastCreatedAt = record.createdAt
                    }
                }
                if (itemCount == 0 && progressNoteCount == 0) {
                    WorkIntervalSummary()
                } else {
                    WorkIntervalSummary(
                        firstPosition = firstPosition,
                        lastPosition = lastPosition,
                        itemCount = itemCount,
                        lastCreatedAt = lastCreatedAt,
                        progressNoteCount = progressNoteCount,
                    )
                }
            }
        }
    }

    private suspend fun page(
        range: LongRange,
        types: Set<CommitType>,
        limit: Int,
        expectedRevertClock: RevertClock?,
        newest: Boolean,
    ): List<IndexedAgentCommit> {
        if (types.isEmpty()) {
            return access {
                requireRevertClock(expectedRevertClock)
                require(limit >= 0) { "Limit $limit must be non-negative." }
                emptyList()
            }
        }
        return pageByPredicate(range, limit, expectedRevertClock, newest) { it.commit.commitType in types }
    }

    private suspend fun pageByPredicate(
        range: LongRange,
        limit: Int,
        expectedRevertClock: RevertClock?,
        newest: Boolean,
        predicate: (IndexedAgentCommit) -> Boolean,
    ): List<IndexedAgentCommit> = access {
        requireRevertClock(expectedRevertClock)
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (limit == 0 || range.isEmpty()) return@access emptyList()
        require(range.first >= 0) { "Index lower bound ${range.first} must be non-negative." }
        val positions = positionsIn(range)
        val matchingGroups = (if (newest) positions.reversed() else positions).asSequence()
            .map { position -> groups[position].records.filter(predicate) }
            .filter { it.isNotEmpty() }
            .take(limit)
            .toList()
        (if (newest) matchingGroups.asReversed() else matchingGroups).flatten()
    }

    private suspend fun pageBySpanPredicate(
        span: PositionSpan,
        limit: Int,
        expectedRevertClock: RevertClock?,
        newest: Boolean,
        predicate: (IndexedAgentCommit) -> Boolean,
    ): List<IndexedAgentCommit> = access {
        requireRevertClock(expectedRevertClock)
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (limit == 0) return@access emptyList()
        val positions = positionsIn(span.firstInclusive.commitIndex..span.lastInclusive.commitIndex)
        val matchingGroups = (if (newest) positions.reversed() else positions).asSequence()
            .map { position -> groups[position].records.filter { it.position in span && predicate(it) } }
            .filter { it.isNotEmpty() }
            .take(limit)
            .toList()
        (if (newest) matchingGroups.asReversed() else matchingGroups).flatten()
    }

    private fun InMemoryTimeline.appendGroupNotifying(
        commits: List<AgentCommit>,
        timestamp: Instant,
        explicitSourceEventIds: Map<Int, String> = emptyMap(),
    ): CommitGroup {
        val group = append(commits, timestamp, explicitSourceEventIds)
        group.records.lastOrNull { it.commit is Snapshot.PendingTools }?.let(onUnstableChanged)
        return group
    }

    private fun InMemoryTimeline.appendValidatedNotifying(
        persisted: List<AgentCommit>,
        timestamp: Instant,
        explicitSourceEventIds: Map<Int, String> = emptyMap(),
    ): CommitGroup {
        val group = appendValidated(persisted, timestamp, explicitSourceEventIds)
        group.records.lastOrNull { it.commit is Snapshot.PendingTools }?.let(onUnstableChanged)
        return group
    }

    private fun InMemoryTimeline.appendNotifying(
        commits: List<AgentCommit>,
        timestamp: Instant,
        explicitSourceEventIds: Map<Int, String> = emptyMap(),
    ): Long = appendGroupNotifying(commits, timestamp, explicitSourceEventIds).index

    public actual override suspend fun commitInitial(
        expectedRevertClock: RevertClock,
        commits: List<AgentCommit>,
        timestamp: Instant,
    ): Unit = access {
        requireRevertClock(expectedRevertClock)
        check(mainIndex == 0L) { "AgentStorage is already initialized." }
        appendNotifying(commits, timestamp)
    }

    public actual override suspend fun commitIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        commits: List<AgentCommit>,
        timestamp: Instant,
        replayThrough: Long?,
        expectedLeaseId: String?,
        pendingDrafts: List<PendingToolDraft>?,
        sourceEventIds: Map<Int, String>,
        expectedPending: List<PendingRecord>?,
    ): Long = access {
        requireRevertClock(revertClock)
        requireFrontier(
            revertClock,
            turnClock,
            mainTrackIndex,
            replayThrough,
            expectedLeaseId,
            commits.selectsRetention,
            expectedPending,
        )
        val effectiveCommits = if (pendingDrafts != null) {
            require(commits.none { it is Snapshot.PendingTools }) {
                "pendingDrafts cannot be combined with an explicit Snapshot.PendingTools."
            }
            commits + materializeDrafts(pendingDrafts, timestamp)
        } else {
            commits
        }
        val legacyAcp = resolveLegacyAcpBatchEffects(acpCursor.current, effectiveCommits, askUsers())
        val index = appendNotifying(legacyAcp.commits, timestamp, explicitSourceEventIds = sourceEventIds)
        if (legacyAcp.clearCursor) acpCursor.clearAll()
        index
    }

    public actual override suspend fun commitManualCompactionIfAt(
        commandId: String,
        targetRevertClock: Long?,
        resumeIntent: ResumeIntent,
        outcome: ManualCompactionWriteOutcome,
        executionFollowup: ManualCompactionFollowup,
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex?,
        commits: List<AgentCommit>,
        timestamp: Instant,
        replayThrough: Long?,
        expectedLeaseId: String?,
        sourceEventIds: Map<Int, String>,
        pendingFence: ManualCompactionPendingFence?,
        acp: AcpCursorChange?,
    ): ManualCompactionCommitResult {
        val owner = requireNotNull(agentId) {
            "Manual compaction receipt requires a non-null agentId."
        }
        require(commandId.isNotBlank() && '\u0000' !in commandId) {
            "commandId must be non-blank without NUL."
        }
        require(targetRevertClock == null || targetRevertClock >= 0L) {
            "targetRevertClock must be null or non-negative: $targetRevertClock"
        }
        when (outcome) {
            ManualCompactionWriteOutcome.Compacted -> {
                require(commits.any { it is CompactionPoint }) {
                    "Compacted manual compaction commit must include a CompactionPoint."
                }
            }
            is ManualCompactionWriteOutcome.Unchanged -> {
                require(commits.none { it is CompactionPoint }) {
                    "Unchanged manual compaction commit must not include a CompactionPoint."
                }
                if (commits.isEmpty()) {
                    require(sourceEventIds.isEmpty()) {
                        "Receipt-only manual compaction commit must not carry sourceEventIds."
                    }
                }
            }
        }
        when (pendingFence) {
            is ManualCompactionPendingFence.CompareOnly -> require(commits.none { it is Snapshot.PendingTools }) {
                "CompareOnly pending fence forbids writing Snapshot.PendingTools."
            }
            is ManualCompactionPendingFence.Settle -> require(commits.any { it is Snapshot.PendingTools }) {
                "Settle pending fence requires Snapshot.PendingTools in commits."
            }
            null -> Unit
        }
        return access {
            val existing = manualCompactionReceipts[owner to commandId]
            if (existing != null) {
                if (existing.resumeIntent != resumeIntent) {
                    throw ManualCompactionReceiptConflictException(owner, commandId, existing.resumeIntent, resumeIntent)
                }
                return@access ManualCompactionCommitResult(receipt = existing, commitIndex = null, replayed = true)
            }
            requireFrontier(
                revertClock = revertClock,
                turnClock = turnClock,
                mainTrackIndex = mainTrackIndex,
                replayThrough = replayThrough,
                expectedLeaseId = expectedLeaseId,
                selectsRetention = commits.selectsRetention,
                expectedPending = pendingFence?.expected,
            )
            val effectiveCommits = if (acp != null && acp.questions != AcpNativeAskBatchEffect.None) {
                applyAcpNativeAskBatchEffect(commits, acp.questions, askUsers())
            } else {
                commits
            }
            if (acp != null) {
                acpCursor.requireMatches(acp.expected, currentBoundary(), frontier())
            }
            if (effectiveCommits.isEmpty()) {
                if (acp != null) {
                    val curHead = currentBoundary().head
                    acp.replacement?.let {
                        require(curHead != null && it.through <= curHead) { "ACP cursor replacement exceeds current head." }
                    }
                    acpCursor.applyChange(acp)
                }
                val unchanged = outcome as ManualCompactionWriteOutcome.Unchanged
                val receipt = ManualCompactionReceipt(
                    agentId = owner,
                    commandId = commandId,
                    targetRevertClock = targetRevertClock,
                    executedRevertClock = this.revertClock.value,
                    resumeIntent = resumeIntent,
                    outcome = ManualCompactionOutcome.Unchanged(unchanged.reason),
                    executionFollowup = executionFollowup,
                    createdAt = timestamp,
                )
                manualCompactionReceipts[owner to commandId] = receipt
                return@access ManualCompactionCommitResult(receipt = receipt, commitIndex = null, replayed = false)
            }
            val index = if (acp != null) {
                val idx = appendNotifying(effectiveCommits, timestamp, explicitSourceEventIds = sourceEventIds)
                val maxHead = HistoryPosition(idx, effectiveCommits.lastIndex)
                acp.replacement?.let {
                    require(it.through <= maxHead) { "ACP cursor replacement exceeds written head." }
                }
                acpCursor.applyChange(acp)
                idx
            } else {
                val legacyAcp = resolveLegacyAcpBatchEffects(acpCursor.current, effectiveCommits, askUsers())
                val idx = appendNotifying(legacyAcp.commits, timestamp, explicitSourceEventIds = sourceEventIds)
                if (legacyAcp.clearCursor) acpCursor.clearAll()
                idx
            }
            val receiptOutcome = when (outcome) {
                ManualCompactionWriteOutcome.Compacted -> ManualCompactionOutcome.Compacted(index)
                is ManualCompactionWriteOutcome.Unchanged -> ManualCompactionOutcome.Unchanged(outcome.reason)
            }
            val receipt = ManualCompactionReceipt(
                agentId = owner,
                commandId = commandId,
                targetRevertClock = targetRevertClock,
                executedRevertClock = this.revertClock.value,
                resumeIntent = resumeIntent,
                outcome = receiptOutcome,
                executionFollowup = executionFollowup,
                createdAt = timestamp,
            )
            manualCompactionReceipts[owner to commandId] = receipt
            ManualCompactionCommitResult(receipt = receipt, commitIndex = index, replayed = false)
        }
    }

    public actual override suspend fun commitFailureBatchIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        mainTrackIndex: MainTrackCommitIndex,
        batch: FailureBatchInput,
        timestamp: Instant,
        expectedLeaseId: String?,
        verifyLease: (() -> Unit)?,
    ): FailureBatchReceipt = access {
        requireFrontier(revertClock, turnClock, mainTrackIndex = null, expectedLeaseId = expectedLeaseId)
        verifyLease?.invoke()
        val matchesCanonicalReceipt = turnClock.value > 0L &&
            batch.primarySourceEventId == turnFailureReceiptSourceEventId(revertClock, turnClock)
        val committed = committedSourceEventIds(batch.sourceEventIds.values.toSet())
        when (val plan = prepareFailureBatch(batch, committed)) {
            is FailureBatchPlan.AlreadyCommitted -> {
                if (mainTrackIndex > mainIndex) {
                    throw MainTrackFrontierMismatchException(turnClock, mainTrackIndex, frontier())
                }
                val existing = findSourceRow(plan.primarySourceEventId)
                if (existing == null || existing.commit !is Completed.Failure) {
                    throw DuplicateSourceEventException(plan.primarySourceEventId)
                }
                if (matchesCanonicalReceipt) {
                    cancellingHandoffPending = false
                }
                FailureBatchReceipt.AlreadyCommitted(
                    commitIndex = existing.commitIndex,
                    ackableSourceEventIds = plan.ackableSourceEventIds,
                    cancellingHandoffCleared = matchesCanonicalReceipt && !cancellingHandoffPending,
                )
            }
            is FailureBatchPlan.Write -> {
                if (mainTrackIndex != mainIndex) {
                    throw MainTrackFrontierMismatchException(turnClock, mainTrackIndex, frontier())
                }
                val legacyAcp = resolveLegacyAcpBatchEffects(acpCursor.current, plan.commits, askUsers())
                val group = append(
                    commits = legacyAcp.commits,
                    timestamp = timestamp,
                    explicitSourceEventIds = plan.sourceEventIds,
                )
                if (legacyAcp.clearCursor) acpCursor.clearAll()
                if (matchesCanonicalReceipt) {
                    cancellingHandoffPending = false
                }
                group.records.lastOrNull { it.commit is Snapshot.PendingTools }?.let(onUnstableChanged)
                FailureBatchReceipt.Written(
                    commitIndex = group.index,
                    commits = group.records.map { it.commit },
                    ackableSourceEventIds = plan.ackableSourceEventIds,
                    cancellingHandoffCleared = matchesCanonicalReceipt && !cancellingHandoffPending,
                )
            }
        }
    }

    public actual override suspend fun settleCancellingHandoffByEvidence(
        turnClock: TurnClock,
        verifyLease: () -> Unit,
        successLowerBoundFor: (RevertClock) -> MainTrackCommitIndex?,
    ): CancellingHandoffSettlementReceipt.NonWrite {
        require(turnClock.value > 0L) {
            "Cancelling handoff settlement requires a positive turnClock, got ${turnClock.value}."
        }
        return access {
            val lockedRevertClock = RevertClock(revertClock.value)
            val lockedTurnClock = turn
            if (lockedTurnClock != turnClock) {
                return@access CancellingHandoffSettlementReceipt.Unconfirmed(
                    actualRevertClock = lockedRevertClock,
                    actualTurnClock = lockedTurnClock,
                    cancellingHandoffPending = cancellingHandoffPending,
                )
            }
            verifyLease()
            val failureReceiptRow = findMatchingFailureReceiptLocked(lockedRevertClock, turnClock)
            if (failureReceiptRow != null) {
                cancellingHandoffPending = false
                return@access CancellingHandoffSettlementReceipt.AlreadySettled(
                    revertClock = lockedRevertClock,
                    turnClock = turnClock,
                    commitIndex = failureReceiptRow.commitIndex,
                )
            }
            val successCommitIndex = findProvenSuccessWonCommitIndexLocked(lockedRevertClock, successLowerBoundFor)
            if (successCommitIndex != null) {
                cancellingHandoffPending = false
                return@access CancellingHandoffSettlementReceipt.SuccessWon(
                    revertClock = lockedRevertClock,
                    turnClock = turnClock,
                    successCommitIndex = successCommitIndex,
                )
            }
            CancellingHandoffSettlementReceipt.Unconfirmed(
                actualRevertClock = lockedRevertClock,
                actualTurnClock = lockedTurnClock,
                cancellingHandoffPending = cancellingHandoffPending,
            )
        }
    }

    public actual override suspend fun addPendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        pending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): Long = access {
        requireFrontier(revertClock, turnClock, mainTrackIndex = null, expectedLeaseId = expectedLeaseId)
        appendNotifying(listOf(Snapshot.PendingTools(latestPending() + pending)), timestamp)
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
    ): Long = access {
        requireFrontier(revertClock, turnClock, mainTrackIndex = null, expectedLeaseId = expectedLeaseId)
        val remaining = editPending(pending) { removeAt(it) }
        val settings = settingsPatch(patchSettings, trailingCommits)
        val prefix = listOfNotNull(Snapshot.PendingTools(remaining), completed, settings)
        val commits = prefix + trailingCommits
        val shiftedSourceIds = sourceEventIds.mapKeys { it.key + prefix.size }
        appendNotifying(commits, timestamp, explicitSourceEventIds = shiftedSourceIds)
    }

    public actual override suspend fun replacePendingIfAt(
        revertClock: RevertClock,
        turnClock: TurnClock,
        oldPending: PendingRecord,
        newPending: PendingRecord,
        timestamp: Instant,
        expectedLeaseId: String?,
    ): Long = access {
        requireFrontier(revertClock, turnClock, mainTrackIndex = null, expectedLeaseId = expectedLeaseId)
        val updated = editPending(oldPending) { position ->
            validateTerminalPendingReplacement(this[position], newPending, timestamp)
            set(position, newPending)
        }
        appendNotifying(listOf(Snapshot.PendingTools(updated)), timestamp)
    }

    public actual override suspend fun settleParkedAwaitStopIfAt(
        expectedRevertClock: RevertClock,
        pendingSnapshotIndex: Long,
        expectedTurnClock: TurnClock,
        deferredProgressNotes: List<DeferredProgressNote>,
        verifyLease: (() -> Unit)?,
    ): Long? {
        if (pendingSnapshotIndex <= 0L) return null
        return access {
            if (turnStatus != TurnStatus.Parked || cancellingHandoffPending) return@access null
            try {
                requireFrontier(expectedRevertClock, expectedTurnClock, mainTrackIndex = null, expectedLeaseId = null)
            } catch (_: RevertClockMismatchException) {
                return@access null
            } catch (_: MainTrackFrontierMismatchException) {
                return@access null
            }
            if (askUsers().any(AskUserEntry::isPending)) return@access null
            val pendingCommit = latestPendingCommit() ?: return@access null
            val items = (pendingCommit.commit as? Snapshot.PendingTools)?.items.orEmpty()
            val latestState = latestStateRecord()
            val stoppableIndex = stoppableParkedAwaitSnapshotIndex(
                pendingSnapshotIndex = pendingCommit.commitIndex,
                pendingItems = items,
                stateCommitIndex = latestState?.commitIndex,
                stateIsExecutionCompletion = latestState?.commit?.isExecutionCompletion() == true,
                hasPendingAsk = false,
            )
            if (stoppableIndex != pendingSnapshotIndex) return@access null
            val committedNoteIds = if (deferredProgressNotes.isEmpty()) {
                emptySet()
            } else {
                committedSourceEventIds(deferredProgressNotes.mapTo(mutableSetOf()) { it.sourceEventId })
            }
            val batch = buildParkedAwaitStopBatch(items.map { it as PendingAwaitRecord }, deferredProgressNotes, committedNoteIds)
            verifyLease?.invoke()
            appendNotifying(batch.commits, Clock.System.now(), explicitSourceEventIds = batch.explicitSourceEventIds)
        }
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
        expectedTurnClock: TurnClock,
        trailingCommits: List<AgentCommit>,
        timestamp: Instant,
        expectedLeaseId: String?,
        transform: (KodexAgentSettings) -> KodexAgentSettings?,
    ): Long? = access {
        requireFrontier(expectedRevertClock, expectedTurnClock, mainTrackIndex = null, expectedLeaseId = expectedLeaseId)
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
        commitIndex: Long,
        expectedLeaseId: String?,
        resume: Boolean,
        commandId: String?,
        verifyLease: ((Long) -> Unit)?,
    ): TimelineHead = access {
        require(commitIndex >= 1L) { "Revert boundary $commitIndex must be >= 1." }
        requireFrontier(expectedRevertClock, expectedTurnClock, mainTrackIndex = null, expectedLeaseId = expectedLeaseId)
        if (commitIndex > headIndex) {
            throw InvalidHistoryBoundaryException(commitIndex, head())
        }
        revertTo(commitIndex, resume, commandId, verifyLease = verifyLease)
        onUnstableChanged(latestPendingCommit())
        head()
    }

    public actual override suspend fun appendProgressNoteIfAt(
        expectedRevertClock: RevertClock,
        expectedTurnClock: TurnClock,
        message: String,
        sourceEventId: String,
        timestamp: Instant,
        verifyLease: (() -> Unit)?,
    ): Long {
        require(sourceEventId.isNotBlank()) { "ProgressNote sourceEventId must not be blank." }
        return access {
            requireFrontier(expectedRevertClock, expectedTurnClock, mainTrackIndex = null, expectedLeaseId = null)
            verifyLease?.invoke()
            findCommitIndexBySourceEventId(sourceEventId)?.let { return@access it }
            append(
                commits = listOf(IndexEvent.NoSteer.ProgressNote(message)),
                timestamp = timestamp,
                explicitSourceEventIds = mapOf(0 to sourceEventId),
            ).index
        }
    }

    private fun InMemoryTimeline.requireOpenAcpDispatchFence(fence: AcpNativeAskDispatchFence) {
        requireFrontier(
            fence.revertClock,
            fence.turnClock,
            mainTrackIndex = null,
            expectedLeaseId = null,
        )
        if (turnStatus != TurnStatus.Open) {
            throw MainTrackFrontierMismatchException(
                fence.turnClock,
                expectedMainTrackIndex = null,
                actual = frontier(),
                stopped = turn.value > 0L && turnStatus != TurnStatus.Open,
            )
        }
    }

    private fun InMemoryTimeline.insertAskUserLocked(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        source: AskUserSource?,
    ): AskUserCreation {
        val currentRevertClock = RevertClock(revertClock.value)
        val entries = askUsers()
        if (source != null) {
            entries.firstOrNull { it.source == source }?.let {
                return AskUserCreation(it, created = false, revertClock = currentRevertClock)
            }
        }
        requireValidRequestUserInputArgs(questions)
        check(askClock < Long.MAX_VALUE) { "Agent storage AskId is exhausted." }
        val entry = AskUserEntry(AskId(askClock + 1), questions, createdAt = timestamp, deliveryMode = deliveryMode, source = source)
        append(listOf(AskUserSnapshot(entries + entry)), timestamp)
        return AskUserCreation(entry, created = true, revertClock = currentRevertClock)
    }

    public actual override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
        source: AskUserSource?,
    ): AskUserCreation = access {
        requireRevertClock(expectedRevertClock)
        require(source !is AskUserSource.AcpNative) {
            "ACP native ask creation requires an AcpNativeAskDispatchFence."
        }
        insertAskUserLocked(questions, timestamp, deliveryMode, source)
    }

    public actual override suspend fun createAskUser(
        questions: RequestUserInputArgs,
        timestamp: Instant,
        deliveryMode: AskUserDeliveryMode,
        expectedRevertClock: RevertClock?,
        source: AskUserSource.AcpNative,
        acpDispatchFence: AcpNativeAskDispatchFence,
    ): AskUserCreation {
        require(source.externalSessionId == acpDispatchFence.externalSessionId) {
            "ACP native ask source externalSessionId '${source.externalSessionId}' does not match dispatch fence '${acpDispatchFence.externalSessionId}'."
        }
        require(deliveryMode == AskUserDeliveryMode.SteerTurn) {
            "ACP native ask requires SteerTurn delivery mode."
        }
        return access {
            requireRevertClock(expectedRevertClock)
            requireOpenAcpDispatchFence(acpDispatchFence)
            acpCursor.requireCanCreateNativeAsk(acpDispatchFence)
            insertAskUserLocked(questions, timestamp, deliveryMode, source).also {
                acpCursor.bindActiveAskFence(acpDispatchFence)
            }
        }
    }

    public actual override suspend fun withdrawPendingAcpNativeAsksIfOwned(
        fence: AcpNativeAskDispatchFence,
        timestamp: Instant,
    ): Boolean = access {
        requireOpenAcpDispatchFence(fence)
        if (!acpCursor.canWithdrawNativeAsks(fence)) {
            return@access false
        }
        val latestEntries = askUsers()
        val filtered = filterPendingAcpNativeAsks(latestEntries, fence.externalSessionId)
        if (filtered == null) {
            acpCursor.clearActiveAskFenceIfMatches(fence)
            return@access false
        }
        append(listOf(AskUserSnapshot(filtered)), timestamp)
        acpCursor.clearActiveAskFenceIfMatches(fence)
        true
    }

    public actual override suspend fun answerAskUser(
        askId: AskId,
        response: RequestUserInputResponse,
        timestamp: Instant,
        expectedRevertClock: RevertClock?,
    ): AskUserEntry = access {
        requireRevertClock(expectedRevertClock)
        val currentRevertClock = RevertClock(revertClock.value)
        val entries = askUsers()
        val position = entries.indexOfFirst { it.askId == askId }
        if (position < 0) throw AskUserUnavailable(askId)
        val entry = entries[position]
        if (entry.answer != null) throw AskUserAlreadyAnswered(askId)
        requireValidRequestUserInputResponse(entry.questions, response)
        val answered = entry.copy(answer = AskUserAnswer(response, timestamp, resolvedRevertClock = currentRevertClock))
        append(listOf(AskUserSnapshot(entries.toMutableList().apply { set(position, answered) })), timestamp)
        answered
    }

    public actual override suspend fun removePendingAskUser(
        askId: AskId, expectedRevertClock: RevertClock, timestamp: Instant,
    ): Boolean = access {
        requireRevertClock(expectedRevertClock)
        val entries = askUsers()
        val position = entries.indexOfFirst { it.askId == askId }
        if (position < 0) return@access false
        val entry = entries[position]
        if (!entry.isPending || entry.deliveryMode != AskUserDeliveryMode.SynchronousCli) return@access false
        append(listOf(AskUserSnapshot(entries.toMutableList().apply { removeAt(position) })), timestamp)
        true
    }

    private fun InMemoryTimeline.askUsers(): List<AskUserEntry> =
        (latestRecord<AskUserSnapshot>()?.commit as? AskUserSnapshot)?.entries.orEmpty()

    public actual companion object {
        public actual fun empty(agentId: AgentId?): InMemoryKodexAgentStorage =
            InMemoryKodexAgentStorage(InMemoryTimeline(agentId, mutableListOf()), agentId, {}, {})

        public actual fun empty(agentId: AgentId?, cwd: AgentCwd, providerConfig: LlmConfig): InMemoryKodexAgentStorage =
            InMemoryKodexAgentStorage(InMemoryTimeline(agentId, mutableListOf(), cwd to Recorded.Current(providerConfig)), agentId, {}, {})

        public actual fun importCommits(agentId: AgentId?, commits: List<IndexedAgentCommit>): InMemoryKodexAgentStorage {
            val groups = commits.groupBy { it.commitIndex }.entries.sortedBy { it.key }.mapTo(mutableListOf()) { (index, rows) ->
                require(index >= 0) { "Index $index must be non-negative." }
                val ordered = rows.sortedBy { it.partIndex }
                require(ordered.first().partIndex >= 0 && ordered.zipWithNext().all { (a, b) -> a.partIndex < b.partIndex }) {
                    "Index $index must have distinct non-negative partIndexs."
                }
                validateStoredCommitBatch(ordered.map { it.commit })
                CommitGroup(index, ordered)
            }
            return InMemoryKodexAgentStorage(InMemoryTimeline(agentId, groups), agentId, {}, {})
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
    return commitGroup(1, listOf(settings), Clock.System.now())
}
