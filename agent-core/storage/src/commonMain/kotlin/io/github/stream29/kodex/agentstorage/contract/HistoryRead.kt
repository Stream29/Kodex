package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCut
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExpandableToolCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryDisplayEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent.NoSteer.SubagentCreated
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.callId
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlin.time.Duration
import kotlin.time.Instant

internal fun TimelineHead.checkIndex(index: Long, minimum: Long = 1) {
    require(index >= minimum) { "Invalid history index: $index." }
    if (index > headIndex) throw InvalidHistoryBoundaryException(index, this)
}

public actual fun TimelineHead.requireHistoryBoundary(atHead: TimelineHead) {
    if (atHead.revertClock != revertClock) throw RevertClockMismatchException(atHead.revertClock, revertClock)
    checkIndex(atHead.headIndex, 0)
}

public actual suspend fun KodexAgentStorage.lastStreamInvalidatingIndex(head: TimelineHead): Long? =
    getLastCommitsIn(
        1L..head.headIndex, CommitType.DisplayStreamInvalidatingTypes, 1, head.revertClock,
    ).lastOrNull()?.commitIndex

internal suspend fun KodexAgentStorage.readWindowResult(
    head: TimelineHead,
    window: WindowView,
): AgentHistoryResult.Window = AgentHistoryResult.Window(
    head,
    window,
    readLastCommitIndexAt(head, CommitType.DisplayStreamInvalidatingTypes),
)

internal suspend fun KodexAgentStorage.readCachedOlderResult(
    query: AgentHistoryQuery.CachedOlder,
    currentHead: TimelineHead,
): AgentHistoryResult.CachedOlder {
    val projected = readCachedOlderWindow(query, currentHead)
    return AgentHistoryResult.CachedOlder(
        head = query.atHead,
        window = projected.window,
        lastStreamInvalidatingIndex = readLastCommitIndexAt(query.atHead, CommitType.DisplayStreamInvalidatingTypes),
        reusedAnchors = projected.reusedAnchors,
    )
}

public actual suspend fun KodexAgentStorage.readHistory(
    query: AgentHistoryQuery, currentHead: TimelineHead,
): AgentHistoryResult {
    val head = query.atHead ?: currentHead
    if (query !is AgentHistoryQuery.Window && query !is InitialWindow.Around) {
        currentHead.requireHistoryBoundary(head)
    }
    val clock = head.revertClock
    return when (query) {
        is AgentHistoryQuery.Window -> readWindowResult(head, readHistoryWindow(query.query, currentHead))
        is AgentHistoryQuery.CachedOlder -> readCachedOlderResult(query, currentHead)
        is InitialWindow.Around -> readNavigationAround(query, currentHead)
        is AgentHistoryQuery.Group -> {
            head.checkIndex(query.groupRange.lastInclusive.commitIndex)
            readGroup(head, query.groupRange)
        }
        is AgentHistoryQuery.TurnPatches -> {
            head.checkIndex(query.patchIndex)
            val patches = setOf(CommitType.WorkCompletedTool)
            val index = query.patchIndex
            val snapshot = this as? CompletedToolSnapshot
            var pending = getFirstCommitsIn(index..index, patches, 1, clock).let { anchor ->
                require(anchor.any { it.commit is StablePatch }) { "No patch at index $index." }
                if (snapshot == null) emptyList() else anchor.mapNotNull { it.successfulPatch() }
            }
            val terminals = turnTerminals
            val first = getLastCommitsIn(1L until index, terminals, 1, clock).lastOrNull()?.commitIndex?.plus(1) ?: 1L
            val last = getFirstCommitsIn(index..head.headIndex, terminals, 1, clock).firstOrNull()?.commitIndex ?: head.headIndex
            val tools = snapshot?.readOtherCompletedTools(first..last, index, clock)
                ?: getFirstCommitsIn(first..last, patches, expectedRevertClock = clock)
            val successful = buildList<StablePatch> {
                for (tool in tools) {
                    if (pending.isNotEmpty() && tool.commitIndex > index) {
                        addAll(pending)
                        pending = emptyList()
                    }
                    tool.successfulPatch()?.let { add(it) }
                }
                addAll(pending)
            }
            AgentHistoryResult.TurnPatches(
                revertClock = head.revertClock,
                headIndex = head.headIndex,
                turnStartIndex = first,
                patches = successful,
            )
        }
        is AgentHistoryQuery.ChildEvent -> {
            head.checkIndex(query.afterExclusive, 0)
            val before = query.beforeRowExclusive
            if (before != null) {
                head.checkIndex(before.commitIndex)
                require(before.commitIndex > query.afterExclusive) { "Invalid child event interval." }
            }
            val page = childPage(head, query.childId, query.event, query.afterExclusive, before)
            // A backwards suffix proves nothing about the unscanned prefix. A partial last
            // index (before.partIndex > 0) is never counted as a completely checked index.
            val checked = if (page.resume != null) query.afterExclusive else before?.commitIndex?.minus(1) ?: head.headIndex
            AgentHistoryResult.ChildEvent(head, page.toChildMatch(), checked)
        }
        is AgentHistoryQuery.IndexPage -> {
            head.checkIndex(query.range.lastInclusive)
            val limit = query.limit
            require(limit == null || limit in 1..HistoryPaging.MaxSize) { "Invalid index limit: $limit." }
            val page = readHistoryIndexDisplay(query.range, limit ?: Int.MAX_VALUE, CommitGroupPageDirection.Last, clock)
            AgentHistoryResult.IndexPage(head, page.commits, page.hasMore)
        }
        is AgentHistoryQuery.ContextAxis -> readContextAxis(query)
        is AgentHistoryQuery.ContextHover -> when (val target = query.target) {
            is ContextHoverTarget.Setting -> readContextSettingHover(query.atHead, target, query.block)
            is ContextHoverTarget.History -> readContextHover(query)
        }
    }
}

