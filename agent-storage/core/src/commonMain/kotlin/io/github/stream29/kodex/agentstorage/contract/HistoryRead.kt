package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExpandableToolCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.callId
import kotlin.time.Duration
import kotlin.time.Instant

internal fun TimelineHead.checkIndex(index: Int, minimum: Int = 0) {
    require(index >= minimum) { "Invalid history index: $index." }
    if (index > headIndex) throw InvalidHistoryBoundaryException(index, this)
}

public actual fun TimelineHead.requireHistoryBoundary(atHead: TimelineHead) {
    if (atHead.revertClock != revertClock) throw RevertClockMismatchException(atHead.revertClock, revertClock)
    checkIndex(atHead.headIndex, -1)
}

private val resumeEvidenceTypes = AgentCommitType.All.filterTo(mutableSetOf()) { it.track.invalidatesDisplayStream }

public actual suspend fun KodexAgentStorage.lastStreamInvalidatingIndex(head: TimelineHead): Int? =
    getLastCommitsIn(0..head.headIndex, resumeEvidenceTypes, 1, head.revertClock).lastOrNull()?.index

public actual suspend fun KodexAgentStorage.readHistory(
    query: AgentHistoryQuery, currentHead: TimelineHead,
): AgentHistoryResult {
    val head = query.atHead ?: currentHead
    if (query !is AgentHistoryQuery.Window) currentHead.requireHistoryBoundary(head)
    val clock = head.revertClock
    return when (query) {
        is AgentHistoryQuery.Window -> AgentHistoryResult.Window(
            head, readHistoryWindow(query.query, currentHead), lastStreamInvalidatingIndex(head),
        )
        is AgentHistoryQuery.Group -> {
            head.checkIndex(query.groupRange.lastInclusive)
            readGroup(head, query.groupRange)
        }
        is AgentHistoryQuery.MessageWork -> {
            head.checkIndex(query.range.lastInclusive)
            AgentHistoryResult.MessageWork(
                head, getFirstCommitsIn(query.range.toIntRange(), AgentCommitType.WorkTypes, expectedRevertClock = clock),
            )
        }
        is AgentHistoryQuery.TurnPatches -> {
            head.checkIndex(query.patchIndex)
            val patches = setOf(AgentCommitType.ToolPatch)
            val index = query.patchIndex
            require(getFirstCommitsIn(index..index, patches, 1, clock).isNotEmpty()) { "No patch at index $index." }
            val terminals = AgentCommitType.TurnTerminalTypes
            val first = getLastCommitsIn(0 until index, terminals, 1, clock).lastOrNull()?.index?.plus(1) ?: 0
            val last = getFirstCommitsIn(index..head.headIndex, terminals, 1, clock).firstOrNull()?.index ?: head.headIndex
            val successful = getFirstCommitsIn(first..last, patches, expectedRevertClock = clock).mapNotNull {
                (it.commit as StablePatch).takeIf { patch -> patch.result is StablePatchToolExecutionResult.Success }
            }
            AgentHistoryResult.TurnPatches(head, successful)
        }
        is AgentHistoryQuery.ChildEvent -> {
            head.checkIndex(query.afterExclusive, -1)
            val before = query.beforeRowExclusive
            if (before != null) {
                head.checkIndex(before.commitIndex)
                require(before.commitIndex > query.afterExclusive) { "Invalid child event interval." }
            }
            val page = childPage(head, query.event, query.afterExclusive, before)
            // A backwards suffix proves nothing about the unscanned prefix. A partial last
            // index (before.ordinal > 0) is never counted as a completely checked index.
            val checked = if (page.resume != null) query.afterExclusive else before?.commitIndex?.minus(1) ?: head.headIndex
            AgentHistoryResult.ChildEvent(head, page.match(query.childId, before), checked)
        }
        is AgentHistoryQuery.IndexPage -> {
            head.checkIndex(query.range.lastInclusive)
            val limit = query.limit
            require(limit == null || limit in 1..HistoryPaging.MaxSize) { "Invalid index limit: $limit." }
            AgentHistoryResult.IndexPage(
                head, getLastCommitsIn(query.range.toIntRange(), AgentCommitType.IndexTypes, limit ?: Int.MAX_VALUE, clock),
            )
        }
    }
}

