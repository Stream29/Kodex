package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.TimelineHead
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt

internal data class CompactionSplit(
    val closed: List<AgentCommit>,
    val active: List<AgentCommit>,
    val groups: List<CompactionGroup>,
)

/**
 * [work] is W ++ D ++ settlement, never the prefix or artifact. [firstProtected] is
 * work.size if nothing is pending. [spans] includes overlapping protocol dependencies
 * not needed in the persisted, disjoint [groups]. All coordinates are local to work.
 */
internal fun splitCompaction(
    work: List<AgentCommit>,
    firstProtected: Int,
    groups: List<CompactionGroup> = emptyList(),
    spans: List<IntRange> = emptyList(),
): CompactionSplit {
    require(firstProtected in 0..work.size)
    require(work.none { it is CompactionPoint })
    var cut = firstProtected
    val startAtLast = IntArray(work.size) { it }
    var previousEnd = 0
    for (group in groups) {
        require(group.first >= previousEnd && group.end <= work.size)
        previousEnd = group.end
        startAtLast[group.end - 1] = group.first
        if (group.status != CompactionDelivery.Covered) cut = minOf(cut, group.first)
    }
    for (span in spans) {
        require(!span.isEmpty() && span.first >= 0 && span.last < work.size)
        startAtLast[span.last] = minOf(startAtLast[span.last], span.first)
    }
    // As the cut moves left, the scan visits each newly protected endpoint once.
    var last = work.lastIndex
    while (last >= cut) {
        cut = minOf(cut, startAtLast[last])
        last--
    }
    val activeGroups = groups.dropWhile { it.end <= cut }.map {
        it.copy(first = it.first - cut, end = it.end - cut)
    }
    return CompactionSplit(work.take(cut), work.drop(cut), activeGroups)
}

private const val HistoryBudget = 64_000L
private const val FreshShare = 48_000L

internal data class RetentionCounts(val guaranteed: Int, val old: Int, val fresh: Int)

/** Costs are positive, in priority order, excluding the anchor. Subtract only after a fit. */
internal fun allocateRetention(
    fresh: List<Long>,
    old: List<Long>,
    anchorCost: Long,
    freshAnchor: Boolean,
): RetentionCounts {
    val remaining = (HistoryBudget - anchorCost).coerceAtLeast(0L)
    val share = if (freshAnchor) (FreshShare - anchorCost).coerceAtLeast(0L) else FreshShare
    var free = minOf(remaining, share)
    if (!freshAnchor && fresh.isNotEmpty() && fresh.first() > FreshShare && fresh.first() <= remaining) {
        free = fresh.first()
    }
    var n = 0
    val reserve = free
    while (n < fresh.size && fresh[n] <= free) free -= fresh[n++]
    val guaranteed = n
    free = remaining - (reserve - free)
    var o = 0
    while (o < old.size && old[o] <= free) free -= old[o++]
    // N1 is a prefix of N2; only the unspent balance is available to extend it.
    while (n < fresh.size && fresh[n] <= free) free -= fresh[n++]
    return RetentionCounts(guaranteed, o, n)
}

/**
 * [drops] contains exactly the selected slots, least protected first. Replaying the
 * input once restores chronology and maps the anchor even for equal occurrences.
 */
