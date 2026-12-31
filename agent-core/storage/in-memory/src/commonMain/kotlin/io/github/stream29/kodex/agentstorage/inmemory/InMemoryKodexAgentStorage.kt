@file:Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")

package io.github.stream29.kodex.agentstorage.inmemory

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.eventbus.contract.DynamicEventId
import io.github.stream29.kodex.eventbus.contract.encode
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAwaitRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingRecord
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingToolDraft
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.IndexedContinuation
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
    val groupParts: List<CommitGroupPart> = records.map { CommitGroupPart(it.partIndex, it.commit.commitType) }
    val isMainTrack = types.any { it !in CommitType.NonMainTrackCommitTypes }

    // Imported groups can be sparse. Never increment a part number to form an exclusive bound.
    fun offsetAfter(part: Int): Int = records.binarySearchBy(part) { it.partIndex }
        .let { if (it < 0) -it - 1 else it + 1 }
}

private fun commitGroup(
    index: Long,
    commits: List<AgentCommit>,
    timestamp: Instant,
    sourceEventIdsByPart: Map<Int, String> = emptyMap(),
): CommitGroup = CommitGroup(
    index,
    commits.mapIndexed { partIndex, commit ->
        val decoded = commit.commitType.decodePayloadJson(commit.encodePayloadJson())
        val stored = if (commit is KodexAgentSettings && decoded is KodexAgentSettings) {
            decoded.copy(name = commit.name.sanitizePostgresText())
        } else {
            decoded
        }
        IndexedAgentCommit(index, stored, timestamp, partIndex)
    },
    sourceEventIdsByPart,
)

