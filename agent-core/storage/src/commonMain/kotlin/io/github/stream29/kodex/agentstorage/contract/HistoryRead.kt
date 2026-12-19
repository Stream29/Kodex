package io.github.stream29.kodex.agentstorage.contract

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.ExpandableToolCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableFallbackJsonTool
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatch
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePatchToolExecutionResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCompletedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent.NoSteer.SubagentCreated
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.callId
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
        is AgentHistoryQuery.TurnPatches -> {
            head.checkIndex(query.patchIndex)
            val patches = setOf(CommitType.WorkCompletedTool)
            val index = query.patchIndex
            require(getFirstCommitsIn(index..index, patches, 1, clock).any { it.commit is StablePatch }) { "No patch at index $index." }
            val terminals = turnTerminals
            val first = getLastCommitsIn(1L until index, terminals, 1, clock).lastOrNull()?.commitIndex?.plus(1) ?: 1L
            val last = getFirstCommitsIn(index..head.headIndex, terminals, 1, clock).firstOrNull()?.commitIndex ?: head.headIndex
            val successful = getFirstCommitsIn(first..last, patches, expectedRevertClock = clock).mapNotNull {
                (it.commit as? StablePatch)?.takeIf { patch -> patch.result is StablePatchToolExecutionResult.Success }
            }
            AgentHistoryResult.TurnPatches(head, successful)
        }
        is AgentHistoryQuery.ChildEvent -> {
            head.checkIndex(query.afterExclusive, 0)
            val before = query.beforeRowExclusive
            if (before != null) {
                head.checkIndex(before.commitIndex)
                require(before.commitIndex > query.afterExclusive) { "Invalid child event interval." }
            }
            val page = childPage(head, query.event, query.afterExclusive, before)
            // A backwards suffix proves nothing about the unscanned prefix. A partial last
            // index (before.partIndex > 0) is never counted as a completely checked index.
            val checked = if (page.resume != null) query.afterExclusive else before?.commitIndex?.minus(1) ?: head.headIndex
            AgentHistoryResult.ChildEvent(head, page.match(query.childId, before), checked)
        }
        is AgentHistoryQuery.IndexPage -> {
            head.checkIndex(query.range.lastInclusive)
            val limit = query.limit
            require(limit == null || limit in 1..HistoryPaging.MaxSize) { "Invalid index limit: $limit." }
            AgentHistoryResult.IndexPage(
                head, getLastCommitsIn(query.range.toLongRange(), CommitType.IndexCommitTypes, limit ?: Int.MAX_VALUE, clock),
            )
        }
    }
}

internal val IndexedAgentCommit.key: Row get() = Row(commitIndex, partIndex)

internal class ChildPage(private val rows: List<IndexedAgentCommit>, val resume: Long?) {
    fun match(id: AgentId, before: Row?): ChildMatch {
        val row = rows.lastOrNull {
            (before == null || it.commitIndex < before.commitIndex ||
                it.commitIndex == before.commitIndex && it.partIndex < before.partIndex) &&
                when (val commit = it.commit) {
                    is SubagentCreated -> commit.childAgentId == id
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
    head: TimelineHead, event: ChildKind, after: Long, before: Row?,
): ChildPage {
    val type = when (event) {
        ChildKind.Creation -> CommitType.IndexEventNoSteer
        ChildKind.Completion -> CommitType.IndexEventSteer
    }
    val last = when {
        before == null -> head.headIndex
        before.partIndex == 0 -> before.commitIndex - 1
        else -> before.commitIndex
    }
    if (after >= last) return ChildPage(emptyList(), null)
    val rows = getLastCommitsIn((after + 1)..last, setOf(type), HistoryPaging.MaxSize + 1, head.revertClock)
    val indexes = rows.distinctBy { it.commitIndex }
    if (indexes.size <= HistoryPaging.MaxSize) return ChildPage(rows, null)
    return ChildPage(rows.dropWhile { it.commitIndex == indexes.first().commitIndex }, indexes[1].commitIndex)
}

internal suspend fun KodexAgentStorage.creationLinks(head: TimelineHead, items: List<UnitRow>): List<CreationLink> {
    val completions = items.filterIsInstance<UnitRow.Stable>().mapNotNull {
        val event = it.row.commit as? StableSubagentCompletedEvent ?: return@mapNotNull null
        it.row.key to event.childAgentId
    }
    if (completions.isEmpty()) return emptyList()
    val page = childPage(head, ChildKind.Creation, 0, completions.first().first)
    return completions.map { (before, id) ->
        val lookup = when (val match = page.match(id, before)) {
            is ChildMatch.Matched -> CreationLookup.Found(match.row)
            is ChildMatch.ScanBudgetReached -> CreationLookup.ScanBudgetReached(match.resumeCursor)
            ChildMatch.NotFound -> CreationLookup.NotFound
        }
        CreationLink(before, lookup)
    }
}

private suspend fun KodexAgentStorage.readGroup(
    head: TimelineHead, span: Span, loadedWork: List<IndexedAgentCommit>? = null,
): AgentHistoryResult.Group {
    val range = span.toLongRange()
    val rows = loadedWork ?: getFirstCommitsIn(range, CommitType.WorkCommitTypes, expectedRevertClock = head.revertClock)
    val previous = getLastCommitsIn(1L until range.first, CommitType.IndexCommitTypes, 1, head.revertClock).lastOrNull()?.createdAt
    var time = previous
    val items = rows.map { row -> WorkItem(row, elapsedBetween(time, row.createdAt)).also { time = row.createdAt } }
    return AgentHistoryResult.Group(head, items, previous)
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
    val work = getFirstCommitsIn(range, CommitType.WorkCommitTypes, expectedRevertClock = head.revertClock)
    var end = work.size
    return groups.mapNotNull { group ->
        val span = group.indexRange
        var first = end
        while (first > 0 && work[first - 1].commitIndex >= span.firstInclusive) first--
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

private val turnTerminals = setOf(CommitType.AssistantMessageFinal, CommitType.CompletedSuccess, CommitType.CompletedFailure)