internal class CompactionPrefix(
    items: List<CompactionRetainedItem>,
    anchorSlot: Int?,
    costs: List<Long>,
    drops: List<Int>,
) {
    val retainedItems: List<CompactionRetainedItem>
    val anchor: Int?
    private val retainedCosts: List<Long>
    private val eviction: List<Int>

    init {
        val positions = IntArray(items.size) { -1 }
        for (slot in drops) positions[slot] = 0
        val kept = ArrayList<CompactionRetainedItem>(drops.size)
        val prices = ArrayList<Long>(drops.size)
        for (slot in items.indices) {
            if (positions[slot] < 0) continue
            positions[slot] = kept.size
            kept.add(items[slot])
            prices.add(costs[slot])
        }
        retainedItems = kept
        retainedCosts = prices
        anchor = anchorSlot?.let { positions[it] }?.takeIf { it >= 0 }
        eviction = drops.map { positions[it] }
    }

    /** Indices refer to the current output, not the original prefix. Never backfill. */
    fun excluding(unsupported: Set<Int>): CompactionPrefix {
        require(unsupported.all { it in retainedItems.indices })
        if (unsupported.isEmpty()) return this
        return CompactionPrefix(retainedItems, anchor, retainedCosts, eviction.filterNot { it in unsupported })
    }

    /** Recheck the real projection after each batch, including before dropping K alone. */
    fun retreat(tokens: Long = 1L): CompactionPrefix? {
        require(tokens > 0L)
        if (eviction.isEmpty()) return null
        var needed = tokens
        var count = 0
        for (slot in eviction) {
            if (slot == anchor && count > 0) break
            count++
            val cost = retainedCosts[slot]
            if (cost >= needed) break
            needed -= cost
        }
        return CompactionPrefix(retainedItems, anchor, retainedCosts, eviction.drop(count))
    }
}

private val CompactionRetainedItem.priority: Int
    get() = when (this) {
        is StableUserMessage, is StableAskUserEvent, is StableScheduleEvent -> 0
        is AssistantMessage -> 1
        is IndexEvent.NoSteer.ProgressNote -> 2
        is ToolIntentTitle, is IndexEvent.NoSteer.SubagentCreated,
        is StableSubagentAskEvent, is StableSubagentCompletedEvent -> 3
    }

/**
 * [latestInbound] is the last real user slot in T, not a search for a User-shaped
 * message. Null inherits [oldAnchor]; an active inbound suppresses it without a new K.
 */
internal fun selectCompactionPrefix(
    oldP: List<CompactionRetainedItem>,
    oldAnchor: Int?,
    closed: List<AgentCommit>,
    latestInbound: Int?,
    trustedSpawnNames: Set<Int> = emptySet(),
): CompactionPrefix {
    require(oldAnchor == null || oldP.getOrNull(oldAnchor) is StableUserMessage)
    require(latestInbound == null || latestInbound >= closed.size || closed.getOrNull(latestInbound) is StableUserMessage)
    val items = mutableListOf<CompactionRetainedItem>()
    var anchor: Int? = null
    for ((slot, item) in oldP.withIndex()) {
        if (slot == oldAnchor && latestInbound == null) anchor = items.size
        if (item is AgentCommit) item.toCompactionRetainedItemOrNull()?.let { items.add(it) }
        else items.add(item)
    }
    val boundary = items.size
    for ((slot, commit) in closed.withIndex()) {
        require(commit !is CompactionPoint)
        if (slot == latestInbound) anchor = items.size
        commit.toCompactionRetainedItemOrNull(slot in trustedSpawnNames)?.let { items.add(it) }
    }
    val costs = items.map { estimateHistoryItemsTokens(it.toCompactionRetainedResponseHistoryItems()).coerceAtLeast(1L) }
    fun ordered(slots: IntRange): List<Int> {
        val buckets = List(4) { mutableListOf<Int>() }
        for (slot in slots.reversed()) if (slot != anchor) buckets[items[slot].priority].add(slot)
        return buckets.flatten()
    }
    val old = ordered(0 until boundary)
    val fresh = ordered(boundary until items.size)
    val counts = allocateRetention(
        fresh.map { costs[it] }, old.map { costs[it] }, anchor?.let { costs[it] } ?: 0L,
        freshAnchor = anchor != null && latestInbound != null,
    )
    val drops = buildList {
        addAll(fresh.subList(counts.guaranteed, counts.fresh).asReversed())
        addAll(old.subList(0, counts.old).asReversed())
        addAll(fresh.subList(0, counts.guaranteed).asReversed())
        anchor?.let { add(it) }
    }
    return CompactionPrefix(items, anchor, costs, drops)
}

private fun CompactionRetainedItem.isLegacyLeaf(): Boolean =
    this is StableUserMessage || this is StableAskUserEvent || this is StableScheduleEvent ||
        this is IndexEvent.NoSteer.ProgressNote || this is IndexEvent.NoSteer.SubagentCreated