/** @return The successful patch, or `null` for other tools and unsuccessful patches. */
private fun IndexedAgentCommit.successfulPatch(): StablePatch? =
    (commit as? StablePatch)?.takeIf { it.result is StablePatchToolExecutionResult.Success }

private fun IndexedAgentCommit.forHistoryDisplay(): HistoryDisplayRow {
    val event = when (val value = commit) {
        is CompactionPoint -> value.cut
        is HistoryDisplayEvent -> value
        else -> error("Unexpected history display commit: ${value.commitType}")
    }
    return HistoryDisplayRow(commitIndex, event, createdAt, partIndex)
}

@Suppress("EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
internal actual object HistoryDisplayRowSerializer : KSerializer<HistoryDisplayRow> {
    actual override val descriptor: SerialDescriptor get() = IndexedAgentCommit.serializer().descriptor

    actual override fun serialize(encoder: Encoder, value: HistoryDisplayRow) {
        // Supply legacy required fields only while encoding, never to storage or recovery.
        val commit: AgentCommit = when (val event = value.commit) {
            is CompactionCut -> when (event) {
                CompactionCut.Native -> CompactionPoint.Native(encryptedContent = "")
                CompactionCut.Pruned -> CompactionPoint.Pruned(emptyList())
                CompactionCut.Repaired -> CompactionPoint.Repaired(emptyList())
                is CompactionCut.Summary -> CompactionPoint.Summary(cut = event)
                is CompactionCut.Handoff -> CompactionPoint.Handoff(cut = event)
            }
            else -> event as AgentCommit
        }
        encoder.encodeSerializableValue(
            IndexedAgentCommit.serializer(), IndexedAgentCommit(value.commitIndex, commit, value.createdAt, value.partIndex),
        )
    }

    actual override fun deserialize(decoder: Decoder): HistoryDisplayRow =
        decoder.decodeSerializableValue(IndexedAgentCommit.serializer()).forHistoryDisplay()
}

internal actual suspend fun KodexAgentStorage.readHistoryDisplayDefault(
    span: PositionSpan,
    scope: HistoryProjectionScope,
    limit: Int,
    direction: CommitGroupPageDirection,
    expectedRevertClock: RevertClock,
): List<HistoryDisplayRow> = when (direction) {
    CommitGroupPageDirection.First -> getFirstHistoryCommitsIn(span, scope, limit, expectedRevertClock)
    CommitGroupPageDirection.Last -> getLastHistoryCommitsIn(span, scope, limit, expectedRevertClock)
}.map { it.forHistoryDisplay() }

internal actual suspend fun KodexAgentStorage.readHistoryIndexDisplayDefault(
    range: Span,
    limit: Int,
    direction: CommitGroupPageDirection,
    expectedRevertClock: RevertClock,
): HistoryIndexDisplayPage {
    val page = readCommitGroupPage(
        range = range.toLongRange(),
        types = CommitType.IndexCommitTypes,
        limit = limit,
        direction = direction,
        expectedRevertClock = expectedRevertClock,
    )
    val commits = page.groups.flatMap { group -> group.map { it.forHistoryDisplay() } }
    return HistoryIndexDisplayPage(commits, page.hasMore)
}

internal fun IndexedAgentCommit.historyIndexLocationOrNull(): HistoryIndexLocation? {
    if (commit.commitType !in CommitType.IndexCommitTypes) return null
    val level = when {
        !HistoryProjectionScope.HistoryBoundaries.matches(commit) -> HistoryIndexLocation.Level.Subagent
        HistoryProjectionScope.ProgressNotes.matches(commit) -> HistoryIndexLocation.Level.ProgressNote
        else -> HistoryIndexLocation.Level.Anchor
    }
    return HistoryIndexLocation(key, level)
}

internal actual suspend fun KodexAgentStorage.firstIndexLocationDefault(
    span: PositionSpan,
    deepest: HistoryIndexLocation.Level,
    expectedRevertClock: RevertClock,
): HistoryIndexLocation? {
    val candidate = when (deepest) {
        HistoryIndexLocation.Level.Anchor ->
            getFirstHistoryCommitsIn(span, HistoryProjectionScope.OuterAnchors, 1, expectedRevertClock)
                .firstOrNull()
        HistoryIndexLocation.Level.ProgressNote ->
            getFirstHistoryCommitsIn(span, HistoryProjectionScope.HistoryBoundaries, 1, expectedRevertClock)
                .firstOrNull()
        HistoryIndexLocation.Level.Subagent ->
            getFirstCommitsIn(span.commitSpan.toLongRange(), CommitType.IndexCommitTypes, 2, expectedRevertClock)
                .firstOrNull { it.position in span }
    } ?: return null
    return checkNotNull(candidate.historyIndexLocationOrNull()) {
        "Unexpected non-index commit ${candidate.commit.commitType} at ${candidate.key}."
    }
}

internal val IndexedAgentCommit.key: Row get() = Row(commitIndex, partIndex)
internal val HistoryDisplayRow.key: Row get() = Row(commitIndex, partIndex)

internal fun HistoryProjectionScope.matchesDisplay(event: HistoryDisplayEvent): Boolean = when (event) {
    is CompactionCut -> this == HistoryProjectionScope.OuterAnchors || this == HistoryProjectionScope.HistoryBoundaries
    else -> matches(event as AgentCommit)
}

internal val HistoryDisplayEvent.isProgressNote: Boolean
    get() = HistoryProjectionScope.ProgressNotes.matchesDisplay(this)

internal val HistoryDisplayEvent.isOuterAnchor: Boolean
    get() = HistoryProjectionScope.OuterAnchors.matchesDisplay(this)

internal fun ChildKind.coarseCommitType(): CommitType = when (this) {
    ChildKind.Creation -> CommitType.IndexEventNoSteer
    ChildKind.Completion -> CommitType.IndexEventSteer
}

internal fun IndexedAgentCommit.matchesChildEvent(childId: AgentId, event: ChildKind): Boolean = when (event) {
    ChildKind.Creation -> (commit as? SubagentCreated)?.childAgentId == childId
    ChildKind.Completion -> (commit as? StableSubagentCompletedEvent)?.childAgentId == childId
}

internal fun ChildEventPage.toChildMatch(): ChildMatch = when {
    row != null -> ChildMatch.Matched(row.forHistoryDisplay())
    resume != null -> ChildMatch.ScanBudgetReached(resume)
    else -> ChildMatch.NotFound
}

internal actual suspend fun KodexAgentStorage.readChildEventPageDefault(
    span: PositionSpan,
    childId: AgentId,
    event: ChildKind,
    expectedRevertClock: RevertClock,
): ChildEventPage {
    val page = readCommitGroupPage(
        range = span.commitSpan.toLongRange(),
        types = setOf(event.coarseCommitType()),
        limit = HistoryPaging.MaxSize,
        direction = CommitGroupPageDirection.Last,
        expectedRevertClock = expectedRevertClock,
    )
    var matched: IndexedAgentCommit? = null
    for (i in page.groups.indices.reversed()) {
        val group = page.groups[i]
        for (j in group.indices.reversed()) {
            val candidate = group[j]
            if (candidate.position in span && candidate.matchesChildEvent(childId, event)) {
                matched = candidate
                break
            }
        }
        if (matched != null) break
    }
    val resume = if (page.hasMore) page.groups.firstOrNull()?.firstOrNull()?.commitIndex else null
    return ChildEventPage(matched, resume)
}

internal suspend fun KodexAgentStorage.childPage(
    head: TimelineHead,
    childId: AgentId,
    event: ChildKind,
    after: Long,
    before: Row?,
): ChildEventPage {
    if (head.headIndex <= 0L || after >= head.headIndex) return ChildEventPage(null, null)
    val last = if (before == null) {
        HistoryPosition(head.headIndex, Int.MAX_VALUE)
    } else {
        before.position.previousPositionOrNull() ?: return ChildEventPage(null, null)
    }
    if (after >= last.commitIndex) return ChildEventPage(null, null)
    val span = PositionSpan(HistoryPosition(after + 1L, 0), last)
    return readChildEventPage(span, childId, event, head.revertClock)
}

internal val HistoryStartPosition: HistoryPosition = HistoryPosition(1L, 0)

internal fun positionSpanOrNull(
    firstInclusive: HistoryPosition,
    lastInclusive: HistoryPosition,
): PositionSpan? =
    if (firstInclusive <= lastInclusive) PositionSpan(firstInclusive, lastInclusive) else null

internal fun strictBetween(
    afterExclusive: HistoryPosition?,
    beforeExclusive: HistoryPosition,
): PositionSpan? {
    val last = beforeExclusive.previousPositionOrNull() ?: return null
    val first = if (afterExclusive == null) {
        HistoryStartPosition
    } else {
        if (afterExclusive >= last) return null
        afterExclusive.nextPosition()
    }
    return positionSpanOrNull(first, last)
}

internal fun afterPositionUpTo(
    afterExclusive: HistoryPosition?,
    lastInclusive: HistoryPosition,
): PositionSpan? {
    val first = if (afterExclusive == null) {
        HistoryStartPosition
    } else {
        if (afterExclusive >= lastInclusive) return null
        afterExclusive.nextPosition()
    }
    return positionSpanOrNull(first, lastInclusive)
}

internal fun PositionSpan.intersect(other: PositionSpan): PositionSpan? =
    positionSpanOrNull(maxOf(firstInclusive, other.firstInclusive), minOf(lastInclusive, other.lastInclusive))

internal data class ProgressNoteSpan(
    val row: IndexedAgentCommit,
    val interval: PositionSpan?,
    val prevBoundaryTime: Instant?,
)

internal fun progressNoteSpans(
    notes: List<IndexedAgentCommit>,
    startBoundaryPos: HistoryPosition?,
    startBoundaryTime: Instant?,
    clampTo: PositionSpan? = null,
): List<ProgressNoteSpan> {
    var prevPos = startBoundaryPos
    var prevTime = startBoundaryTime
    return notes.map { row ->
        val rawInterval = strictBetween(prevPos, row.position)
        val interval = if (clampTo != null) rawInterval?.intersect(clampTo) else rawInterval
        ProgressNoteSpan(row, interval, prevTime).also {
            prevPos = row.position
            prevTime = row.createdAt
        }
    }
}

internal fun List<ProgressNoteSpan>.toProgressNoteRows(summaries: List<WorkIntervalSummary>): List<UnitRow.ProgressNote> {
    val remaining = summaries.iterator()
    return map { (row, interval, prevBoundaryTime) ->
        val summary = interval?.let { remaining.next() }
        val first = summary?.firstPosition
        val last = summary?.lastPosition
        val workRange = if (summary != null && summary.itemCount > 0 && first != null && last != null) {
            PositionSpan(first, last)
        } else null
        UnitRow.ProgressNote(
            row = row,
            workPositionRange = workRange,
            itemCount = summary?.itemCount ?: 0,
            elapsed = if (workRange != null) elapsedBetween(prevBoundaryTime, row.createdAt) else Duration.ZERO,
        )
    }.also { check(!remaining.hasNext()) }
}

private data class GroupReadWithSpans(
    val group: AgentHistoryResult.Group,
    val noteSpans: List<ProgressNoteSpan>,
)

private suspend fun KodexAgentStorage.readGroup(
    head: TimelineHead, span: PositionSpan, loadedWork: List<IndexedAgentCommit>? = null,
): AgentHistoryResult.Group = readGroupWithSpans(head, span, loadedWork).group

private suspend fun KodexAgentStorage.readGroupWithSpans(
    head: TimelineHead, span: PositionSpan, loadedWork: List<IndexedAgentCommit>? = null,
): GroupReadWithSpans {
    val clock = head.revertClock
    val notes = getFirstHistoryCommitsIn(span, HistoryProjectionScope.ProgressNotes, expectedRevertClock = clock)
    val trailingSpan = when (val lastNote = notes.lastOrNull()) {
        null -> span
        else -> afterPositionUpTo(lastNote.position, span.lastInclusive)
    }
    val trailing = when {
        trailingSpan == null -> emptyList()
        loadedWork != null -> loadedWork.filter { it.position in trailingSpan }
        else -> getFirstHistoryCommitsIn(trailingSpan, HistoryProjectionScope.WorkItems, expectedRevertClock = clock)
    }
    val leftBoundary = if (notes.isNotEmpty() || trailing.isNotEmpty()) {
        span.firstInclusive.previousPositionOrNull()?.let { prevEnd ->
            readHistoryDisplay(
                PositionSpan(HistoryStartPosition, prevEnd),
                HistoryProjectionScope.HistoryBoundaries,
                limit = 1,
                direction = CommitGroupPageDirection.Last,
                expectedRevertClock = clock,
            ).lastOrNull()
        }
    } else null
    val previous = notes.lastOrNull()?.createdAt ?: leftBoundary?.createdAt
    val items = trailing.toWorkItems(previous)
    val spans = progressNoteSpans(notes, leftBoundary?.position, leftBoundary?.createdAt, clampTo = span)
    val intervals = spans.mapNotNull { it.interval }
    val summaries = if (intervals.isEmpty()) emptyList() else summarizeWorkIntervals(intervals, expectedRevertClock = clock)
    return GroupReadWithSpans(
        AgentHistoryResult.Group(head, items, previous, spans.toProgressNoteRows(summaries)),
        spans,
    )
}

private fun List<IndexedAgentCommit>.toWorkItems(previous: Instant?): List<WorkItem> {
    var time = previous
    return map { row -> WorkItem(row, elapsedBetween(time, row.createdAt)).also { time = row.createdAt } }
}

public actual fun ExpandableToolCommit.acpHistoryCallId(): String? = when (this) {
    is StableAcpToolCall -> toolCallId
    is StableFallbackJsonTool -> callId
    else -> (this as? AgentCommit.CompletedTool)?.callId
}

internal suspend fun KodexAgentStorage.expandedGroups(
    head: TimelineHead,
    items: List<UnitRow>,
    ids: List<String>,
    targetAnchor: HistoryPosition? = null,
    targetNote: Row? = null,
): List<ExpandedGroup> {
    if (ids.isEmpty() && targetAnchor == null) return emptyList()
    val groups = items.filterIsInstance<UnitRow.WorkGroup>()
    if (groups.isEmpty()) return emptyList()
    val wanted = ids.toSet()
    val workGroups = if (wanted.isEmpty()) emptyList() else groups.filter { it.itemCount > 0 }
    val work = if (workGroups.isEmpty()) emptyList() else {
        val span = PositionSpan(
            workGroups.last().positionRange.firstInclusive,
            workGroups.first().positionRange.lastInclusive,
        )
        getFirstHistoryCommitsIn(span, HistoryProjectionScope.WorkItems, expectedRevertClock = head.revertClock)
    }
    var end = work.size
    val seenAnchors = HashSet<HistoryPosition>()
    return groups.mapNotNull { group ->
        val span = group.positionRange
        val rows = if (wanted.isNotEmpty() && group.itemCount > 0) {
            while (end > 0 && work[end - 1].position > span.lastInclusive) end--
            var first = end
            while (first > 0 && work[first - 1].position >= span.firstInclusive) first--
            val slice = work.subList(first, end)
            end = first
            slice
        } else null
        val matchedByCall = rows != null && rows.any { (it.commit as? ExpandableToolCommit)?.acpHistoryCallId() in wanted }
        if (!matchedByCall && group.anchorPosition != targetAnchor) return@mapNotNull null
        if (!seenAnchors.add(group.anchorPosition)) return@mapNotNull null
        val (result, noteSpans) = readGroupWithSpans(head, span, rows)
        // Within a group, the disjoint note ranges and work rows both run oldest first.
        var cursor = 0
        val expandedNotes = result.progressNotes.mapIndexedNotNull noteLoop@{ index, note ->
            val noteRange = note.workPositionRange ?: return@noteLoop null
            val targeted = note.row.key == targetNote
            if (!targeted && !matchedByCall) return@noteLoop null
            val noteRows = if (rows != null) {
                while (cursor < rows.size && rows[cursor].position < noteRange.firstInclusive) cursor++
                val first = cursor
                while (cursor < rows.size && rows[cursor].position <= noteRange.lastInclusive) cursor++
                rows.subList(first, cursor)
            } else {
                getFirstHistoryCommitsIn(noteRange, HistoryProjectionScope.WorkItems, expectedRevertClock = head.revertClock)
            }
            if (!targeted && noteRows.none { (it.commit as? ExpandableToolCommit)?.acpHistoryCallId() in wanted }) {
                return@noteLoop null
            }
            ExpandedProgressNote(note.row.key, noteRows.toWorkItems(noteSpans[index].prevBoundaryTime))
        }
        ExpandedGroup(group.anchorPosition, result, expandedNotes)
    }
}

internal suspend fun KodexAgentStorage.expandedTopLevelProgressNotes(
    head: TimelineHead,
    items: List<UnitRow>,
    ids: List<String>,
    notePrevBoundaryTimes: Map<Row, Instant?>,
    targetNote: Row? = null,
): List<ExpandedProgressNote> {
    if (ids.isEmpty() && targetNote == null) return emptyList()
    val candidates = items.asSequence().filterIsInstance<UnitRow.ProgressNote>()
        .filter { it.workPositionRange != null && it.itemCount > 0 }
    val notes = if (ids.isEmpty()) listOfNotNull(candidates.firstOrNull { it.row.key == targetNote }) else candidates.toList()
    if (notes.isEmpty()) return emptyList()
    val wanted = ids.toSet()
    val span = PositionSpan(
        checkNotNull(notes.last().workPositionRange).firstInclusive,
        checkNotNull(notes.first().workPositionRange).lastInclusive,
    )
    val work = getFirstHistoryCommitsIn(span, HistoryProjectionScope.WorkItems, expectedRevertClock = head.revertClock)
    if (work.isEmpty()) return emptyList()
    var end = work.size
    return notes.mapNotNull { note ->
        val noteRange = checkNotNull(note.workPositionRange)
        while (end > 0 && work[end - 1].position > noteRange.lastInclusive) end--
        var first = end
        while (first > 0 && work[first - 1].position >= noteRange.firstInclusive) first--
        val noteRows = work.subList(first, end)
        end = first
        if (note.row.key != targetNote && noteRows.none { (it.commit as? ExpandableToolCommit)?.acpHistoryCallId() in wanted }) {
            return@mapNotNull null
        }
        val prevTime = if (note.row.key in notePrevBoundaryTimes) {
            notePrevBoundaryTimes[note.row.key]
        } else {
            noteRange.firstInclusive.previousPositionOrNull()?.let { prevEnd ->
                readHistoryDisplay(
                    PositionSpan(HistoryStartPosition, prevEnd),
                    HistoryProjectionScope.HistoryBoundaries,
                    limit = 1,
                    direction = CommitGroupPageDirection.Last,
                    expectedRevertClock = head.revertClock,
                ).lastOrNull()?.createdAt
            }
        }
        ExpandedProgressNote(note.row.key, noteRows.toWorkItems(prevTime))
    }
}

public actual fun elapsedBetween(previousTimestamp: Instant?, currentTimestamp: Instant?): Duration {
    val current = currentTimestamp?.takeIf { it != Instant.DISTANT_PAST } ?: return Duration.ZERO
    val previous = previousTimestamp?.takeIf { it != Instant.DISTANT_PAST } ?: return Duration.ZERO
    return (current - previous).takeIf { it >= Duration.ZERO && it.isFinite() } ?: Duration.ZERO
}

public actual suspend fun KodexAgentStorage.findTurnStartCommit(
    upperInclusive: Long, clock: RevertClock,
): IndexedAgentCommit? {
    if (upperInclusive <= 0L) return null
    val terminal = getLastCommitsIn(1L..upperInclusive, turnTerminals, 1, clock).lastOrNull()
    var start = terminal?.commitIndex ?: 1L
    while (start <= upperInclusive) {
        val page = getFirstCommitsIn(start..upperInclusive, setOf(CommitType.IndexEventSteer), HistoryPaging.PageSize, clock)
        page.firstOrNull { it.commit is StableUserMessage && (terminal == null || it.position > terminal.position) }?.let { return it }
        val end = page.lastOrNull()?.commitIndex ?: break
        if (end == upperInclusive) break
        start = end + 1
    }
    return null
}

internal val turnTerminals = setOf(CommitType.AssistantMessageFinal, CommitType.CompletedSuccess, CommitType.CompletedFailure)
