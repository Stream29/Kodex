package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SubagentHistoryCommit
import kotlin.time.Instant

private fun checkSize(size: Int) {
    require(size in 1..HistoryPaging.MaxSize) { "Invalid history window size: $size." }
}

private fun ChildMatch.toTargetResolution(): TargetResolution = when (this) {
    is ChildMatch.Matched -> TargetResolution.Found(row.key)
    is ChildMatch.ScanBudgetReached -> TargetResolution.ScanBudgetReached(resumeCursor)
    ChildMatch.NotFound -> TargetResolution.NotFound
}

private suspend fun KodexAgentStorage.validateAndResolveAround(
    query: InitialWindow.Around,
    head: TimelineHead,
): ChildMatch {
    val expected = query.expectedClock
    if (expected != null && expected != head.revertClock) throw RevertClockMismatchException(expected, head.revertClock)
    checkSize(query.olderSize)
    checkSize(query.newerSize)
    checkSize(query.olderSize + query.newerSize)
    return resolveTarget(head, query.target)
}

internal suspend fun KodexAgentStorage.readNavigationAround(
    query: InitialWindow.Around,
    currentHead: TimelineHead,
): AgentHistoryResult {
    currentHead.requireHistoryBoundary(currentHead)
    val match = validateAndResolveAround(query, currentHead)
    if (match is ChildMatch.ScanBudgetReached) {
        return AgentHistoryResult.NoWindow(currentHead, match.resumeCursor)
    }
    if (match is ChildMatch.NotFound && query.target.exactAnchor) {
        return AgentHistoryResult.NoWindow(currentHead, resumeCursor = null)
    }
    val window = projectHistoryWindow(
        query = query,
        head = currentHead,
        knownPendingCount = null,
        resolvedTarget = match,
        expand = emptyList(),
        after = 0L,
    )
    return AgentHistoryResult.Window(currentHead, window, lastStreamInvalidatingIndex(currentHead))
}

public actual suspend fun KodexAgentStorage.readHistoryWindow(
    query: WindowQuery,
    currentHead: TimelineHead,
    knownPendingCount: Int?,
): WindowView {
    require(knownPendingCount == null || knownPendingCount >= 0) {
        "Invalid known pending count: $knownPendingCount."
    }
    val head = query.atHead ?: currentHead
    currentHead.requireHistoryBoundary(head)
    var resolvedTarget: ChildMatch? = null
    var expand: List<String> = emptyList()
    var after = 0L
    when (query) {
        is InitialWindow.Latest -> checkSize(query.size)
        is InitialWindow.Around -> resolvedTarget = validateAndResolveAround(query, head)
        is WindowQuery.Older -> {
            checkSize(query.size)
            head.checkIndex(query.beforeInclusive)
        }
        is WindowQuery.Newer -> {
            checkSize(query.size)
            after = query.afterExclusive
            head.checkIndex(after, 0)
            expand = query.expandCallIds
        }
        is WindowQuery.Tail -> {
            checkSize(query.size)
            after = query.newestLoaded ?: 0L
            head.checkIndex(after, 0)
            expand = query.expandCallIds
        }
    }
    require(expand.size == expand.toSet().size && expand.none { it.isBlank() }) { "Invalid expansion call IDs." }
    return projectHistoryWindow(query, head, knownPendingCount, resolvedTarget, expand, after)
}