internal val IndexedAgentCommit.key: Row get() = Row(index, ordinal)

internal class ChildPage(private val rows: List<IndexedAgentCommit>, val resume: Int?) {
    fun match(id: AgentId, before: Row?): ChildMatch {
        val row = rows.lastOrNull {
            (before == null || it.index < before.commitIndex ||
                it.index == before.commitIndex && it.ordinal < before.ordinal) &&
                when (val commit = it.commit) {
                    is StableSubagentCreatedEvent -> commit.childAgentId == id
                    is StableSubagentCompletedEvent -> commit.childAgentId == id
                    else -> false
                }
        }
        return when {
            row != null -> ChildMatch.Matched(row)
            resume != null -> ChildMatch.ScanBudgetReached(resume)
            else -> ChildMatch.NotFound
        }
    }
}

internal suspend fun KodexAgentStorage.childPage(
    head: TimelineHead, event: ChildKind, after: Int, before: Row?,
): ChildPage {
    val type = when (event) {
        ChildKind.Creation -> AgentCommitType.EventSubagentCreated
        ChildKind.Completion -> AgentCommitType.EventSubagentCompleted
    }
    val last = when {
        before == null -> head.headIndex
        before.ordinal == 0 -> before.commitIndex - 1
        else -> before.commitIndex
    }
    if (after >= last) return ChildPage(emptyList(), null)
    val rows = getLastCommitsIn((after + 1)..last, setOf(type), HistoryPaging.MaxSize + 1, head.revertClock)
    val indexes = rows.distinctBy { it.index }
    if (indexes.size <= HistoryPaging.MaxSize) return ChildPage(rows, null)
    return ChildPage(rows.dropWhile { it.index == indexes.first().index }, indexes[1].index)
}

internal suspend fun KodexAgentStorage.creationLinks(head: TimelineHead, items: List<UnitRow>): List<CreationLink> {
    val completions = items.filterIsInstance<UnitRow.Stable>().mapNotNull {
        val event = it.row.commit as? StableSubagentCompletedEvent ?: return@mapNotNull null
        it.row.key to event.childAgentId
    }
    if (completions.isEmpty()) return emptyList()
    val page = childPage(head, ChildKind.Creation, -1, completions.first().first)
    return completions.map { (before, id) ->
        val lookup = when (val match = page.match(id, before)) {
            is ChildMatch.Matched -> CreationLookup.Found(match.row)
            is ChildMatch.ScanBudgetReached -> CreationLookup.ScanBudgetReached(match.resumeCursor)
            ChildMatch.NotFound -> CreationLookup.NotFound
        }
        CreationLink(before, lookup)
    }
}

internal data class MessageSpan(val row: IndexedAgentCommit, val interval: WorkIntervalRange?)

internal fun messageSpans(messages: List<IndexedAgentCommit>, endIndex: Int): List<MessageSpan> =
    messages.mapIndexed { position, row ->
        val end = messages.getOrNull(position + 1)?.index?.minus(1) ?: endIndex
        MessageSpan(row, if (end > row.index) WorkIntervalRange(row.index + 1, end) else null)
    }

internal fun List<MessageSpan>.groups(summaries: List<WorkIntervalSummary>): List<UnitRow.MessageGroup> {
    val remaining = summaries.iterator()
    return map { (row, interval) ->
        val summary = interval?.let { remaining.next() }
        UnitRow.MessageGroup(
            row.key, (row.commit as StableMessageCommit).message, row.createdAt,
            interval?.let { Span(it.startIndex, it.endIndex) }, summary?.itemCount ?: 0,
            elapsedBetween(row.createdAt, summary?.lastCreatedAt),
        )
    }.also { check(!remaining.hasNext()) }
}

