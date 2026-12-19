package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage

private fun checkSize(size: Int) {
    require(size in 1..HistoryPaging.MaxSize) { "Invalid history window size: $size." }
}

public actual suspend fun KodexAgentStorage.readHistoryWindow(
    query: WindowQuery, currentHead: TimelineHead,
): WindowView {
    val head = query.atHead ?: currentHead
    currentHead.requireHistoryBoundary(head)
    val end = head.headIndex
    val clock = head.revertClock
    var target: TargetResolution? = null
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
            target = resolveTarget(head, query.target)
        }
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
    val anchor = getLastCommitsIn(1L..end, CommitType.IndexCommitTypes, 1, clock).lastOrNull()
    val sealedThrough = anchor?.commitIndex ?: 0L
    val projection = WindowProjection(this, head, anchor)
    val start = if (after < end) after + 1 else null
    val page = when (query) {
        is InitialWindow.Latest -> projection.scan(1L..end, query.size, backward = true)
        is InitialWindow.Around -> {
            val found = (target as? TargetResolution.Found)?.row
            if (found == null) {
                projection.scan(1L..end, HistoryPaging.InitialLoadSize, backward = true)
            } else {
                val older = projection.scan(1L..found.commitIndex, query.olderSize, backward = true)
                if (found.commitIndex == end) older else {
                    val newer = projection.scan((found.commitIndex + 1)..end, query.newerSize, backward = false)
                    older.withNewer(newer)
                }
            }
        }
        is WindowQuery.Older -> projection.scan(1L..query.beforeInclusive, query.size, backward = true)
        is WindowQuery.Tail -> projection.scan(
            start?.let { it..end } ?: LongRange.EMPTY, query.size, backward = true,
        )
        is WindowQuery.Newer -> projection.scan(start?.let { it..end } ?: LongRange.EMPTY, query.size, backward = false)
    }
    return WindowView(
        page.items, page.scanned, page.older, page.newer, Boundary(sealedThrough), target,
        creationLinks(head, page.items), expandedGroups(head, page.items, expand),
    )
}

private suspend fun KodexAgentStorage.resolveTarget(head: TimelineHead, target: Target): TargetResolution {
    when (target) {
        is Target.ByRow -> {
            val index = target.commitIndex
            val partIndex = target.partIndex
            require(index > 0 && (partIndex == null || partIndex >= 0)) { "Invalid target row." }
            if (index > head.headIndex) return TargetResolution.NotFound
            val rows = getFirstCommitsIn(index..index, CommitType.IndexCommitTypes, 1, head.revertClock)
            val row = rows.firstOrNull { partIndex == null || it.partIndex == partIndex } ?: return TargetResolution.NotFound
            return TargetResolution.Found(row.key)
        }
        is Target.ByChild -> {
            val before = target.beforeRowExclusive?.takeIf { it.commitIndex <= head.headIndex }
            return when (val match = childPage(head, target.event, 0, before).match(target.childId, before)) {
                is ChildMatch.Matched -> TargetResolution.Found(match.row.key)
                is ChildMatch.ScanBudgetReached -> TargetResolution.ScanBudgetReached(match.resumeCursor)
                ChildMatch.NotFound -> TargetResolution.NotFound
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
) {
    suspend fun scan(range: LongRange, size: Int, backward: Boolean): Page {
        if (range.isEmpty()) return Page(emptyList(), null)
        val clock = head.revertClock
        suspend fun read(part: LongRange, types: Set<CommitType>): List<IndexedAgentCommit> = when {
            part.isEmpty() -> emptyList()
            backward -> storage.getLastCommitsIn(part, types, size + 1, clock)
            else -> storage.getFirstCommitsIn(part, types, size + 1, clock)
        }
        val open = anchor?.commitIndex ?: 0L
        val rows = read(range, CommitType.IndexCommitTypes) + if (open >= range.last) emptyList() else
            read(maxOf(open + 1, range.first)..range.last, CommitType.WorkCommitTypes)
        val grouped = rows.groupBy { it.commitIndex }
        val all = grouped.keys.sorted()
        val keys = if (backward) all.takeLast(size) else all.take(size)
        val extra = keys.size < all.size
        val first = if (extra && backward) all[all.lastIndex - size] + 1 else range.first
        val last = if (extra && !backward) all[size] - 1 else range.last
        val previous = if (first <= 1L) null else
            storage.getLastCommitsIn(1L until first, CommitType.IndexCommitTypes, 1, clock).lastOrNull()
        val anchors = keys.filter { grouped.getValue(it).any { row -> row.commit is IndexCommit } }
        var from = previous?.commitIndex ?: 0L
        val ranges = anchors.map { index ->
            val rangeToAnchor = WorkIntervalRange(from + 1, index)
            from = index
            rangeToAnchor
        }
        val summaries = if (ranges.isEmpty()) emptyMap() else anchors.zip(storage.summarizeWorkIntervals(ranges)).toMap()
        var time = previous?.createdAt
        if (first > open && first - open > 1L) {
            time = storage.getLastCommitsIn((open + 1) until first, CommitType.WorkCommitTypes, 1, clock).lastOrNull()?.createdAt ?: time
        }
        var user = previous?.takeIf { it.commit is StableUserMessage }?.createdAt
        var knownStart = previous == null || previous.commit.commitType == CommitType.AssistantMessageFinal
        val result = buildList {
            for (index in keys) {
                val summary = summaries[index]
                val start = summary?.firstIndex
                val end = summary?.lastIndex
                if (summary != null && start != null && end != null) {
                    add(UnitRow.WorkGroup(Span(start, end), summary.itemCount, elapsedBetween(time, summary.lastCreatedAt), index))
                    time = summary.lastCreatedAt
                }
                for (row in grouped.getValue(index).sortedBy { it.partIndex }) {
                    if (row.commit is StableUserMessage && user == null) user = row.createdAt
                    val duration = if (row.commit.commitType == CommitType.AssistantMessageFinal) {
                        val startTime = if (knownStart) user else storage.findTurnStartCommit(index - 1, clock)?.createdAt ?: user
                        user = null
                        knownStart = true
                        startTime?.let { elapsedBetween(it, row.createdAt) }
                    } else null
                    add(UnitRow.Stable(row, elapsedBetween(time, row.createdAt), duration))
                    time = row.createdAt
                }
            }
        }
        return Page(
            result.asReversed(), Span(first, last),
            older = if (extra && backward) PageContinuation.MoreVisible(first - 1) else PageContinuation.Exhausted,
            newer = if (extra && !backward) PageContinuation.MoreVisible(last) else PageContinuation.Exhausted,
        )
    }
}