private suspend fun KodexAgentStorage.projectHistoryWindow(
    query: WindowQuery,
    head: TimelineHead,
    knownPendingCount: Int?,
    resolvedTarget: ChildMatch?,
    expand: List<String>,
    after: Long,
): WindowView {
    val end = head.headIndex
    val clock = head.revertClock
    val endPos = if (end > 0L) HistoryPosition(end, Int.MAX_VALUE) else null
    val anchor = if (end > 0L) {
        readHistoryDisplay(
            PositionSpan.ofCommits(1L, end), HistoryProjectionScope.OuterAnchors, 1, CommitGroupPageDirection.Last, clock,
        ).lastOrNull()
    } else null
    val sealedThrough = anchor?.position
    val openSpanAll = endPos?.let { afterPositionUpTo(sealedThrough, it) }
    val lastOpenNote = if (openSpanAll != null) {
        getLastHistoryCommitsIn(openSpanAll, HistoryProjectionScope.ProgressNotes, 1, clock).lastOrNull()
    } else null
    val openPendingCount = knownPendingCount ?: if (end > 0L) {
        (getEffectivePendingCommitAt(end, clock)?.commit as? Snapshot.PendingTools)?.items?.size ?: 0
    } else 0
    val projection = WindowProjection(this, head, anchor, lastOpenNote, openSpanAll, openPendingCount)
    val start = if (after < end) after + 1 else null
    var targetAnchor: HistoryPosition? = null
    var targetNote: Row? = null
    val page = when (query) {
        is InitialWindow.Latest -> projection.scan(1L..end, query.size, backward = true)
        is InitialWindow.Around -> {
            val foundRow = (resolvedTarget as? ChildMatch.Matched)?.row
            if (foundRow == null) {
                projection.scan(1L..end, HistoryPaging.InitialLoadSize, backward = true)
            } else {
                suspend fun successor(row: HistoryDisplayRow, scope: HistoryProjectionScope): HistoryDisplayRow? {
                    val span = afterPositionUpTo(row.position, checkNotNull(endPos)) ?: return null
                    return readHistoryDisplay(span, scope, 1, CommitGroupPageDirection.First, clock).firstOrNull()
                }
                // Center the page on the visible ancestor, but keep the original row as the scroll target.
                var center: HistoryDisplayRow = foundRow
                if (foundRow.commit is SubagentHistoryCommit) {
                    successor(foundRow, HistoryProjectionScope.HistoryBoundaries)?.let { boundary ->
                        center = boundary
                        if (boundary.commit.isProgressNote) targetNote = boundary.key else targetAnchor = boundary.position
                    }
                }
                if (center.commit.isProgressNote && sealedThrough != null && center.position <= sealedThrough) {
                    center = checkNotNull(successor(center, HistoryProjectionScope.OuterAnchors))
                    targetAnchor = center.position
                }
                val centerIndex = center.commitIndex
                val older = projection.scan(1L..centerIndex, query.olderSize, backward = true)
                if (centerIndex == end) older else {
                    val newer = projection.scan((centerIndex + 1)..end, query.newerSize, backward = false)
                    older.withNewer(newer)
                }
            }
        }
        is WindowQuery.Older -> projection.scan(1L..query.beforeInclusive, query.size, backward = true)
        is WindowQuery.Tail -> projection.scan(start?.let { it..end } ?: LongRange.EMPTY, query.size, backward = true)
        is WindowQuery.Newer -> projection.scan(start?.let { it..end } ?: LongRange.EMPTY, query.size, backward = false)
    }
    return WindowView(
        page.items,
        page.scanned,
        page.older,
        page.newer,
        projection.boundary(),
        resolvedTarget?.toTargetResolution(),
        expandedGroups(head, page.items, expand, targetAnchor, targetNote),
        expandedTopLevelProgressNotes(head, page.items, expand, projection.notePrevBoundaryTimes, targetNote),
    )
}

private suspend fun KodexAgentStorage.resolveTarget(head: TimelineHead, target: Target): ChildMatch {
    when (target) {
        is Target.ByRow -> {
            val index = target.commitIndex
            val partIndex = target.partIndex
            require(index > 0 && (partIndex == null || partIndex >= 0)) { "Invalid target row." }
            if (index > head.headIndex) return ChildMatch.NotFound
            val rows = readHistoryIndexDisplay(Span(index, index), 1, CommitGroupPageDirection.First, head.revertClock)
            val row = rows.firstOrNull { partIndex == null || it.partIndex == partIndex }
                ?: return ChildMatch.NotFound
            return ChildMatch.Matched(row)
        }
        is Target.ByChild -> {
            val before = target.beforeRowExclusive?.takeIf { it.commitIndex <= head.headIndex }
            return childPage(head, target.childId, target.event, 0, before).toChildMatch()
        }
    }
}

