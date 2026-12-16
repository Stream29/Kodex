package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import kotlin.time.Instant

private val independentTypes = AgentCommitType.IndexTypes + AgentCommitType.Retry

public actual fun StableAssistantMessage.isSilentTurnSeal(): Boolean =
    commitType == AgentCommitType.AssistantMessageFinal && content.isEmpty() && alertKind == null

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
    var previousMessage: Int? = null
    var expand: List<String> = emptyList()
    var after = -1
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
            head.checkIndex(after, -1)
            previousMessage = query.previousOpenMessage
            expand = query.expandCallIds
        }
        is WindowQuery.Tail -> {
            checkSize(query.size)
            after = query.newestLoaded ?: -1
            head.checkIndex(after, -1)
            previousMessage = query.previousOpenMessage
            expand = query.expandCallIds
        }
    }
    previousMessage?.let { head.checkIndex(it) }
    require(expand.size == expand.toSet().size && expand.none { it.isBlank() }) { "Invalid expansion call IDs." }
    val anchor = getLastCommitsIn(0..end, AgentCommitType.IndexTypes, 1, clock).lastOrNull()
    val sealedThrough = anchor?.index ?: -1
    val message = if (sealedThrough < end) {
        getLastCommitsIn((sealedThrough + 1)..end, AgentCommitType.MessageCommitTypes, 1, clock).lastOrNull()
    } else null
    val projection = WindowProjection(this, head, anchor, message)
    // A later note folds its predecessor and work. Re-emit intervening independent
    // records, but do not charge an overlap against a forward page's new indexes.
    val rewind = previousMessage?.takeIf {
        it > sealedThrough && it <= after && message != null && it < message.index
    }
    val start = if (after < end) after + 1 else null
    val page = when (query) {
        is InitialWindow.Latest -> projection.scan(0..end, query.size, backward = true)
        is InitialWindow.Around -> {
            val found = (target as? TargetResolution.Found)?.row
            if (found == null) {
                projection.scan(0..end, HistoryPaging.InitialLoadSize, backward = true)
            } else {
                val older = projection.scan(0..found.commitIndex, query.olderSize, backward = true)
                if (found.commitIndex == end) older else {
                    val newer = projection.scan((found.commitIndex + 1)..end, query.newerSize, backward = false)
                    older.withNewer(newer)
                }
            }
        }
        is WindowQuery.Older -> projection.scan(0..query.beforeInclusive, query.size, backward = true)
        is WindowQuery.Tail -> projection.scan(
            (rewind ?: start)?.let { it..end } ?: IntRange.EMPTY, query.size, backward = true,
        )
        is WindowQuery.Newer -> {
            // Project the sealed note first so it shares the open-note summary batch.
            val overlap = rewind?.let { projection.scan(it..after, HistoryPaging.MaxSize, backward = true) }
            val newer = projection.scan(start?.let { it..end } ?: IntRange.EMPTY, query.size, backward = false)
            overlap?.withNewer(newer) ?: newer
        }
    }
    return WindowView(
        page.items, page.scanned, page.older, page.newer, projection.boundary(), target,
        creationLinks(head, page.items), expandedGroups(head, page.items, expand),
    )
}