/** Legacy callers supply a closed range only. They cannot encode delivery facts. */
internal suspend fun KodexAgentStorage.buildCompactionRetainedItems(
    upToIndex: Long,
    expectedRevertClock: RevertClock? = null,
    requiredInbound: List<CompactionRetainedItem> = emptyList(),
): List<CompactionRetainedItem> {
    require(requiredInbound.isEmpty()) { "Pending inputs require an active suffix, not retained values" }
    val head = TimelineHead(expectedRevertClock ?: currentHead().revertClock, upToIndex)
    val window = modelWindowAt(head, setOf(CommitType.IndexEventSteer, CommitType.IndexEventNoSteer))
    val previous = window.checkpoint?.let { (it.commit as CompactionPoint).expandWindow() }
    check(previous == null || (!previous.ambiguous && previous.active.isEmpty() && previous.windowState == null))
    val old = previous?.history.orEmpty().filter { it.isLegacyLeaf() }
    val closed = window.suffix.mapNotNull { row ->
        row.commit.takeIf { it is CompactionRetainedItem && it.isLegacyLeaf() }
    }
    return selectCompactionPrefix(old, null, closed, null).retainedItems
}

internal fun CompactionRetainedItem.checkpointItem(): CompactionRetainedItem =
    if (this is IndexEvent.NoSteer.SubagentCreated && prompt.isNotEmpty()) copy(prompt = "") else this

// A retained Steer is history, never evidence of an unfinished inbound.
internal fun CompactionPoint.requiredInbound(): List<CompactionRetainedItem> = emptyList()

internal fun CompactionPoint.collectRetainedItems(): List<CompactionRetainedItem> =
    expandWindow().also { check(!it.ambiguous) }.history.filter { it.isLegacyLeaf() }

internal fun List<CompactionRetainedItem>.essentialHandoffRetainedItems(): List<CompactionRetainedItem> =
    filter { it is IndexEvent.NoSteer.ProgressNote && it.formatRetainedProgressNote() != null }

internal suspend fun KodexAgentStorage.commitRetainedView(
    commits: List<AgentCommit>,
    through: Long,
    revertClock: RevertClock,
    rebuild: (suspend (Long) -> List<AgentCommit>?)? = null,
    write: suspend (List<AgentCommit>, Long) -> Long,
): Long {
    var head = through
    var batch = commits
    while (true) {
        try {
            return write(batch, head)
        } catch (failure: MainTrackFrontierMismatchException) {
            if (!failure.progressDrift || failure.stopped || failure.expectedReplayThrough != head ||
                failure.actual.revertClock != revertClock || failure.actual.turnClock != failure.expectedTurnClock ||
                failure.actual.mainTrackIndex != failure.expectedMainTrackIndex
            ) throw failure
            head = failure.actualHeadIndex?.takeIf { it > head } ?: throw failure
            if (rebuild != null) {
                batch = rebuild(head) ?: throw failure
                continue
            }
            // Legacy Native has no rebuild callback. Preserve the exact remote input
            // boundary on every retry, appending only the uncovered progress once.
            val native = commits.filterIsInstance<CompactionPoint>().singleOrNull() as? CompactionPoint.Native
                ?: throw failure
            if (native.windowState != null || native.retainedItems.any { !it.isLegacyLeaf() }) throw failure
            val window = modelWindowAt(TimelineHead(revertClock, head), setOf(CommitType.IndexEventNoSteer, CommitType.SnapshotAskUser))
            if ((window.checkpoint?.commitIndex ?: 0L) > through) throw failure
            val delta = window.suffix.dropWhile { it.commitIndex <= through }.map { it.commit }
            if (delta.isEmpty() || delta.any { it !is IndexEvent.NoSteer.ProgressNote }) throw failure
            batch = commits.map { if (it is CompactionPoint.Native) CompactionPoint.Pruned(listOf(it) + delta) else it }
        }
    }
}
