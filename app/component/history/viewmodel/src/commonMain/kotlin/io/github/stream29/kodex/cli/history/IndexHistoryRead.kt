package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.openai.MessagePhase
import kotlin.time.Duration
import kotlin.time.Instant

internal sealed interface HistoryProjectionItem {
    data class Stable(val descriptor: HistoryItemDescriptor) : HistoryProjectionItem

    /** A virtual row in the sealing index group; the range addresses its actual work children. */
    data class WorkGroup(
        val indexRange: IntRange,
        val itemCount: Int,
        val elapsed: Duration,
        val anchorIndex: Int = indexRange.last,
    ) : HistoryProjectionItem {
        init {
            require(itemCount > 0)
            require(!indexRange.isEmpty())
        }
    }
}

internal data class LoadedHistoryChunk(
    val items: List<HistoryProjectionItem>,
    /** Inclusive index of the next older visible group, if known. */
    val nextOlderIndex: Int?,
)

private val IndependentRowTypes = AgentCommitType.IndexTypes + setOf(AgentCommitType.Retry, AgentCommitType.Error)

internal suspend fun KodexAgentStorage.readHistoryChunk(
    fromInclusive: Int,
    snapshotIndex: Int = fromInclusive,
    maxOpenItems: Int = 1,
): LoadedHistoryChunk = readHistoryPage(fromInclusive, snapshotIndex, maxOpenItems)

internal suspend fun KodexAgentStorage.readHistoryPage(
    fromInclusive: Int,
    snapshotIndex: Int,
    size: Int = HistoryPaging.PageSize,
    newerThan: Int? = null,
    clock: RevertClock? = null,
): LoadedHistoryChunk {
    require(snapshotIndex >= fromInclusive)
    return projectPage((newerThan?.plus(1) ?: 0)..fromInclusive, snapshotIndex, size, backward = true, clock)
}

internal suspend fun KodexAgentStorage.readNewerHistoryChunk(
    afterExclusive: Int,
    snapshotIndex: Int,
    maxOpenItems: Int = 1,
    clock: RevertClock? = null,
): LoadedHistoryChunk? = readForward(afterExclusive, snapshotIndex, maxOpenItems, clock)

internal suspend fun KodexAgentStorage.readNewerHistoryPage(
    afterExclusive: Int,
    snapshotIndex: Int,
    clock: RevertClock? = null,
): LoadedHistoryChunk? = readForward(afterExclusive, snapshotIndex, HistoryPaging.PageSize, clock)

private suspend fun KodexAgentStorage.readForward(
    afterExclusive: Int,
    snapshotIndex: Int,
    size: Int,
    clock: RevertClock?,
): LoadedHistoryChunk? {
    if (afterExclusive >= snapshotIndex) return null
    return projectPage((afterExclusive + 1)..snapshotIndex, snapshotIndex, size, backward = false, clock)
        .takeIf { it.items.isNotEmpty() }
        ?.copy(nextOlderIndex = afterExclusive.takeIf { it >= 0 })
}

/**
 * Independent rows never seal work merely by appearing in a page. The last Index record at
 * the requested snapshot separates open work from work owned by a collapsed group. Each query
 * limits distinct indexes (not records), then the merge applies the page budget to whole groups.
 */