private suspend fun KodexAgentStorage.resolveTarget(head: TimelineHead, target: Target): TargetResolution {
    when (target) {
        is Target.ByRow -> {
            val index = target.index
            val ordinal = target.ordinal
            require(index >= 0 && (ordinal == null || ordinal >= 0)) { "Invalid target row." }
            if (index > head.headIndex) return TargetResolution.NotFound
            val rows = getFirstCommitsIn(index..index, AgentCommitType.IndexTypes, 1, head.revertClock)
            val row = rows.firstOrNull { ordinal == null || it.ordinal == ordinal } ?: return TargetResolution.NotFound
            fun visible(it: IndexedAgentCommit): Boolean = (it.commit as? StableAssistantMessage)?.isSilentTurnSeal() != true
            val match = when {
                visible(row) -> row
                target.exactAnchor -> null
                else -> rows.firstOrNull(::visible)
            }
            return match?.let { TargetResolution.Found(it.key) } ?: TargetResolution.NotFound
        }
        is Target.ByChild -> {
            val before = target.beforeRowExclusive?.takeIf { it.commitIndex <= head.headIndex }
            return when (val match = childPage(head, target.event, -1, before).match(target.childId, before)) {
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
    val older: Continuation = Continuation.Exhausted,
    val newer: Continuation = Continuation.Exhausted,
) {
    fun withNewer(page: Page): Page {
        val first = scanned?.firstInclusive ?: page.scanned?.firstInclusive
        val last = page.scanned?.lastInclusive ?: scanned?.lastInclusive
        val range = if (first == null || last == null) null else Span(first, last)
        return Page(page.items + items, range, older, page.newer)
    }
}

/** The last index anchor seals every preceding work interval, including work sharing
 * its own index. Only unsealed work outside the note groups needs payload reads. */
private class WindowProjection(
    private val storage: KodexAgentStorage,
    private val head: TimelineHead,
    private val anchor: IndexedAgentCommit?,
    private val message: IndexedAgentCommit?,
) {
    private val clock = head.revertClock
    private val openFrom = (anchor?.index ?: -1) + 1
    private var openSummary: MessageSummary? = null

    suspend fun boundary(): Boundary {
        if (message != null && openSummary == null) summarize(emptyList(), emptyList())
        return Boundary(message?.index, anchor?.index ?: -1, openSummary)
    }

    /** Scan past silent seals up to the distinct-index budget, retaining a real
     * visible lookahead when available. A silent page still advances the cursor. */
    suspend fun scan(range: IntRange, size: Int, backward: Boolean): Page {
        if (range.isEmpty()) return Page(emptyList(), null)
        var remaining = range
        var budget = HistoryPaging.MaxSize
        val visible = mutableListOf<List<UnitRow>>()
        var next: Continuation = Continuation.Exhausted
        while (true) {
            val limit = if (range == remaining) size else minOf(budget, maxOf(HistoryPaging.PageSize, size - visible.size))
            // The backwards lookahead supplies elapsed time for the oldest returned row.
            // On forward scans include the adjacent predecessor in the same work read.
            val candidates = candidates(remaining, backward, limit + 1)
            val ascending = candidates.keys.filter { it >= remaining.first }.sorted()
            if (ascending.isEmpty()) break
            val indexes = if (backward) ascending.asReversed() else ascending
            val lookaheadOnly = backward && ascending.size > limit && ascending.all { index ->
                candidates.getValue(index).any { it.commit.commitType in AgentCommitType.WorkTypes }
            }
            val rows = project(ascending, candidates, lookaheadOnly)
            for ((offset, index) in indexes.withIndex()) {
                val group = rows.getValue(index)
                val cursor = if (backward) index else index - 1
                if (group.isNotEmpty() && visible.size == size) {
                    next = Continuation.MoreVisible(cursor)
                    break
                }
                if (budget == 0) {
                    next = if (group.isEmpty()) Continuation.ScanBudgetReached(cursor) else Continuation.MoreVisible(cursor)
                    break
                }
                if (group.isNotEmpty()) visible.add(group)
                budget--
                if (offset == indexes.lastIndex && indexes.size > limit) {
                    remaining = if (backward) range.first until index else (index + 1)..range.last
                }
            }
            if (next != Continuation.Exhausted || indexes.size <= limit || remaining.isEmpty()) break
        }
        val cursor = when (next) {
            Continuation.Exhausted -> null
            is Continuation.MoreVisible -> next.cursor
            is Continuation.ScanBudgetReached -> next.cursor
        }
        val first = if (backward && cursor != null) cursor + 1 else range.first
        val last = if (!backward && cursor != null) cursor else range.last
        val items = (if (backward) visible else visible.asReversed()).flatten()
        return if (backward) Page(items, Span(first, last), older = next)
        else Page(items, Span(first, last), newer = next)
    }

    private suspend fun candidates(
        range: IntRange, backward: Boolean, limit: Int,
    ): Map<Int, List<IndexedAgentCommit>> {
        suspend fun read(part: IntRange, types: Set<AgentCommitType>): List<IndexedAgentCommit> = when {
            part.isEmpty() -> emptyList()
            backward -> storage.getLastCommitsIn(part, types, limit, clock)
            else -> storage.getFirstCommitsIn(part, types, limit, clock)
        }
        val rows = read(range, independentTypes).toMutableList()
        val start = maxOf(openFrom, range.first)
        if (start <= range.last) {
            if (message == null || start > message.index) {
                if (!backward && start > (message?.index ?: (openFrom - 1)) + 1) {
                    rows += storage.getFirstCommitsIn((start - 1)..range.last, AgentCommitType.WorkTypes, limit + 1, clock)
                } else rows += read(start..range.last, AgentCommitType.WorkTypes)
            } else {
                val first = storage.getFirstCommitsIn(openFrom..message.index, AgentCommitType.MessageCommitTypes, 1, clock).first()
                rows += read(start..minOf(first.index - 1, range.last), AgentCommitType.WorkTypes)
                rows += read(start..minOf(message.index, range.last), AgentCommitType.MessageCommitTypes)
                rows += read((message.index + 1)..range.last, AgentCommitType.WorkTypes)
            }
        }
        val byIndex = rows.groupBy { it.index }
        val capacity = if (range.first - 1 in byIndex) limit + 1 else limit
        if (byIndex.size <= capacity) return byIndex
        val sorted = byIndex.keys.sorted()
        return (if (backward) sorted.takeLast(capacity) else sorted.take(capacity)).associateWith { byIndex.getValue(it) }
    }

    private suspend fun summarize(
        anchors: List<WorkIntervalRange>, messages: List<MessageSpan>,
    ): List<WorkIntervalSummary> {
        val ranges = anchors + messages.mapNotNull { it.interval }
        val open = message?.takeIf { openSummary == null && it.index < head.headIndex }
            ?.let { WorkIntervalRange(it.index + 1, head.headIndex) }
        val all = ranges + listOfNotNull(open)
        val summaries = if (all.isEmpty()) emptyList() else storage.summarizeWorkIntervals(all)
        if (message != null && openSummary == null) {
            val summary = summaries.getOrNull(ranges.size)
            openSummary = MessageSummary(
                message.index, summary?.itemCount ?: 0, elapsedBetween(message.createdAt, summary?.lastCreatedAt),
            )
        }
        return summaries.take(ranges.size)
    }

    private suspend fun project(
        indexes: List<Int>, candidates: Map<Int, List<IndexedAgentCommit>>, lookaheadOnly: Boolean,
    ): Map<Int, List<UnitRow>> {
        val first = indexes.first()
        val preceding = when {
            first >= openFrom -> anchor
            first == 0 -> null
            else -> storage.getLastCommitsIn(0 until first, AgentCommitType.IndexTypes, 1, clock).lastOrNull()
        }
        val anchors = buildMap {
            var from = (preceding?.index ?: -1) + 1
            for (index in indexes) {
                if (candidates.getValue(index).none { it.commit is IndexCommit }) continue
                put(index, WorkIntervalRange(from, index))
                from = index + 1
            }
        }
        val notes = indexes.flatMap { candidates.getValue(it) }.filter { it.commit is StableMessageCommit }
        val spans = if (message == null || notes.isEmpty()) emptyList() else {
            val end = if (notes.last().index < message.index) {
                storage.getFirstCommitsIn(
                    (notes.last().index + 1)..message.index, AgentCommitType.MessageCommitTypes, 1, clock,
                ).first().index - 1
            } else message.index
            messageSpans(notes, end).filter { it.row.index < message.index }
        }
        val summaries = summarize(anchors.values.toList(), spans)
        val work = anchors.keys.zip(summaries).toMap()
        val messages = spans.groups(summaries.drop(anchors.size)).associateBy { it.key }
        val precedingNote = message?.takeIf { it.index < first }
        val previousRange = (precedingNote?.index?.plus(1) ?: openFrom) until first
        val adjacent = candidates[first - 1]?.lastOrNull { it.commit.commitType in AgentCommitType.WorkTypes }
        val previousWork = when {
            previousRange.isEmpty() || lookaheadOnly -> null
            adjacent != null -> adjacent
            else -> storage.getLastCommitsIn(previousRange, AgentCommitType.WorkTypes, 1, clock).lastOrNull()
        }
        var workTime = previousWork?.createdAt ?: precedingNote?.createdAt ?: anchor?.createdAt
        var indexTime = preceding?.createdAt
        var userTime = preceding?.takeIf { it.commit is StableUserMessage }?.createdAt
        var knownStart = preceding == null || preceding.commit.commitType in AgentCommitType.TurnTerminalTypes
        return indexes.associateWith { index ->
            buildList<UnitRow> {
                val summary = work[index]
                val start = summary?.firstIndex
                val end = summary?.lastIndex
                if (summary != null && start != null && end != null) {
                    add(UnitRow.WorkGroup(
                        Span(start, end), summary.itemCount, elapsedBetween(indexTime, summary.lastCreatedAt),
                        index, summary.messageCommitCount,
                    ))
                    indexTime = summary.lastCreatedAt
                }
                for (row in candidates.getValue(index).sortedBy { it.ordinal }) {
                    val note = messages[row.key]
                    if (note != null) {
                        add(note)
                        continue
                    }
                    val event = row.commit
                    val isWork = event.commitType in AgentCommitType.WorkTypes
                    val silent = event is StableAssistantMessage && event.isSilentTurnSeal()
                    val previous = when {
                        event is IndexCommit -> indexTime
                        isWork -> workTime
                        else -> null
                    }
                    if (event is StableUserMessage && userTime == null) userTime = row.createdAt
                    val duration = if (event.commitType == AgentCommitType.AssistantMessageFinal && !silent) {
                        val startTime = if (knownStart) userTime else {
                            storage.findTurnStartCommit(index - 1, clock)?.createdAt ?: userTime
                        }
                        startTime?.let { elapsedBetween(it, row.createdAt) }
                    } else null
                    if (event.commitType in AgentCommitType.TurnTerminalTypes) {
                        knownStart = true
                        userTime = null
                    }
                    if (event is IndexCommit) indexTime = row.createdAt
                    if (isWork || event is StableMessageCommit) workTime = row.createdAt
                    if (!silent) add(UnitRow.Stable(row, elapsedBetween(previous, row.createdAt), duration))
                }
            }.asReversed()
        }
    }
}
