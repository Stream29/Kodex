package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import kotlin.time.Duration

private fun checkSize(size: Int) {
    require(size in 1..HistoryPaging.MaxSize) { "Invalid history window size: $size." }
}

private data class ResolvedTarget(
    val resolution: TargetResolution,
    val row: IndexedAgentCommit?,
)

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
    val end = head.headIndex
    val clock = head.revertClock
    var resolvedTarget: ResolvedTarget? = null
    var previousNote: Row? = null
    var expand: List<String> = emptyList()
    var after = 0L
    when (query) {
        is InitialWindow.Latest -> checkSize(query.size)
        is InitialWindow.Around -> {
            val expected = query.expectedClock
            if (expected != null && expected != clock) throw RevertClockMismatchException(expected, clock)
            checkSize(query.olderSize)
            checkSize(query.newerSize)
            checkSize(query.olderSize + query.newerSize)
            resolvedTarget = resolveTarget(head, query.target)
        }
        is WindowQuery.Older -> {
            checkSize(query.size)
            head.checkIndex(query.beforeInclusive)
        }
        is WindowQuery.Newer -> {
            checkSize(query.size)
            after = query.afterExclusive
            head.checkIndex(after, 0)
            previousNote = query.previousOpenProgressNote
            expand = query.expandCallIds
        }
        is WindowQuery.Tail -> {
            checkSize(query.size)
            after = query.newestLoaded ?: 0L
            head.checkIndex(after, 0)
            previousNote = query.previousOpenProgressNote
            expand = query.expandCallIds
        }
    }
    previousNote?.let { head.checkIndex(it.commitIndex) }
    require(expand.size == expand.toSet().size && expand.none { it.isBlank() }) { "Invalid expansion call IDs." }
    val endPos = if (end > 0L) HistoryPosition(end, Int.MAX_VALUE) else null
    val anchor = if (end > 0L) {
        getLastHistoryCommitsIn(1L..end, HistoryProjectionScope.OuterAnchors, 1, clock).lastOrNull()
    } else null
    val sealedThrough = anchor?.position
    val openSpanAll = endPos?.let { afterPositionUpTo(sealedThrough, it) }
    val openNote = if (openSpanAll != null) {
        getLastHistoryCommitsIn(openSpanAll, HistoryProjectionScope.ProgressNotes, 1, clock).lastOrNull()
    } else null
    val openPendingCount = knownPendingCount ?: if (end > 0L) {
        (getEffectivePendingCommitAt(end, clock)?.commit as? Snapshot.PendingTools)?.items?.size ?: 0
    } else 0
    val projection = WindowProjection(this, head, anchor, openNote, openSpanAll, openPendingCount)
    val prevNotePos = previousNote?.position
    val rewind = if (
        prevNotePos != null &&
        openNote != null &&
        (sealedThrough == null || prevNotePos > sealedThrough) &&
        prevNotePos.commitIndex <= after &&
        prevNotePos < openNote.position
    ) {
        prevNotePos.commitIndex
    } else null
    val start = if (after < end) after + 1 else null
    var targetExpandedAnchors: Set<HistoryPosition> = emptySet()
    val page = when (query) {
        is InitialWindow.Latest -> projection.scan(1L..end, query.size, backward = true)
        is InitialWindow.Around -> {
            val foundRow = resolvedTarget?.row
            if (foundRow == null) {
                projection.scan(1L..end, HistoryPaging.InitialLoadSize, backward = true)
            } else {
                val centerIndex = if (
                    foundRow.commit.isProgressNote &&
                    sealedThrough != null &&
                    foundRow.position <= sealedThrough
                ) {
                    val searchSpan = checkNotNull(afterPositionUpTo(foundRow.position, checkNotNull(endPos)))
                    val container = getFirstHistoryCommitsIn(
                        searchSpan,
                        HistoryProjectionScope.OuterAnchors,
                        limit = 1,
                        expectedRevertClock = clock,
                    ).first()
                    targetExpandedAnchors = setOf(container.position)
                    container.commitIndex
                } else {
                    foundRow.commitIndex
                }
                val older = projection.scan(1L..centerIndex, query.olderSize, backward = true)
                if (centerIndex == end) older else {
                    val newer = projection.scan((centerIndex + 1)..end, query.newerSize, backward = false)
                    older.withNewer(newer)
                }
            }
        }
        is WindowQuery.Older -> projection.scan(1L..query.beforeInclusive, query.size, backward = true)
        is WindowQuery.Tail -> projection.scan(
            (rewind ?: start)?.let { it..end } ?: LongRange.EMPTY, query.size, backward = true,
        )
        is WindowQuery.Newer -> {
            val overlap = rewind?.let { projection.scan(it..after, HistoryPaging.MaxSize, backward = true) }
            val newer = projection.scan(start?.let { it..end } ?: LongRange.EMPTY, query.size, backward = false)
            overlap?.withNewer(newer) ?: newer
        }
    }
    return WindowView(
        page.items,
        page.scanned,
        page.older,
        page.newer,
        projection.boundary(),
        resolvedTarget?.resolution,
        creationLinks(head, page.items),
        expandedGroups(head, page.items, expand, targetExpandedAnchors),
    )
}