private data class Page(
    val items: List<UnitRow>,
    val scanned: Span?,
    val older: PageContinuation = PageContinuation.Exhausted,
    val newer: PageContinuation = PageContinuation.Exhausted,
) {
    fun withNewer(page: Page): Page {
        val first = scanned?.firstInclusive ?: page.scanned?.firstInclusive
        val last = page.scanned?.lastInclusive ?: scanned?.lastInclusive
        val range = if (first == null || last == null) null else Span(first, last)
        return Page(page.items + items, range, older, page.newer)
    }
}

private class WindowProjection(
    private val storage: KodexAgentStorage,
    private val head: TimelineHead,
    private val anchor: HistoryDisplayRow?,
    private val lastOpenNote: IndexedAgentCommit?,
    private val openSpanAll: PositionSpan?,
    private val openPendingCount: Int,
) {
    private val clock = head.revertClock
    private val sealedThrough = anchor?.position
    private var openSummaryComputed = false
    private var openWorkGroupSummary: OpenWorkGroupSummary? = null
    val notePrevBoundaryTimes: MutableMap<Row, Instant?> = mutableMapOf()

    suspend fun boundary(): Boundary {
        if (!openSummaryComputed && openSpanAll != null) {
            summarize(emptyList(), emptyList())
        }
        return Boundary(
            sealedThrough = sealedThrough,
            openWorkGroupSummary = openWorkGroupSummary,
            openPendingCount = openPendingCount,
        )
    }

    private suspend fun summarize(
        anchorRanges: List<PositionSpan>,
        noteSpans: List<ProgressNoteSpan>,
    ): List<WorkIntervalSummary> {
        val ranges = anchorRanges + noteSpans.mapNotNull { it.interval }
        val needOpenSummary = !openSummaryComputed && openSpanAll != null
        val all = if (needOpenSummary) ranges + checkNotNull(openSpanAll) else ranges
        val summaries = if (all.isEmpty()) emptyList() else storage.summarizeWorkIntervals(all, expectedRevertClock = clock)
        if (!openSummaryComputed) {
            if (needOpenSummary) {
                val summary = summaries[ranges.size]
                val firstPos = summary.firstPosition
                val lastPos = summary.lastPosition
                openWorkGroupSummary = if (
                    (summary.itemCount > 0 || summary.progressNoteCount > 0) &&
                    firstPos != null &&
                    lastPos != null
                ) {
                    OpenWorkGroupSummary(
                        positionRange = PositionSpan(firstPos, lastPos),
                        itemCount = summary.itemCount,
                        progressNoteCount = summary.progressNoteCount,
                        elapsed = elapsedBetween(anchor?.createdAt, summary.lastCreatedAt),
                    )
                } else null
            }
            openSummaryComputed = true
        }
        return summaries.take(ranges.size)
    }

    suspend fun scan(range: LongRange, size: Int, backward: Boolean): Page {
        if (range.isEmpty()) return Page(emptyList(), null)
        val limit = size + 1
        val rangeSpan = PositionSpan.ofCommits(range.first, range.last)
        val direction = if (backward) CommitGroupPageDirection.Last else CommitGroupPageDirection.First
        suspend fun readScoped(part: PositionSpan?, scope: HistoryProjectionScope): List<HistoryDisplayRow> =
            if (part == null) emptyList() else storage.readHistoryDisplay(part, scope, limit, direction, clock)
        val openRegion = afterPositionUpTo(sealedThrough, rangeSpan.lastInclusive)?.let { span ->
            positionSpanOrNull(maxOf(span.firstInclusive, rangeSpan.firstInclusive), rangeSpan.lastInclusive)
        }
        val rows = buildList {
            addAll(readScoped(rangeSpan, HistoryProjectionScope.OuterAnchors))
            if (openRegion != null) {
                if (lastOpenNote == null) {
                    addAll(readScoped(openRegion, HistoryProjectionScope.WorkItems))
                } else {
                    val notesEnd = minOf(lastOpenNote.position, openRegion.lastInclusive)
                    val notesSpan = positionSpanOrNull(openRegion.firstInclusive, notesEnd)
                    addAll(readScoped(notesSpan, HistoryProjectionScope.ProgressNotes))
                    val trailingSpan = afterPositionUpTo(lastOpenNote.position, openRegion.lastInclusive)?.let { span ->
                        positionSpanOrNull(maxOf(span.firstInclusive, openRegion.firstInclusive), openRegion.lastInclusive)
                    }
                    addAll(readScoped(trailingSpan, HistoryProjectionScope.WorkItems))
                }
            }
        }
        val grouped = rows.groupBy { it.commitIndex }
        val all = grouped.keys.sorted()
        if (all.isEmpty()) return Page(emptyList(), Span(range.first, range.last))
        val keys = if (backward) all.takeLast(size) else all.take(size)
        val extra = keys.size < all.size
        val first = if (extra && backward) all[all.lastIndex - size] + 1 else range.first
        val last = if (extra && !backward) all[size] - 1 else range.last
        val firstKey = keys.first()
        val previous = when {
            anchor == null || firstKey <= 1L -> null
            firstKey > anchor.commitIndex -> anchor
            else -> storage.readHistoryDisplay(
                PositionSpan.ofCommits(1L, firstKey - 1), HistoryProjectionScope.OuterAnchors,
                1, CommitGroupPageDirection.Last, clock,
            ).lastOrNull()
        }
        val orderedRowsByKey = keys.associateWith { index ->
            grouped.getValue(index).sortedBy { it.partIndex }
        }
        val anchorRows = keys.flatMap { index ->
            orderedRowsByKey.getValue(index).filter { it.commit.isOuterAnchor }
        }
        var previousAnchorPos = previous?.position
        val anchorRequests = mutableListOf<Pair<HistoryPosition, PositionSpan>>()
        for (anchorRow in anchorRows) {
            val interval = strictBetween(previousAnchorPos, anchorRow.position)
            if (interval != null) {
                anchorRequests += anchorRow.position to interval
            }
            previousAnchorPos = anchorRow.position
        }
        val notes = keys.flatMap { index ->
            orderedRowsByKey.getValue(index).mapNotNull { row ->
                val note = row.commit
                if (!note.isProgressNote) return@mapNotNull null
                check(note is IndexEvent.NoSteer.ProgressNote)
                IndexedAgentCommit(row.commitIndex, note, row.createdAt, row.partIndex)
            }
        }
        val noteSpans = if (notes.isEmpty()) emptyList() else {
            val precedingSpan = strictBetween(sealedThrough, notes.first().position)
            val prevNote = if (precedingSpan != null) {
                storage.getLastHistoryCommitsIn(
                    precedingSpan,
                    HistoryProjectionScope.ProgressNotes,
                    limit = 1,
                    expectedRevertClock = clock,
                ).lastOrNull()
            } else null
            progressNoteSpans(
                notes = notes,
                startBoundaryPos = prevNote?.position ?: sealedThrough,
                startBoundaryTime = prevNote?.createdAt ?: anchor?.createdAt,
            ).also { spans ->
                for (span in spans) {
                    notePrevBoundaryTimes[span.row.key] = span.prevBoundaryTime
                }
            }
        }
        val allSummaries = summarize(anchorRequests.map { it.second }, noteSpans)
        val workSummaries = anchorRequests.indices.associate { idx ->
            anchorRequests[idx].first to allSummaries[idx]
        }
        val foldedNotes = noteSpans.toProgressNoteRows(allSummaries.drop(anchorRequests.size)).associateBy { it.row.key }
        val precedingNote = lastOpenNote?.takeIf { it.commitIndex < firstKey }
        val previousWorkAfter = precedingNote?.position ?: sealedThrough
        val previousWorkEnd = if (firstKey > 1L) HistoryPosition(firstKey - 1L, Int.MAX_VALUE) else null
        val previousWorkSpan = previousWorkEnd?.let { afterPositionUpTo(previousWorkAfter, it) }
        val needsPreviousWork = previousWorkSpan != null &&
            orderedRowsByKey.getValue(firstKey).any { HistoryProjectionScope.WorkItems.matchesDisplay(it.commit) }
        val previousWork = if (needsPreviousWork) {
            storage.getLastHistoryCommitsIn(previousWorkSpan, HistoryProjectionScope.WorkItems, 1, clock).lastOrNull()
        } else null
        var indexTime = previous?.createdAt
        var workTime = previousWork?.createdAt ?: precedingNote?.createdAt ?: anchor?.createdAt
        val lastFinalKey = keys.lastOrNull { index ->
            orderedRowsByKey.getValue(index).any { it.commit is AssistantMessage.Final }
        }
        val hiddenTerminals = if (lastFinalKey != null) turnTerminals - CommitType.AssistantMessageFinal else emptySet()
        var turnStart = if (lastFinalKey != null && previous != null && previous.commit !is AssistantMessage.Final) {
            storage.findTurnStartCommit(firstKey - 1, clock)?.createdAt
        } else null
        var terminalBatch: List<IndexedAgentCommit> = emptyList()
        var terminalCursor = 0
        var nextTerminalStart = if (lastFinalKey != null) firstKey else Long.MAX_VALUE
        var terminalsExhausted = lastFinalKey == null

        suspend fun consumeTerminalsBefore(position: HistoryPosition) {
            while (true) {
                if (terminalCursor >= terminalBatch.size) {
                    terminalBatch = emptyList()
                    terminalCursor = 0
                    if (terminalsExhausted || lastFinalKey == null || nextTerminalStart > lastFinalKey) {
                        terminalsExhausted = true
                        return
                    }
                    if (nextTerminalStart > position.commitIndex) return
                    val batch = storage.getFirstCommitsIn(
                        nextTerminalStart..lastFinalKey,
                        hiddenTerminals,
                        HistoryPaging.PageSize,
                        clock,
                    )
                    if (batch.isEmpty()) {
                        terminalsExhausted = true
                        return
                    }
                    var groupCount = 0
                    var lastGroup = -1L
                    for (item in batch) {
                        if (item.commitIndex != lastGroup) {
                            groupCount++
                            lastGroup = item.commitIndex
                        }
                    }
                    if (groupCount == HistoryPaging.PageSize && lastGroup < lastFinalKey) {
                        nextTerminalStart = lastGroup + 1
                    } else {
                        terminalsExhausted = true
                    }
                    terminalBatch = batch
                }
                if (terminalBatch[terminalCursor].position >= position) return
                turnStart = null
                terminalCursor++
            }
        }
        val result = buildList<UnitRow> {
            for (index in keys) {
                for (row in orderedRowsByKey.getValue(index)) {
                    val folded = foldedNotes[row.key]
                    if (folded != null) {
                        add(folded)
                        workTime = row.createdAt
                        continue
                    }
                    val event = row.commit
                    when {
                        event.isOuterAnchor -> {
                            val summary = workSummaries[row.position]
                            val startPos = summary?.firstPosition
                            val endPos = summary?.lastPosition
                            if (summary != null && startPos != null && endPos != null) {
                                add(
                                    UnitRow.WorkGroup(
                                        positionRange = PositionSpan(startPos, endPos),
                                        itemCount = summary.itemCount,
                                        elapsed = elapsedBetween(indexTime, summary.lastCreatedAt),
                                        anchorPosition = row.position,
                                        progressNoteCount = summary.progressNoteCount,
                                    ),
                                )
                                indexTime = summary.lastCreatedAt
                            }
                            val duration = if (lastFinalKey != null && index <= lastFinalKey) {
                                when (event) {
                                    is StableUserMessage -> {
                                        consumeTerminalsBefore(row.position)
                                        if (turnStart == null) turnStart = row.createdAt
                                        null
                                    }
                                    is AssistantMessage.Final -> {
                                        consumeTerminalsBefore(row.position)
                                        val elapsed = turnStart?.let { elapsedBetween(it, row.createdAt) }
                                        turnStart = null
                                        elapsed
                                    }
                                    else -> null
                                }
                            } else null
                            add(UnitRow.Stable(row, elapsedBetween(indexTime, row.createdAt), duration))
                            indexTime = row.createdAt
                            if (row.position == sealedThrough) {
                                workTime = row.createdAt
                            }
                        }
                        else -> {
                            add(UnitRow.Stable(row, elapsedBetween(workTime, row.createdAt), null))
                            workTime = row.createdAt
                        }
                    }
                }
            }
        }
        return Page(
            result.asReversed(),
            Span(first, last),
            older = if (extra && backward) PageContinuation.MoreVisible(first - 1) else PageContinuation.Exhausted,
            newer = if (extra && !backward) PageContinuation.MoreVisible(last) else PageContinuation.Exhausted,
        )
    }
}