/** All reads and writes of this timeline are serialized by [mutex]. */
private class InMemoryTimeline(
    private val owner: AgentId?,
    val groups: MutableList<CommitGroup>,
    initialExecution: Pair<AgentCwd, RecordedLlmConfig>? = null,
) {
    val mutex = Mutex()
    val revertClock = MutableStateFlow(0L)
    val tail = MutableStateFlow(groups.lastOrNull()?.index ?: 0L)
    var turn = TurnClock(0L)
    var lastStopped = TurnClock(0L)
    var askClock: Long = groups.asSequence()
        .flatMap { it.records.asSequence() }
        .mapNotNull { it.commit as? AskUserSnapshot }
        .flatMap { it.entries.asSequence() }
        .maxOfOrNull { it.askId.value } ?: 0L
    var mainIndex: MainTrackCommitIndex = lastMainIndex()
    var execution = latestSettings()?.let { it.cwd to it.runner.providerConfig } ?: initialExecution
    // Narrow manual compaction receipts: survive revertTo, never copied on fork, deleted with timeline.
    val manualCompactionReceipts = mutableMapOf<Pair<AgentId, String>, ManualCompactionReceipt>()
    // Per-kind sorted narrow dispatch-fact index maintained incrementally on init/append/revertTo for O(log N + L) paging.
    private val dispatchFactIndex: Array<MutableList<DispatchFactRow>> =
        Array(DispatchFactKind.entries.size) { ArrayList() }

    init {
        for (group in groups) {
            indexGroupDispatchFacts(group)
        }
    }

    private fun indexGroupDispatchFacts(group: CommitGroup) {
        val groupParts = group.groupParts
        for (record in group.records) {
            val sourceEventId = group.sourceEventIdsByPart[record.partIndex]
            val fact = record.commit.toDispatchFactOrNull(sourceEventId) ?: continue
            dispatchFactIndex[fact.kind.ordinal].add(
                DispatchFactRow(
                    position = record.position,
                    fact = fact,
                    groupParts = groupParts,
                ),
            )
        }
    }

    private fun truncateDispatchFactIndexAfter(commitIndex: Long) {
        for (list in dispatchFactIndex) {
            if (list.isEmpty() || list.last().commitIndex <= commitIndex) continue
            var left = 0
            var right = list.size
            while (left < right) {
                val mid = (left + right) ushr 1
                if (list[mid].commitIndex <= commitIndex) left = mid + 1 else right = mid
            }
            if (left < list.size) {
                list.subList(left, list.size).clear()
            }
        }
    }

    private fun lowerBoundAfter(list: List<DispatchFactRow>, afterExclusive: HistoryPosition): Int {
        var left = 0
        var right = list.size
        while (left < right) {
            val mid = (left + right) ushr 1
            if (list[mid].position <= afterExclusive) left = mid + 1 else right = mid
        }
        return left
    }

    private fun upperBoundInclusive(
        list: List<DispatchFactRow>,
        fromIndex: Int,
        upperInclusive: HistoryPosition,
    ): Int {
        var left = fromIndex
        var right = list.size
        while (left < right) {
            val mid = (left + right) ushr 1
            if (list[mid].position <= upperInclusive) left = mid + 1 else right = mid
        }
        return left
    }

    fun dispatchFactPage(
        through: TimelineHead,
        kinds: Set<DispatchFactKind>,
        afterExclusive: HistoryPosition?,
        throughPartIndex: Int,
        limit: Int,
        direction: CommitGroupPageDirection,
    ): DispatchFactPage {
        require(throughPartIndex >= 0) { "throughPartIndex must be non-negative: $throughPartIndex." }
        require(limit >= 0) { "Limit $limit must be non-negative." }
        if (kinds.isEmpty()) return DispatchFactPage(emptyList(), hasMore = false)
        val upper = clampDispatchReadUpperBound(through, headIndex, afterExclusive, throughPartIndex)
            ?: return DispatchFactPage(emptyList(), hasMore = false)

        val maxStreams = kinds.size
        val activeLists = ArrayList<List<DispatchFactRow>>(maxStreams)
        val los = IntArray(maxStreams)
        val his = IntArray(maxStreams)
        var totalAvailable = 0L
        for (kind in kinds) {
            val list = dispatchFactIndex[kind.ordinal]
            if (list.isEmpty()) continue
            val lo = if (afterExclusive == null) 0 else lowerBoundAfter(list, afterExclusive)
            if (lo >= list.size) continue
            val hi = upperBoundInclusive(list, lo, upper)
            if (lo >= hi) continue
            val streamIndex = activeLists.size
            activeLists.add(list)
            los[streamIndex] = lo
            his[streamIndex] = hi
            totalAvailable += (hi - lo).toLong()
        }

        val activeCount = activeLists.size
        if (activeCount == 0) return DispatchFactPage(emptyList(), hasMore = false)
        if (limit == 0) return DispatchFactPage(emptyList(), hasMore = true)

        if (activeCount == 1) {
            val list = activeLists[0]
            val lo = los[0]
            val hi = his[0]
            val available = hi - lo
            val takeCount = minOf(available, limit)
            val hasMore = limit != Int.MAX_VALUE && available > limit
            val items = when (direction) {
                CommitGroupPageDirection.First -> list.subList(lo, lo + takeCount).toList()
                CommitGroupPageDirection.Last -> list.subList(hi - takeCount, hi).toList()
            }
            return DispatchFactPage(items, hasMore)
        }

        val targetCount = minOf(totalAvailable, limit.toLong()).toInt()
        val hasMore = limit != Int.MAX_VALUE && totalAvailable > limit.toLong()
        val result = ArrayList<DispatchFactRow>(targetCount)
        when (direction) {
            CommitGroupPageDirection.First -> {
                val cursors = IntArray(activeCount) { los[it] }
                while (result.size < targetCount) {
                    var bestStream = -1
                    var bestRow: DispatchFactRow? = null
                    for (s in 0 until activeCount) {
                        val cursor = cursors[s]
                        if (cursor >= his[s]) continue
                        val candidate = activeLists[s][cursor]
                        if (bestRow == null || candidate.position < bestRow.position) {
                            bestRow = candidate
                            bestStream = s
                        }
                    }
                    if (bestStream < 0) break
                    result.add(checkNotNull(bestRow))
                    cursors[bestStream]++
                }
            }
            CommitGroupPageDirection.Last -> {
                val cursors = IntArray(activeCount) { his[it] - 1 }
                while (result.size < targetCount) {
                    var bestStream = -1
                    var bestRow: DispatchFactRow? = null
                    for (s in 0 until activeCount) {
                        val cursor = cursors[s]
                        if (cursor < los[s]) continue
                        val candidate = activeLists[s][cursor]
                        if (bestRow == null || candidate.position > bestRow.position) {
                            bestRow = candidate
                            bestStream = s
                        }
                    }
                    if (bestStream < 0) break
                    result.add(checkNotNull(bestRow))
                    cursors[bestStream]--
                }
                result.reverse()
            }
        }
        return DispatchFactPage(result, hasMore)
    }

    val headIndex: Long get() = groups.lastOrNull()?.index ?: 0L
    fun head(): TimelineHead = TimelineHead(RevertClock(revertClock.value), headIndex)
    fun frontier(): MainTrackFrontier = MainTrackFrontier(RevertClock(revertClock.value), turn, mainIndex)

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
        val stopped = expectedLeaseId != null && turnClock == turn && turnClock.value > 0 && lastStopped == turnClock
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

    fun latestActiveAcpContinuation(through: Long = headIndex): IndexedContinuation<Continuation.Acp>? {
        val checkpoint = parts(through, setOf(CommitType.CompactionPoint), null, Int.MAX_VALUE, 1, true).singleOrNull()
        val row = parts(through, setOf(CommitType.Continuation), checkpoint?.position, Int.MAX_VALUE, 1, true)
            .singleOrNull() ?: return null
        val cursor = row.activeContinuationAfter(checkpoint?.position) as? Continuation.Acp ?: return null
        return IndexedContinuation(row.commitIndex, row.partIndex, cursor)
    }

    fun resolveNonCompactionAcpOrigin(
        active: IndexedContinuation<Continuation.Acp>,
    ): IndexedContinuation<Continuation.Acp>? {
        var candidate = active
        while (true) {
            val pos = positionAtOrAfter(candidate.commitIndex)
            val hasCompactionInGroup = pos in groups.indices &&
                groups[pos].index == candidate.commitIndex &&
                CommitType.CompactionPoint in groups[pos].types
            if (!hasCompactionInGroup) return candidate
            if (candidate.commitIndex <= 1L) return null
            val previous = latestActiveAcpContinuation(candidate.commitIndex - 1L) ?: return null
            val prevCursor = previous.cursor
            if (prevCursor.externalSessionId != active.cursor.externalSessionId ||
                prevCursor.clientConfigId != active.cursor.clientConfigId ||
                prevCursor.cwd != active.cursor.cwd ||
                prevCursor.waitingForAskIds != active.cursor.waitingForAskIds
            ) {
                return null
            }
            candidate = previous
        }
    }

    fun askUsersAt(throughIndex: Long): List<AskUserEntry> {
        val end = if (throughIndex == Long.MAX_VALUE) groups.size else positionAtOrAfter(throughIndex + 1L)
        for (i in end - 1 downTo 0) {
            val snapshot = groups[i].records.asReversed().firstNotNullOfOrNull { it.commit as? AskUserSnapshot }
            if (snapshot != null) return snapshot.entries
        }
        return emptyList()
    }

    fun settleCurrentTurnLocked(turnClock: TurnClock, timestamp: Instant = Clock.System.now()): Boolean {
        if (turnClock.value <= 0L || turn != turnClock || lastStopped == turn) return false
        lastStopped = turn
        val active = latestActiveAcpContinuation()
        if (active != null && active.cursor.waitingForAskIds == emptySet<AskId>()) {
            val origin = resolveNonCompactionAcpOrigin(active)
            if (origin != null && origin.cursor.waitingForAskIds == emptySet<AskId>()) {
                val baselineIds = askUsersAt(origin.commitIndex).mapTo(HashSet()) { it.askId }
                val latestEntries = askUsersAt(Long.MAX_VALUE)
                val filtered = filterPendingAcpNativeAsks(latestEntries, origin.cursor.externalSessionId, baselineIds)
                if (filtered != null) {
                    append(listOf(AskUserSnapshot(filtered)), timestamp)
                }
            }
        }
        return true
    }

    fun latestSettings(): KodexAgentSettings? = latestRecord<KodexAgentSettings>()?.commit as? KodexAgentSettings

    fun latestPendingCommit(): IndexedAgentCommit? = latestRecord<Snapshot.PendingTools>()

    fun latestPending(): List<PendingRecord> =
        (latestPendingCommit()?.commit as? Snapshot.PendingTools)?.items.orEmpty()

    fun latestStateRecord(): IndexedAgentCommit? =
        groups.asReversed().firstNotNullOfOrNull { group ->
            group.records
                .filterNot {
                    it.commit is CompactionPoint.Repaired ||
                        it.commit is CompactionPoint.Pruned ||
                        it.commit is CompactionPoint.Handoff
                }
                .executionPositionInGroup { it.commit.commitType }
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

    fun append(
        commits: List<AgentCommit>,
        timestamp: Instant,
        explicitSourceEventIds: Map<Int, String> = emptyMap(),
    ): CommitGroup {
        check(headIndex < Long.MAX_VALUE) { "Agent storage index is exhausted." }
        val persisted = validateCommitBatch(commits, ::latestPending)
        val resolvedSourceIds = resolveSourceEventIds(commits = persisted, explicitSourceEventIds = explicitSourceEventIds)
        val group = commitGroup(headIndex + 1, persisted, timestamp, resolvedSourceIds)
        groups.add(group)
        indexGroupDispatchFacts(group)
        if (group.isMainTrack) mainIndex = group.index
        syncExecution(commits.filterIsInstance<KodexAgentSettings>().singleOrNull())
        commits.filterIsInstance<AskUserSnapshot>().singleOrNull()?.let { snapshot ->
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
                .filterNot {
                    it.commit is CompactionPoint.Repaired ||
                        it.commit is CompactionPoint.Pruned ||
                        it.commit is CompactionPoint.Handoff
                }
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
                add(Continuation.Invalid("revert", (cursor as? Continuation.Acp)?.lastDispatchedCommitIndex?.coerceAtMost(commitIndex)))
            } else if (cursor is CompactionPoint && cursor.windowState?.acp != null) {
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
        truncateDispatchFactIndexAfter(commitIndex)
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
) : MutableObservableKodexAgentStorage {
    public actual override val revertClockFlow: StateFlow<Long> = timeline.revertClock.asStateFlow()
    public actual override val latestIndexFlow: StateFlow<Long> = timeline.tail.asStateFlow()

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
    public actual override suspend fun currentTurnStop(): TurnStopSnapshot = access { TurnStopSnapshot(turn, lastStopped) }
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
        check(turn.value < Long.MAX_VALUE) { "GENERATION_EXHAUSTED: Agent storage turn clock is exhausted." }
        verifyLease?.invoke()
        settleCurrentTurnLocked(turn)
        lastStopped = turn
        turn = TurnClock(turn.value + 1L)
        head() to frontier()
    }

    public actual override suspend fun stopTurn(turnClock: TurnClock): Boolean = access {
        settleCurrentTurnLocked(turnClock)
    }

    public actual override suspend fun readBackAcpDispatch(
        before: MainTrackFrontier,
        expectedCursor: Continuation.Acp,
        verifyLease: () -> Unit,
    ): AcpDispatchReadback {
        require(before.mainTrackIndex >= 0L) { "Main track index ${before.mainTrackIndex} must be non-negative." }
        return access {
            requireRevertClock(before.revertClock)
            val now = frontier()
            val turnOpen = turn.value > 0L && lastStopped != turn
            val stopped = turn == before.turnClock && before.turnClock.value > 0L && lastStopped == turn
            if (turn != before.turnClock || !turnOpen) {
                throw MainTrackFrontierMismatchException(
                    before.turnClock,
                    before.mainTrackIndex,
                    now,
                    stopped = stopped,
                )
            }
            verifyLease()
            if (
                now.mainTrackIndex <= before.mainTrackIndex ||
                expectedCursor.waitingForAskIds != emptySet<AskId>() ||
                expectedCursor.lastDispatchedCommitIndex == null
            ) {
                return@access AcpDispatchReadback.fromLockedParts(before, now, expectedCursor, emptyList())
            }
            val parts = ArrayList<IndexedAgentCommit>(2)
            for (pos in positionsIn((before.mainTrackIndex + 1L)..now.mainTrackIndex)) {
                for (record in groups[pos].records) {
                    if (record.commit.commitType in CommitType.DisplayStreamInvalidatingTypes) {
                        parts.add(record)
                        if (parts.size == 2) {
                            return@access AcpDispatchReadback.fromLockedParts(before, now, expectedCursor, parts)
                        }
                    }
                }
            }
            AcpDispatchReadback.fromLockedParts(before, now, expectedCursor, parts)
        }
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

    public actual override suspend fun readDispatchFactPage(
        through: TimelineHead,
        kinds: Set<DispatchFactKind>,
        afterExclusive: HistoryPosition?,
        throughPartIndex: Int,
        limit: Int,
        direction: CommitGroupPageDirection,
    ): DispatchFactPage = access {
        requireRevertClock(through.revertClock)
        dispatchFactPage(through, kinds, afterExclusive, throughPartIndex, limit, direction)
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

    private fun InMemoryTimeline.applyAcpAskEffects(commits: List<AgentCommit>): List<AgentCommit> {
        if (!commits.mayAffectAcpNativeAsks()) return commits
        val effect = classifyAcpNativeAskBatchEffect(latestActiveAcpContinuation()?.cursor, commits)
        return if (effect == AcpNativeAskBatchEffect.None) commits
        else applyAcpNativeAskBatchEffect(commits, effect, askUsers())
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
        val finalCommits = applyAcpAskEffects(effectiveCommits)
        appendNotifying(finalCommits, timestamp, explicitSourceEventIds = sourceEventIds)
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
            if (commits.isEmpty()) {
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
            val finalCommits = applyAcpAskEffects(commits)
            val index = appendNotifying(finalCommits, timestamp, explicitSourceEventIds = sourceEventIds)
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
    ): FailureBatchReceipt = access {
        requireFrontier(revertClock, turnClock, mainTrackIndex = null, expectedLeaseId = expectedLeaseId)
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
                FailureBatchReceipt.AlreadyCommitted(
                    commitIndex = existing.commitIndex,
                    ackableSourceEventIds = plan.ackableSourceEventIds,
                )
            }
            is FailureBatchPlan.Write -> {
                if (mainTrackIndex != mainIndex) {
                    throw MainTrackFrontierMismatchException(turnClock, mainTrackIndex, frontier())
                }
                val finalCommits = applyAcpAskEffects(plan.commits)
                val group = appendGroupNotifying(
                    commits = finalCommits,
                    timestamp = timestamp,
                    explicitSourceEventIds = plan.sourceEventIds,
                )
                FailureBatchReceipt.Written(
                    commitIndex = group.index,
                    commits = group.records.map { it.commit },
                    ackableSourceEventIds = plan.ackableSourceEventIds,
                )
            }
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
        val updated = editPending(oldPending) { set(it, newPending) }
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
            if (turn.value > 0L && lastStopped != turn) return@access null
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
        if (turn.value <= 0L || lastStopped == turn) {
            throw MainTrackFrontierMismatchException(
                fence.turnClock,
                expectedMainTrackIndex = null,
                actual = frontier(),
                stopped = turn.value > 0L && lastStopped == turn,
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
        return access {
            requireRevertClock(expectedRevertClock)
            requireOpenAcpDispatchFence(acpDispatchFence)
            val active = latestActiveAcpContinuation()
            val origin = active?.let(::resolveNonCompactionAcpOrigin)
            if (active == null ||
                origin == null ||
                active.cursor.externalSessionId != acpDispatchFence.externalSessionId ||
                active.cursor.waitingForAskIds != emptySet<AskId>() ||
                origin.commitIndex != acpDispatchFence.cursorCommitIndex ||
                origin.partIndex != acpDispatchFence.cursorPartIndex ||
                origin.cursor.externalSessionId != acpDispatchFence.externalSessionId ||
                origin.cursor.waitingForAskIds != emptySet<AskId>()
            ) {
                throw AcpNativeAskFenceMismatchException(
                    "ACP dispatch cursor (${acpDispatchFence.cursorCommitIndex}, ${acpDispatchFence.cursorPartIndex}, '${acpDispatchFence.externalSessionId}') is no longer active.",
                )
            }
            insertAskUserLocked(questions, timestamp, deliveryMode, source)
        }
    }

    public actual override suspend fun withdrawPendingAcpNativeAsksIfAtCursor(
        fence: AcpNativeAskDispatchFence,
        timestamp: Instant,
    ): AcpNativeAskCleanupOutcome = access {
        requireOpenAcpDispatchFence(fence)
        val active = latestActiveAcpContinuation()
        if (active == null || active.cursor.externalSessionId != fence.externalSessionId) {
            return@access AcpNativeAskCleanupOutcome.CursorInvalidated
        }
        if (!active.cursor.waitingForAskIds.isNullOrEmpty()) {
            return@access AcpNativeAskCleanupOutcome.HandoverRetained
        }
        val origin = resolveNonCompactionAcpOrigin(active)
            ?: return@access AcpNativeAskCleanupOutcome.CursorInvalidated
        if (origin.commitIndex != fence.cursorCommitIndex ||
            origin.partIndex != fence.cursorPartIndex ||
            origin.cursor.waitingForAskIds != emptySet<AskId>()
        ) {
            return@access AcpNativeAskCleanupOutcome.CursorInvalidated
        }
        val baselineIds = askUsersAt(fence.cursorCommitIndex).mapTo(HashSet()) { it.askId }
        val latestEntries = askUsers()
        val filtered = filterPendingAcpNativeAsks(latestEntries, fence.externalSessionId, baselineIds)
            ?: return@access AcpNativeAskCleanupOutcome.NoDiff
        append(listOf(AskUserSnapshot(filtered)), timestamp)
        AcpNativeAskCleanupOutcome.Withdrawn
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
