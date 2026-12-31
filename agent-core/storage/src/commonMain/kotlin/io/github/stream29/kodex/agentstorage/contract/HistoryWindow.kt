package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.HistoryPosition
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.Snapshot
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import kotlin.time.Instant

private fun checkSize(size: Int) {
    require(size in 1..HistoryPaging.MaxSize) { "Invalid history window size: $size." }
}

private sealed interface AroundTarget {
    data class Hit(val location: HistoryIndexLocation) : AroundTarget

    /**
     * @property resumeCursor Oldest visible commit group index to continue scanning,
     *   or `null` when the target range has been exhausted.
     */
    data class Miss(val resumeCursor: Long? = null) : AroundTarget

    fun toTargetResolution(): TargetResolution = when (this) {
        is Hit -> TargetResolution.Found(location.row)
        is Miss -> resumeCursor?.let(TargetResolution::ScanBudgetReached) ?: TargetResolution.NotFound
    }
}

private suspend fun KodexAgentStorage.validateAndResolveAround(
    query: InitialWindow.Around,
    head: TimelineHead,
): AroundTarget {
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
    val target = validateAndResolveAround(query, currentHead)
    if (target is AroundTarget.Miss && (target.resumeCursor != null || query.target.exactAnchor)) {
        return AgentHistoryResult.NoWindow(currentHead, target.resumeCursor)
    }
    val window = projectHistoryWindow(
        query = query,
        head = currentHead,
        knownPendingCount = null,
        resolvedTarget = target,
        expand = emptyList(),
        after = 0L,
    )
    return readWindowResult(currentHead, window)
}

internal data class CachedOlderWindowProjection(
    val window: WindowView,
    val reusedAnchors: List<HistoryPosition>,
)

internal suspend fun KodexAgentStorage.readCachedOlderWindow(
    query: AgentHistoryQuery.CachedOlder,
    currentHead: TimelineHead,
): CachedOlderWindowProjection {
    val head = query.atHead
    currentHead.requireHistoryBoundary(head)
    checkSize(query.size)
    head.checkIndex(query.beforeInclusive)
    val candidatesByAnchor = query.candidates.associate { it.anchorPosition to it.positionRange }
    return projectHistoryWindowWithReuse(
        query = query.toPlainOlder(),
        head = head,
        knownPendingCount = null,
        resolvedTarget = null,
        expand = emptyList(),
        after = 0L,
        cachedCandidates = candidatesByAnchor,
    )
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
    var resolvedTarget: AroundTarget? = null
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
    resolvedTarget: AroundTarget?,
    expand: List<String>,
    after: Long,
): WindowView = projectHistoryWindowWithReuse(
    query = query,
    head = head,
    knownPendingCount = knownPendingCount,
    resolvedTarget = resolvedTarget,
    expand = expand,
    after = after,
    cachedCandidates = emptyMap(),
).window