private suspend fun KodexAgentStorage.readGroup(
    head: TimelineHead, span: Span, loadedWork: List<IndexedAgentCommit>? = null,
): AgentHistoryResult.Group {
    val range = span.toIntRange()
    val clock = head.revertClock
    val messages = getFirstCommitsIn(range, AgentCommitType.MessageCommitTypes, expectedRevertClock = clock)
    val leadingRange = messages.firstOrNull()?.let { range.first until it.index } ?: range
    val leading = when {
        leadingRange.isEmpty() -> emptyList()
        loadedWork != null -> loadedWork.takeWhile { it.index in leadingRange }
        else -> getFirstCommitsIn(leadingRange, AgentCommitType.WorkTypes, expectedRevertClock = clock)
    }
    val previous = if (leading.isNotEmpty() && range.first > 0) {
        getLastCommitsIn(0 until range.first, AgentCommitType.IndexTypes, 1, clock).lastOrNull()?.createdAt
    } else null
    val spans = messageSpans(messages, range.last)
    val intervals = spans.mapNotNull { it.interval }
    val summaries = if (intervals.isEmpty()) emptyList() else summarizeWorkIntervals(intervals)
    return AgentHistoryResult.Group(head, leading, previous, spans.groups(summaries))
}

public actual fun ExpandableToolCommit.acpHistoryCallId(): String? = when (this) {
    is StableAcpToolCall -> toolCallId
    is StableFallbackJsonTool -> callId
    else -> (this as? AgentCommit.CompletedTool)?.callId
}

internal suspend fun KodexAgentStorage.expandedGroups(
    head: TimelineHead, items: List<UnitRow>, ids: List<String>,
): List<ExpandedGroup> {
    if (ids.isEmpty()) return emptyList()
    val groups = items.filterIsInstance<UnitRow.WorkGroup>().filter { it.itemCount > 0 }
    if (groups.isEmpty()) return emptyList()
    val wanted = ids.toSet()
    val range = groups.last().indexRange.firstInclusive..groups.first().indexRange.lastInclusive
    val work = getFirstCommitsIn(range, AgentCommitType.WorkTypes, expectedRevertClock = head.revertClock)
    var end = work.size
    return groups.mapNotNull { group ->
        val span = group.indexRange
        var first = end
        while (first > 0 && work[first - 1].index >= span.firstInclusive) first--
        val rows = work.subList(first, end)
        end = first
        if (rows.none { (it.commit as? ExpandableToolCommit)?.acpHistoryCallId() in wanted }) return@mapNotNull null
        ExpandedGroup(group.anchorIndex, readGroup(head, span, rows))
    }
}

public actual fun elapsedBetween(previousTimestamp: Instant?, currentTimestamp: Instant?): Duration {
    val current = currentTimestamp?.takeIf { it != Instant.DISTANT_PAST } ?: return Duration.ZERO
    val previous = previousTimestamp?.takeIf { it != Instant.DISTANT_PAST } ?: return Duration.ZERO
    return (current - previous).takeIf { it >= Duration.ZERO && it.isFinite() } ?: Duration.ZERO
}

public actual suspend fun KodexAgentStorage.findTurnStartCommit(
    upperInclusive: Int, clock: RevertClock,
): IndexedAgentCommit? {
    if (upperInclusive < 0) return null
    val terminal = getLastCommitsIn(0..upperInclusive, AgentCommitType.TurnTerminalTypes, 1, clock).lastOrNull()
    val range = (terminal?.index ?: 0)..upperInclusive
    // The terminal index may contain user records on either side of the terminal ordinal.
    return getFirstCommitsIn(range, setOf(AgentCommitType.UserMessage), 2, clock)
        .firstOrNull { terminal == null || it.index > terminal.index || it.ordinal > terminal.ordinal }
}
