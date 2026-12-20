package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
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
    query: WindowQuery, currentHead: TimelineHead,
): WindowView {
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
    val anchor = if (end > 0L) {
        getLastHistoryCommitsIn(1L..end, HistoryProjectionScope.OuterAnchors, 1, clock).lastOrNull()
    } else null
    val sealedThrough = anchor?.commitIndex ?: 0L
    val openNote = if (sealedThrough < end) {
        getLastHistoryCommitsIn((sealedThrough + 1)..end, HistoryProjectionScope.ProgressNotes, 1, clock).lastOrNull()
    } else null
    val projection = WindowProjection(this, head, anchor, openNote)
    val prevNote = previousNote
    val rewind = if (
        prevNote != null &&
        openNote != null &&
        prevNote.commitIndex > sealedThrough &&
        prevNote.commitIndex <= after &&
        (prevNote.commitIndex < openNote.commitIndex ||
            (prevNote.commitIndex == openNote.commitIndex && prevNote.partIndex < openNote.partIndex))
    ) {
        prevNote.commitIndex
    } else null
    val start = if (after < end) after + 1 else null
    var targetExpandedAnchors: Set<Long> = emptySet()
    val page = when (query) {
        is InitialWindow.Latest -> projection.scan(1L..end, query.size, backward = true)
        is InitialWindow.Around -> {
            val foundRow = resolvedTarget?.row
            if (foundRow == null) {
                projection.scan(1L..end, HistoryPaging.InitialLoadSize, backward = true)
            } else {
                val centerIndex = if (foundRow.commit.isProgressNote && foundRow.commitIndex <= sealedThrough) {
                    val container = getFirstHistoryCommitsIn(
                        foundRow.commitIndex..end,
                        HistoryProjectionScope.OuterAnchors,
                        limit = 1,
                        expectedRevertClock = clock,
                    ).first()
                    targetExpandedAnchors = setOf(container.commitIndex)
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
) {
    private val clock = head.revertClock
    private val sealedThrough = anchor?.commitIndex ?: 0L
    private var openSummary: ProgressNoteSummary? = null
    private var cachedFirstOpenNote: IndexedAgentCommit? = null

    suspend fun boundary(): Boundary {
        if (openNote != null && openSummary == null) summarize(emptyList(), emptyList())
        return Boundary(sealedThrough, openNote?.key, openSummary)
    }

    private suspend fun firstOpenNote(): IndexedAgentCommit {
        cachedFirstOpenNote?.let { return it }
        val target = checkNotNull(openNote)
        val first = storage.getFirstHistoryCommitsIn(
            (sealedThrough + 1)..target.commitIndex,
            HistoryProjectionScope.ProgressNotes,
            limit = 1,
            expectedRevertClock = clock,
        ).first()
        cachedFirstOpenNote = first
        return first
    }

    private suspend fun summarize(
        anchorRanges: List<WorkIntervalRange>,
        noteSpans: List<ProgressNoteSpan>,
    ): List<WorkIntervalSummary> {
        val ranges = anchorRanges + noteSpans.mapNotNull { it.interval }
        val open = openNote?.takeIf { openSummary == null && it.commitIndex < head.headIndex }
            ?.let { WorkIntervalRange(it.commitIndex + 1, head.headIndex) }
        val all = ranges + listOfNotNull(open)
        val summaries = if (all.isEmpty()) emptyList() else storage.summarizeWorkIntervals(all)
        if (openNote != null && openSummary == null) {
            val summary = if (open != null) summaries[ranges.size] else null
            openSummary = ProgressNoteSummary(
                openNote.key,
                summary?.itemCount ?: 0,
                elapsedBetween(openNote.createdAt, summary?.lastCreatedAt),
            )
        }
        return summaries.take(ranges.size)
    }

    suspend fun scan(range: LongRange, size: Int, backward: Boolean): Page {
        if (range.isEmpty()) return Page(emptyList(), null)
        val limit = size + 1
        suspend fun readWork(part: LongRange): List<IndexedAgentCommit> = when {
            part.isEmpty() -> emptyList()
            backward -> storage.getLastCommitsIn(part, CommitType.WorkCommitTypes, limit, clock)
            else -> storage.getFirstCommitsIn(part, CommitType.WorkCommitTypes, limit, clock)
        }
        suspend fun readScoped(part: LongRange, scope: HistoryProjectionScope): List<IndexedAgentCommit> = when {
            part.isEmpty() -> emptyList()
            backward -> storage.getLastHistoryCommitsIn(part, scope, limit, clock)
            else -> storage.getFirstHistoryCommitsIn(part, scope, limit, clock)
        }
        val rows = buildList {
            addAll(readScoped(range, HistoryProjectionScope.OuterAnchors))
            val openStart = if (sealedThrough < range.last) maxOf(sealedThrough + 1, range.first) else null
            if (openStart != null && openStart <= range.last) {
                if (openNote == null || openStart > openNote.commitIndex) {
                    addAll(readWork(openStart..range.last))
                } else {
                    val firstNote = firstOpenNote()
                    val leadingEnd = minOf(firstNote.commitIndex - 1, range.last)
                    if (openStart <= leadingEnd) addAll(readWork(openStart..leadingEnd))
                    val notesEnd = minOf(openNote.commitIndex, range.last)
                    if (openStart <= notesEnd) addAll(readScoped(openStart..notesEnd, HistoryProjectionScope.ProgressNotes))
                    if (openNote.commitIndex < range.last) {
                        addAll(readWork((openNote.commitIndex + 1)..range.last))
                    }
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
            firstKey > sealedThrough -> anchor
            firstKey <= 1L -> null
            else -> storage.getLastHistoryCommitsIn(1L until firstKey, HistoryProjectionScope.OuterAnchors, 1, clock).lastOrNull()
        }
        val anchors = keys.filter { index -> grouped.getValue(index).any { it.commit.isOuterAnchor } }
        var from = previous?.commitIndex ?: 0L
        val anchorRanges = anchors.map { index ->
            val rangeToAnchor = WorkIntervalRange(from + 1, index)
            from = index
            rangeToAnchor
        }
        val notes = keys.flatMap { index ->
            grouped.getValue(index).sortedBy { it.partIndex }.filter { it.commit.isProgressNote }
        }
        val noteSpans = if (openNote == null || notes.isEmpty()) emptyList() else {
            val end = if (notes.last().commitIndex < openNote.commitIndex) {
                storage.getFirstHistoryCommitsIn(
                    (notes.last().commitIndex + 1)..openNote.commitIndex,
                    HistoryProjectionScope.ProgressNotes,
                    limit = 1,
                    expectedRevertClock = clock,
                ).first().commitIndex - 1
            } else openNote.commitIndex
            progressNoteSpans(notes, end).filter { it.row.position < openNote.position }
        }
        val allSummaries = summarize(anchorRanges, noteSpans)
        val workSummaries = anchors.zip(allSummaries).toMap()
        val foldedNotes = noteSpans.toProgressNoteRows(allSummaries.drop(anchors.size)).associateBy { it.row.key }
        val precedingNote = openNote?.takeIf { it.commitIndex < firstKey }
        val previousWorkStart = when {
            precedingNote != null -> precedingNote.commitIndex + 1
            sealedThrough < firstKey -> sealedThrough + 1
            else -> null
        }
        val previousWorkRange = if (previousWorkStart != null && previousWorkStart < firstKey) {
            previousWorkStart until firstKey
        } else LongRange.EMPTY
        val needsPreviousWork = !previousWorkRange.isEmpty() &&
            grouped.getValue(firstKey).any { it.commit.commitType in CommitType.WorkCommitTypes }
        val previousWork = if (needsPreviousWork) {
            storage.getLastCommitsIn(previousWorkRange, CommitType.WorkCommitTypes, 1, clock).lastOrNull()
        } else null
        var indexTime = previous?.createdAt
        var workTime = previousWork?.createdAt ?: precedingNote?.createdAt ?: anchor?.createdAt
        var user = previous?.takeIf { it.commit is StableUserMessage }?.createdAt
        var knownStart = previous == null || previous.commit.commitType == CommitType.AssistantMessageFinal
        val result = buildList<UnitRow> {
            for (index in keys) {
                val summary = workSummaries[index]
                val start = summary?.firstIndex
                val end = summary?.lastIndex
                if (summary != null && start != null && end != null) {
                    add(
                        UnitRow.WorkGroup(
                            Span(start, end),
                            summary.itemCount,
                            elapsedBetween(indexTime, summary.lastCreatedAt),
                            index,
                            summary.progressNoteCount,
                        ),
                    )
                    indexTime = summary.lastCreatedAt
                }
                for (row in grouped.getValue(index).sortedBy { it.partIndex }) {
                    val folded = foldedNotes[row.key]
                    if (folded != null) {
                        add(folded)
                        continue
                    }
                    val event = row.commit
                    when {
                        event.isOuterAnchor -> {
                            if (event is StableUserMessage && user == null) user = row.createdAt
                            val duration = if (event.commitType == CommitType.AssistantMessageFinal) {
                                val startTime = if (knownStart) user else storage.findTurnStartCommit(index - 1, clock)?.createdAt ?: user
                                user = null
                                knownStart = true
                                startTime?.let { elapsedBetween(it, row.createdAt) }
                            } else null
                            add(UnitRow.Stable(row, elapsedBetween(indexTime, row.createdAt), duration))
                            indexTime = row.createdAt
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