private suspend fun KodexAgentStorage.resolveTarget(head: TimelineHead, target: Target): ResolvedTarget {
    when (target) {
        is Target.ByRow -> {
            val index = target.commitIndex
            val partIndex = target.partIndex
            require(index > 0 && (partIndex == null || partIndex >= 0)) { "Invalid target row." }
            if (index > head.headIndex) return ResolvedTarget(TargetResolution.NotFound, null)
            val rows = getFirstCommitsIn(index..index, CommitType.IndexCommitTypes, 1, head.revertClock)
            val row = rows.firstOrNull { partIndex == null || it.partIndex == partIndex }
                ?: return ResolvedTarget(TargetResolution.NotFound, null)
            return ResolvedTarget(TargetResolution.Found(row.key), row)
        }
        is Target.ByChild -> {
            val before = target.beforeRowExclusive?.takeIf { it.commitIndex <= head.headIndex }
            return when (val match = childPage(head, target.event, 0, before).match(target.childId, before)) {
                is ChildMatch.Matched -> ResolvedTarget(TargetResolution.Found(match.row.key), match.row)
                is ChildMatch.ScanBudgetReached -> ResolvedTarget(TargetResolution.ScanBudgetReached(match.resumeCursor), null)
                ChildMatch.NotFound -> ResolvedTarget(TargetResolution.NotFound, null)
            }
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
    private val anchor: IndexedAgentCommit?,
    private val openNote: IndexedAgentCommit?,
    private val openSpanAll: PositionSpan?,
    private val openPendingCount: Int,
) {
    private val clock = head.revertClock
    private val sealedThrough = anchor?.position
    private val headEnd = if (head.headIndex > 0L) HistoryPosition(head.headIndex, Int.MAX_VALUE) else null
    private var openSummaryComputed = false
    private var openSummary: ProgressNoteSummary? = null
    private var openWorkGroupSummary: OpenWorkGroupSummary? = null
    private var cachedFirstOpenNote: IndexedAgentCommit? = null

    suspend fun boundary(): Boundary {
        if (!openSummaryComputed && (openSpanAll != null || openNote != null)) {
            summarize(emptyList(), emptyList())
        }
        return Boundary(
            sealedThrough = sealedThrough,
            openProgressNote = openNote?.key,
            openProgressNoteSummary = openSummary,
            openWorkGroupSummary = openWorkGroupSummary,
            openPendingCount = openPendingCount,
        )
    }

    private suspend fun firstOpenNote(): IndexedAgentCommit {
        cachedFirstOpenNote?.let { return it }
        val target = checkNotNull(openNote)
        val span = checkNotNull(afterPositionUpTo(sealedThrough, target.position))
        val first = storage.getFirstHistoryCommitsIn(
            span,
            HistoryProjectionScope.ProgressNotes,
            limit = 1,
            expectedRevertClock = clock,
        ).first()
        cachedFirstOpenNote = first
        return first
    }

    private suspend fun summarize(
        anchorRanges: List<PositionSpan>,
        noteSpans: List<ProgressNoteSpan>,
    ): List<WorkIntervalSummary> {
        val ranges = anchorRanges + noteSpans.mapNotNull { it.interval }
        val needOpenSummaries = !openSummaryComputed
        val openGroupSpan = if (needOpenSummaries) openSpanAll else null
        val openNoteSpan = if (needOpenSummaries) {
            openNote?.let { note -> headEnd?.let { end -> afterPositionUpTo(note.position, end) } }
        } else null
        val extra = buildList {
            if (openGroupSpan != null) add(openGroupSpan)
            if (openNoteSpan != null) add(openNoteSpan)
        }
        val all = ranges + extra
        val summaries = if (all.isEmpty()) emptyList() else storage.summarizeWorkIntervals(all, expectedRevertClock = clock)
        if (needOpenSummaries) {
            var extraIndex = ranges.size
            if (openGroupSpan != null) {
                val summary = summaries[extraIndex++]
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
            if (openNote != null) {
                val summary = if (openNoteSpan != null) summaries[extraIndex] else null
                openSummary = ProgressNoteSummary(
                    openNote.key,
                    summary?.itemCount ?: 0,
                    elapsedBetween(openNote.createdAt, summary?.lastCreatedAt),
                )
            }
            openSummaryComputed = true
        }
        return summaries.take(ranges.size)
    }

    suspend fun scan(range: LongRange, size: Int, backward: Boolean): Page {
        if (range.isEmpty()) return Page(emptyList(), null)
        val limit = size + 1
        val rangeSpan = PositionSpan.ofCommits(range.first, range.last)
        suspend fun readScoped(part: PositionSpan?, scope: HistoryProjectionScope): List<IndexedAgentCommit> = when {
            part == null -> emptyList()
            backward -> storage.getLastHistoryCommitsIn(part, scope, limit, clock)
            else -> storage.getFirstHistoryCommitsIn(part, scope, limit, clock)
        }
        val openRegion = afterPositionUpTo(sealedThrough, rangeSpan.lastInclusive)?.let { span ->
            positionSpanOrNull(maxOf(span.firstInclusive, rangeSpan.firstInclusive), rangeSpan.lastInclusive)
        }
        val rows = buildList {
            addAll(readScoped(rangeSpan, HistoryProjectionScope.OuterAnchors))
            if (openRegion != null) {
                if (openNote == null || openRegion.firstInclusive > openNote.position) {
                    addAll(readScoped(openRegion, HistoryProjectionScope.WorkItems))
                } else {
                    val firstNote = firstOpenNote()
                    val leadingEnd = firstNote.position.previousPositionOrNull()?.let { minOf(it, openRegion.lastInclusive) }
                    val leadingSpan = leadingEnd?.let { positionSpanOrNull(openRegion.firstInclusive, it) }
                    addAll(readScoped(leadingSpan, HistoryProjectionScope.WorkItems))
                    val notesEnd = minOf(openNote.position, openRegion.lastInclusive)
                    val notesSpan = positionSpanOrNull(openRegion.firstInclusive, notesEnd)
                    addAll(readScoped(notesSpan, HistoryProjectionScope.ProgressNotes))
                    val trailingSpan = afterPositionUpTo(openNote.position, openRegion.lastInclusive)?.let { span ->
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
            else -> storage.getLastHistoryCommitsIn(1L until firstKey, HistoryProjectionScope.OuterAnchors, 1, clock).lastOrNull()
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
            orderedRowsByKey.getValue(index).filter { it.commit.isProgressNote }
        }
        val foldedNotesInput = if (openNote == null) emptyList() else notes.filter { it.position < openNote.position }
        val noteSpans = if (openNote == null || foldedNotesInput.isEmpty()) emptyList() else {
            val nextAfterLast = if (notes.last().position == openNote.position) {
                openNote.position
            } else {
                val searchSpan = checkNotNull(afterPositionUpTo(foldedNotesInput.last().position, openNote.position))
                storage.getFirstHistoryCommitsIn(
                    searchSpan,
                    HistoryProjectionScope.ProgressNotes,
                    limit = 1,
                    expectedRevertClock = clock,
                ).first().position
            }
            val endInclusive = checkNotNull(nextAfterLast.previousPositionOrNull())
            progressNoteSpans(foldedNotesInput, endInclusive)
        }
        val allSummaries = summarize(anchorRequests.map { it.second }, noteSpans)
        val workSummaries = anchorRequests.indices.associate { idx ->
            anchorRequests[idx].first to allSummaries[idx]
        }
        val foldedNotes = noteSpans.toProgressNoteRows(allSummaries.drop(anchorRequests.size)).associateBy { it.row.key }
        val precedingNote = openNote?.takeIf { it.commitIndex < firstKey }
        val previousWorkAfter = precedingNote?.position ?: sealedThrough
        val previousWorkEnd = if (firstKey > 1L) HistoryPosition(firstKey - 1L, Int.MAX_VALUE) else null
        val previousWorkSpan = previousWorkEnd?.let { afterPositionUpTo(previousWorkAfter, it) }
        val needsPreviousWork = previousWorkSpan != null &&
            orderedRowsByKey.getValue(firstKey).any { it.commit.commitType in CommitType.WorkCommitTypes }
        val previousWork = if (needsPreviousWork) {
            storage.getLastHistoryCommitsIn(previousWorkSpan, HistoryProjectionScope.WorkItems, 1, clock).lastOrNull()
        } else null
        var indexTime = previous?.createdAt
        var workTime = previousWork?.createdAt ?: precedingNote?.createdAt ?: anchor?.createdAt
        var user = previous?.takeIf { it.commit is StableUserMessage }?.createdAt
        var knownStart = previous == null || previous.commit.commitType == CommitType.AssistantMessageFinal
        val result = buildList<UnitRow> {
            for (index in keys) {
                for (row in orderedRowsByKey.getValue(index)) {
                    val folded = foldedNotes[row.key]
                    if (folded != null) {
                        add(folded)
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
                            if (event is StableUserMessage && user == null) user = row.createdAt
                            val duration = if (event.commitType == CommitType.AssistantMessageFinal) {
                                val startTime = if (knownStart) user else storage.findTurnStartCommit(index - 1, clock)?.createdAt ?: user
                                user = null
                                knownStart = true
                                startTime?.let { elapsedBetween(it, row.createdAt) }
                            } else null
                            add(UnitRow.Stable(row, elapsedBetween(indexTime, row.createdAt), duration))
                            indexTime = row.createdAt
                            if (row.position == sealedThrough) {
                                workTime = row.createdAt
                            }
                        }
                        event.isProgressNote -> {
                            add(UnitRow.Stable(row, Duration.ZERO, null))
                            workTime = row.createdAt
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