private suspend fun KodexAgentStorage.projectHistoryWindowWithReuse(
    query: WindowQuery,
    head: TimelineHead,
    knownPendingCount: Int?,
    resolvedTarget: AroundTarget?,
    expand: List<String>,
    after: Long,
    cachedCandidates: Map<HistoryPosition, PositionSpan>,
): CachedOlderWindowProjection {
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
    val projection = WindowProjection(
        this, head, anchor, lastOpenNote, openSpanAll, openPendingCount, cachedCandidates,
    )
    val start = if (after < end) after + 1 else null
    var targetAnchor: HistoryPosition? = null
    var targetNote: Row? = null
    val page = when (query) {
        is InitialWindow.Latest -> projection.scan(1L..end, query.size, backward = true)
        is InitialWindow.Around -> {
            val found = (resolvedTarget as? AroundTarget.Hit)?.location
            if (found == null) {
                projection.scan(1L..end, HistoryPaging.InitialLoadSize, backward = true)
            } else {
                suspend fun successor(
                    location: HistoryIndexLocation,
                    deepest: HistoryIndexLocation.Level,
                ): HistoryIndexLocation? {
                    val span = afterPositionUpTo(location.row.position, checkNotNull(endPos)) ?: return null
                    return firstIndexLocation(span, deepest, clock)
                }
                // Center the page on the visible ancestor, but keep the original row as the scroll target.
                var center: HistoryIndexLocation = found
                if (found.level == HistoryIndexLocation.Level.Subagent) {
                    successor(found, HistoryIndexLocation.Level.ProgressNote)?.let { boundary ->
                        center = boundary
                        when (boundary.level) {
                            HistoryIndexLocation.Level.ProgressNote -> targetNote = boundary.row
                            HistoryIndexLocation.Level.Anchor -> targetAnchor = boundary.row.position
                            HistoryIndexLocation.Level.Subagent ->
                                error("Unexpected subagent location from ProgressNote boundary probe at ${boundary.row}.")
                        }
                    }
                }
                if (center.level == HistoryIndexLocation.Level.ProgressNote &&
                    sealedThrough != null &&
                    center.row.position <= sealedThrough
                ) {
                    center = checkNotNull(successor(center, HistoryIndexLocation.Level.Anchor))
                    check(center.level == HistoryIndexLocation.Level.Anchor) {
                        "Unexpected ${center.level} location from Anchor boundary probe at ${center.row}."
                    }
                    targetAnchor = center.row.position
                }
                val centerIndex = center.row.commitIndex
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
    return CachedOlderWindowProjection(
        window = WindowView(
            page.items,
            page.scanned,
            page.older,
            page.newer,
            projection.boundary(),
            resolvedTarget?.toTargetResolution(),
            expandedGroups(head, page.items, expand, targetAnchor, targetNote),
            expandedTopLevelProgressNotes(head, page.items, expand, projection.notePrevBoundaryTimes, targetNote),
        ),
        reusedAnchors = page.reusedAnchors,
    )
}

private suspend fun KodexAgentStorage.resolveTarget(head: TimelineHead, target: Target): AroundTarget = when (target) {
    is Target.ByRow -> {
        val index = target.commitIndex
        val partIndex = target.partIndex
        require(index > 0 && (partIndex == null || partIndex >= 0)) { "Invalid target row." }
        if (index > head.headIndex) {
            AroundTarget.Miss()
        } else {
            val span = if (partIndex == null) {
                PositionSpan.ofCommit(index)
            } else {
                val pos = HistoryPosition(index, partIndex)
                PositionSpan(pos, pos)
            }
            firstIndexLocation(span, HistoryIndexLocation.Level.Subagent, head.revertClock)
                ?.let(AroundTarget::Hit)
                ?: AroundTarget.Miss()
        }
    }
    is Target.ByChild -> {
        val before = target.beforeRowExclusive?.takeIf { it.commitIndex <= head.headIndex }
        val page = childPage(head, target.childId, target.event, 0, before)
        val row = page.row
        if (row != null) {
            AroundTarget.Hit(HistoryIndexLocation(row.key, HistoryIndexLocation.Level.Subagent))
        } else {
            AroundTarget.Miss(page.resume)
        }
    }
}

private data class Page(
    val items: List<UnitRow>,
    val scanned: Span?,
    val older: PageContinuation = PageContinuation.Exhausted,
    val newer: PageContinuation = PageContinuation.Exhausted,
    val reusedAnchors: List<HistoryPosition> = emptyList(),
) {
    fun withNewer(page: Page): Page {
        val first = scanned?.firstInclusive ?: page.scanned?.firstInclusive
        val last = page.scanned?.lastInclusive ?: scanned?.lastInclusive
        val range = if (first == null || last == null) null else Span(first, last)
        return Page(page.items + items, range, older, page.newer, page.reusedAnchors + reusedAnchors)
    }
}

private class WindowProjection(
    private val storage: KodexAgentStorage,
    private val head: TimelineHead,
    private val anchor: HistoryDisplayRow?,
    private val lastOpenNote: IndexedAgentCommit?,
    private val openSpanAll: PositionSpan?,
    private val openPendingCount: Int,
    private val cachedCandidates: Map<HistoryPosition, PositionSpan> = emptyMap(),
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
        anchorRequests: List<Pair<HistoryPosition, PositionSpan>>,
        noteSpans: List<ProgressNoteSpan>,
    ): List<ConditionalWorkIntervalResult> {
        val anchorConditional = anchorRequests.map { (anchorPos, interval) ->
            val expectedBounds = cachedCandidates[anchorPos]?.takeIf { candidateRange ->
                sealedThrough != null &&
                    anchorPos <= sealedThrough &&
                    candidateRange.firstInclusive >= interval.firstInclusive &&
                    candidateRange.lastInclusive <= interval.lastInclusive
            }
            ConditionalWorkIntervalRequest(interval, expectedBounds)
        }
        val noteRequests = noteSpans.mapNotNull { span ->
            span.interval?.let { ConditionalWorkIntervalRequest(it, expectedBounds = null) }
        }
        val requests = anchorConditional + noteRequests
        val needOpenSummary = !openSummaryComputed && openSpanAll != null
        val all = if (needOpenSummary) {
            requests + ConditionalWorkIntervalRequest(checkNotNull(openSpanAll), expectedBounds = null)
        } else {
            requests
        }
        val hasExpectedCandidate = anchorConditional.any { it.expectedBounds != null }
        val results = when {
            all.isEmpty() -> emptyList()
            hasExpectedCandidate -> storage.summarizeWorkIntervalsConditional(all, expectedRevertClock = clock)
            else -> storage.summarizeWorkIntervals(
                all.map(ConditionalWorkIntervalRequest::range),
                expectedRevertClock = clock,
            ).map(ConditionalWorkIntervalResult::Computed)
        }
        if (!openSummaryComputed) {
            if (needOpenSummary) {
                val summary = checkNotNull(results[requests.size] as? ConditionalWorkIntervalResult.Computed) {
                    "Open work group summary must not be reused from cache."
                }.summary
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
        return results.take(requests.size)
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
        val allSummaries = summarize(anchorRequests, noteSpans)
        val workResults = anchorRequests.indices.associate { idx ->
            anchorRequests[idx].first to allSummaries[idx]
        }
        val noteSummaries = allSummaries.drop(anchorRequests.size).map { item ->
            checkNotNull(item as? ConditionalWorkIntervalResult.Computed) {
                "Progress note summary must not be reused from cache."
            }.summary
        }
        val foldedNotes = noteSpans.toProgressNoteRows(noteSummaries).associateBy { it.row.key }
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
        val reusedAnchorsAscending = mutableListOf<HistoryPosition>()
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
                            when (val workResult = workResults[row.position]) {
                                is ConditionalWorkIntervalResult.Reused -> {
                                    reusedAnchorsAscending += row.position
                                }
                                is ConditionalWorkIntervalResult.Computed -> {
                                    val summary = workResult.summary
                                    val startPos = summary.firstPosition
                                    val endPos = summary.lastPosition
                                    if (startPos != null && endPos != null) {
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
                                }
                                null -> Unit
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
            reusedAnchors = reusedAnchorsAscending.asReversed(),
        )
    }
}