private suspend fun KodexAgentStorage.projectPage(
    range: IntRange,
    snapshotIndex: Int,
    size: Int,
    backward: Boolean,
    clock: RevertClock?,
): LoadedHistoryChunk {
    require(size in 1 until Int.MAX_VALUE)
    if (range.isEmpty()) return LoadedHistoryChunk(emptyList(), null)
    suspend fun read(range: IntRange, types: Set<AgentCommitType>, limit: Int): List<IndexedAgentCommit> =
        if (range.isEmpty()) emptyList()
        else if (backward) getLastCommitsIn(range, types, limit, clock)
        else getFirstCommitsIn(range, types, limit, clock)

    val latestAnchor = getLastCommitsIn(0..snapshotIndex, AgentCommitType.IndexTypes, 1, clock).lastOrNull()
    val independent = read(range, IndependentRowTypes, size + 1)
    val openFrom = (latestAnchor?.index ?: -1) + 1
    val openSearchStart = if (!backward && range.first > openFrom) range.first - 1 else range.first
    val open = read(maxOf(openFrom, openSearchStart)..range.last, AgentCommitType.WorkTypes, size + 1)
    val candidates = (independent.asSequence() + open.asSequence())
        .filter { it.index in range }
        .groupBy { it.index }
    val ascending = candidates.keys.sorted()
    val ordered = if (backward) ascending.asReversed() else ascending
    val indexes = ordered.take(size).sorted()
    if (indexes.isEmpty()) return LoadedHistoryChunk(emptyList(), null)

    val precedingAnchor = if (indexes.first() > 0 && indexes.first() <= (latestAnchor?.index ?: -1)) {
        getLastCommitsIn(0 until indexes.first(), AgentCommitType.IndexTypes, 1, clock).lastOrNull()
    } else latestAnchor?.takeIf { it.index < indexes.first() }
    val anchorRanges = buildMap<Int, WorkIntervalRange> {
        var from = (precedingAnchor?.index ?: -1) + 1
        for (index in indexes) {
            if (candidates.getValue(index).none { it.commit is IndexCommit }) continue
            put(index, WorkIntervalRange(from, index))
            from = index + 1
        }
    }
    val summaries = if (anchorRanges.isEmpty()) emptyMap() else
        anchorRanges.keys.zip(summarizeWorkIntervals(anchorRanges.values.toList())).toMap()

    var previousIndexTime = precedingAnchor?.createdAt
    var previousWorkTime = open.lastOrNull { it.index < indexes.first() }?.createdAt
        ?: if (indexes.first() > openFrom && indexes.any { it >= openFrom }) {
            getLastCommitsIn(openFrom until indexes.first(), AgentCommitType.WorkTypes, 1, clock)
                .lastOrNull()?.createdAt ?: latestAnchor?.createdAt
        } else latestAnchor?.createdAt
    val durationResolver = HistoryTurnDurationResolver(this)
    var firstUserTime: Instant? = (precedingAnchor?.commit as? StableUserMessage)?.let { precedingAnchor.createdAt }
    var knownTurnStart = precedingAnchor == null || precedingAnchor.commit.commitType in AgentCommitType.TurnTerminalTypes
    val groups = indexes.map { index ->
        buildList {
            val summary = summaries[index]
            val first = summary?.firstIndex
            val last = summary?.lastIndex
            if (first != null && last != null && summary.itemCount > 0) {
                add(HistoryProjectionItem.WorkGroup(
                    first..last, summary.itemCount, elapsedBetween(previousIndexTime, summary.lastCreatedAt), index,
                ))
                previousIndexTime = summary.lastCreatedAt
            }
            for (row in candidates.getValue(index).sortedBy { it.ordinal }) {
                val event = row.commit
                val isIndex = event is IndexCommit
                val isWork = event.commitType in AgentCommitType.WorkTypes
                val elapsed = elapsedBetween(
                    when {
                        isIndex -> previousIndexTime
                        isWork -> previousWorkTime
                        else -> null
                    },
                    row.createdAt,
                )
                val duration = if (event is StableAssistantMessage && event.isFinal()) {
                    if (knownTurnStart) firstUserTime?.let { elapsedBetween(it, row.createdAt) }
                    else firstUserTime?.let { user ->
                        durationResolver.finalDuration(index, row.createdAt, clock) ?: elapsedBetween(user, row.createdAt)
                    } ?: durationResolver.finalDuration(index, row.createdAt, clock)
                } else null
                if (event is StableUserMessage && firstUserTime == null) firstUserTime = row.createdAt
                if (event.commitType in AgentCommitType.TurnTerminalTypes) {
                    knownTurnStart = true
                    firstUserTime = null
                }
                if (isIndex) previousIndexTime = row.createdAt
                if (isWork) previousWorkTime = row.createdAt
                add(HistoryProjectionItem.Stable(event.toHistoryItemDescriptor(
                    index, if (isWork) HistoryItemSource.Work else HistoryItemSource.Index,
                    elapsed, row.createdAt, duration, ordinal = row.ordinal,
                )))
            }
        }
    }
    return LoadedHistoryChunk(groups.asReversed().flatMap { it.asReversed() }, ordered.getOrNull(size))
}

internal fun elapsedBetween(previousTimestamp: Instant?, currentTimestamp: Instant?): Duration {
    val current = currentTimestamp?.takeIf { it != Instant.DISTANT_PAST } ?: return Duration.ZERO
    val previous = previousTimestamp?.takeIf { it != Instant.DISTANT_PAST } ?: return Duration.ZERO
    return (current - previous).takeIf { it >= Duration.ZERO && it.isFinite() } ?: Duration.ZERO
}

internal class HistoryTurnDurationResolver(private val storage: KodexAgentStorage) {
    suspend fun finalDuration(finalIndex: Int, finalCreatedAt: Instant? = null, clock: RevertClock? = null): Duration? {
        if (finalIndex <= 0) return null
        val start = findTurnStartCommit(finalIndex - 1, clock) ?: return null
        val end = finalCreatedAt ?: storage.getCommitAtOrBefore(finalIndex)?.takeIf { it.index == finalIndex }?.createdAt
        return end?.let { elapsedBetween(start.createdAt, it) }
    }

    suspend fun activeTurnStartTimestamp(atIndex: Int): Instant? =
        findTurnStartCommit(atIndex, null)?.createdAt?.takeIf { it != Instant.DISTANT_PAST }

    private suspend fun findTurnStartCommit(upperInclusive: Int, clock: RevertClock?): IndexedAgentCommit? {
        if (upperInclusive < 0) return null
        val terminal = storage.getLastCommitsIn(
            0..upperInclusive, AgentCommitType.TurnTerminalTypes, 1, clock,
        ).lastOrNull()
        val range = (terminal?.index ?: 0)..upperInclusive
        val user = storage.getFirstCommitsIn(range, setOf(AgentCommitType.UserMessage), 1, clock)
        return user.firstOrNull { terminal == null || it.index > terminal.index || it.ordinal > terminal.ordinal }
            ?: if (terminal != null && user.isNotEmpty() && terminal.index < upperInclusive) {
                storage.getFirstCommitsIn(
                    (terminal.index + 1)..upperInclusive, setOf(AgentCommitType.UserMessage), 1, clock,
                ).firstOrNull()
            } else null
    }
}

internal fun StableAssistantMessage.isFinal(): Boolean = phase != MessagePhase.Commentary
