package io.github.stream29.kodex.cli.history

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexedAgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalRange
import io.github.stream29.kodex.agentstorage.contract.WorkIntervalSummary
import io.github.stream29.kodex.agentstorage.contract.getCommitAtOrBefore
import io.github.stream29.kodex.app.history.contract.HistoryRowKey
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
        val messageCommitCount: Int = 0,
    ) : HistoryProjectionItem {
        init {
            require(itemCount >= 0 && messageCommitCount >= 0 && (itemCount > 0 || messageCommitCount > 0))
            require(!indexRange.isEmpty())
        }
    }

    data class MessageCommitGroup(
        val key: HistoryRowKey,
        val message: String,
        val createdAt: Instant,
        val workIndexRange: IntRange,
        val workItemCount: Int,
        val elapsed: Duration,
    ) : HistoryProjectionItem
}

internal data class LoadedHistoryChunk(
    val items: List<HistoryProjectionItem>,
    /** Inclusive index of the next older visible group, if known. */
    val nextOlderIndex: Int?,
    val openMessageIndex: Int? = null,
    val sealedThrough: Int = -1,
    val openMessageSummary: OpenMessageCommitSummary? = null,
)

internal data class OpenMessageCommitSummary(val commitIndex: Int, val workItemCount: Int, val elapsed: Duration)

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
    previousOpenMessage: Int? = null,
    previousOpenWork: HistoryItemDescriptor? = null,
): LoadedHistoryChunk {
    require(snapshotIndex >= fromInclusive)
    return projectPage(
        (newerThan?.plus(1) ?: 0)..fromInclusive, snapshotIndex, size, backward = true,
        clock, previousOpenMessage, previousOpenWork,
    )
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
    previousOpenMessage: Int? = null,
    previousOpenWork: HistoryItemDescriptor? = null,
): LoadedHistoryChunk? = readForward(afterExclusive, snapshotIndex, HistoryPaging.PageSize, clock, previousOpenMessage, previousOpenWork)

private suspend fun KodexAgentStorage.readForward(
    afterExclusive: Int,
    snapshotIndex: Int,
    size: Int,
    clock: RevertClock?,
    previousOpenMessage: Int? = null,
    previousOpenWork: HistoryItemDescriptor? = null,
): LoadedHistoryChunk? {
    if (afterExclusive >= snapshotIndex) return null
    return projectPage(
        (afterExclusive + 1)..snapshotIndex, snapshotIndex, size, backward = false,
        clock, previousOpenMessage, previousOpenWork,
    )
        .takeIf { it.items.isNotEmpty() }
        ?.copy(nextOlderIndex = afterExclusive.takeIf { it >= 0 })
}

/**
 * Independent rows never seal work merely by appearing in a page. The last Index record at
 * the requested snapshot separates open work from work owned by a collapsed group. Each query
 * limits distinct indexes (not records), then the merge applies the page budget to whole groups.
 */
private suspend fun KodexAgentStorage.projectPage(
    requestedRange: IntRange,
    snapshotIndex: Int,
    size: Int,
    backward: Boolean,
    clock: RevertClock?,
    previousOpenMessage: Int?,
    previousOpenWork: HistoryItemDescriptor?,
): LoadedHistoryChunk {
    require(size in 1 until Int.MAX_VALUE)
    if (requestedRange.isEmpty()) return LoadedHistoryChunk(emptyList(), null)
    suspend fun read(range: IntRange, types: Set<AgentCommitType>, limit: Int): List<IndexedAgentCommit> =
        if (range.isEmpty()) emptyList()
        else if (backward) getLastCommitsIn(range, types, limit, clock)
        else getFirstCommitsIn(range, types, limit, clock)

    val latestAnchor = getLastCommitsIn(0..snapshotIndex, AgentCommitType.IndexTypes, 1, clock).lastOrNull()
    val openFrom = (latestAnchor?.index ?: -1) + 1
    val latestMessage = if (openFrom <= snapshotIndex && requestedRange.last >= openFrom) {
        getLastCommitsIn(openFrom..snapshotIndex, AgentCommitType.MessageCommitTypes, 1, clock).lastOrNull()
    } else null
    // A newly sealed note replaces its old flat row and actions. Reproject the overlap so
    // independent rows keep the same causal order. Overlap does not consume the forward budget.
    val rewind = previousOpenMessage?.takeIf {
        it in openFrom until requestedRange.first && latestMessage != null && it < latestMessage.index
    }
    val range = (rewind ?: requestedRange.first)..requestedRange.last
    val overlap = if (!backward && rewind != null) rewind until requestedRange.first else IntRange.EMPTY
    val independent = read(if (overlap.isEmpty()) range else requestedRange, IndependentRowTypes, size + 1) +
        read(overlap, IndependentRowTypes, Int.MAX_VALUE)
    val messages = latestMessage?.let {
        read(maxOf(openFrom, range.first)..minOf(it.index, range.last), AgentCommitType.MessageCommitTypes, size + 1)
    }.orEmpty()
    val openSearchStart = if (!backward && range.first > openFrom && previousOpenWork == null) range.first - 1 else range.first
    val firstMessage = latestMessage?.takeIf { openSearchStart <= it.index }?.let {
        getFirstCommitsIn(openFrom..it.index, AgentCommitType.MessageCommitTypes, 1, clock).first()
    }
    val leading = if (latestMessage == null || firstMessage != null) read(
        maxOf(openFrom, openSearchStart)..(firstMessage?.let { minOf(range.last, it.index - 1) } ?: range.last),
        AgentCommitType.WorkTypes, size + 1,
    ) else emptyList()
    val tail = latestMessage?.let {
        read(maxOf(it.index + 1, openSearchStart)..range.last, AgentCommitType.WorkTypes, size + 1)
    }.orEmpty()
    val open = leading + tail
    val candidates = (independent.asSequence() + open.asSequence() + messages.asSequence())
        .filter { it.index in range }
        .groupBy { it.index }
    val ascending = candidates.keys.sorted()
    val ordered = if (backward) ascending.asReversed() else ascending
    val budget = size + if (overlap.isEmpty()) 0 else ordered.count { it in overlap }
    val indexes = ordered.take(budget).sorted()
    val precedingAnchor = if (indexes.isEmpty()) null
    else if (indexes.first() > 0 && indexes.first() <= (latestAnchor?.index ?: -1)) {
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
    val messageSpans = if (latestMessage == null) emptyList() else {
        val successor = messages.lastOrNull()?.takeIf { it.index < latestMessage.index && it.index in indexes }?.let {
            getFirstCommitsIn((it.index + 1)..latestMessage.index, AgentCommitType.MessageCommitTypes, 1, clock).first()
        }
        messageCommitSpans(messages + listOfNotNull(successor), latestMessage.index)
            .filter { it.row.index in indexes && it.row.index < latestMessage.index }
    }
    val openRange = latestMessage?.takeIf { it.index < snapshotIndex }
        ?.let { WorkIntervalRange(it.index + 1, snapshotIndex) }
    val sealedRanges = anchorRanges.values.toList() + messageSpans.mapNotNull { it.interval }
    val ranges = sealedRanges + listOfNotNull(openRange)
    val summaries = if (ranges.isEmpty()) emptyList() else summarizeWorkIntervals(ranges)
    val openSummary = latestMessage?.let {
        val summary = openRange?.let { summaries.getOrNull(sealedRanges.size) }
        OpenMessageCommitSummary(it.index, summary?.itemCount ?: 0, elapsedBetween(it.createdAt, summary?.lastCreatedAt))
    }
    if (indexes.isEmpty()) return LoadedHistoryChunk(emptyList(), null, latestMessage?.index, openFrom - 1, openSummary)
    val groupSummaries = anchorRanges.keys.zip(summaries.take(anchorRanges.size)).toMap()
    val messageGroups = messageSpans
        .toGroups(summaries.drop(anchorRanges.size).take(sealedRanges.size - anchorRanges.size))
        .associateBy { it.key }

    var previousIndexTime = precedingAnchor?.createdAt
    val precedingMessage = latestMessage?.takeIf { it.index < indexes.first() }
    val startsInWork = latestMessage == null || precedingMessage != null ||
        (firstMessage != null && indexes.first() < firstMessage.index)
    var previousWorkTime = open.lastOrNull {
        it.index < indexes.first() && (precedingMessage == null || it.index > precedingMessage.index)
    }?.createdAt
        ?: if (startsInWork && indexes.first() > openFrom && indexes.any { it >= openFrom }) {
            val from = precedingMessage?.index?.plus(1) ?: openFrom
            val end = minOf(indexes.first(), firstMessage?.index?.takeIf { precedingMessage == null } ?: indexes.first())
            val predecessorRange = from until end
            previousOpenWork?.takeIf { it.index in predecessorRange }?.createdAt
                ?: readPreviousWork(predecessorRange, clock)?.createdAt
        } else null
    if (previousWorkTime == null) previousWorkTime = precedingMessage?.createdAt ?: latestAnchor?.createdAt
    val durationResolver = HistoryTurnDurationResolver(this)
    var firstUserTime: Instant? = (precedingAnchor?.commit as? StableUserMessage)?.let { precedingAnchor.createdAt }
    var knownTurnStart = precedingAnchor == null || precedingAnchor.commit.commitType in AgentCommitType.TurnTerminalTypes
    val groups = indexes.map { index ->
        buildList {
            val summary = groupSummaries[index]
            val first = summary?.firstIndex
            val last = summary?.lastIndex
            if (first != null && last != null && (summary.itemCount > 0 || summary.messageCommitCount > 0)) {
                add(HistoryProjectionItem.WorkGroup(
                    first..last, summary.itemCount, elapsedBetween(previousIndexTime, summary.lastCreatedAt), index,
                    summary.messageCommitCount,
                ))
                previousIndexTime = summary.lastCreatedAt
            }
            for (row in candidates.getValue(index).sortedBy { it.ordinal }) {
                val messageGroup = messageGroups[HistoryRowKey(index, row.ordinal)]
                if (messageGroup != null) {
                    add(messageGroup)
                    continue
                }
                val event = row.commit
                val isIndex = event is IndexCommit
                val isWork = event.commitType in AgentCommitType.WorkTypes
                val silentTurnSeal = event is StableAssistantMessage && event.isSilentTurnSeal()
                val elapsed = elapsedBetween(
                    when {
                        isIndex -> previousIndexTime
                        isWork -> previousWorkTime
                        else -> null
                    },
                    row.createdAt,
                )
                val duration = if (event is StableAssistantMessage && event.isFinal() && !silentTurnSeal) {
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
                if (isWork || event is StableMessageCommit) previousWorkTime = row.createdAt
                if (silentTurnSeal) continue
                add(HistoryProjectionItem.Stable(event.toHistoryItemDescriptor(
                    index, if (isWork) HistoryItemSource.Work else HistoryItemSource.Index,
                    elapsed, row.createdAt, duration, ordinal = row.ordinal,
                )))
            }
        }
    }
    return LoadedHistoryChunk(
        groups.asReversed().flatMap { it.asReversed() },
        ordered.getOrNull(budget),
        latestMessage?.index,
        openFrom - 1,
        openSummary,
    )
}

private suspend fun KodexAgentStorage.readPreviousWork(range: IntRange, clock: RevertClock?): IndexedAgentCommit? =
    if (range.isEmpty()) null else getLastCommitsIn(range, AgentCommitType.WorkTypes, 1, clock).lastOrNull()

internal data class MessageCommitSpan(val row: IndexedAgentCommit, val interval: WorkIntervalRange?)

/** The next note seals this note's actions; an index anchor seals the final note in a WorkGroup. */
internal fun messageCommitSpans(messages: List<IndexedAgentCommit>, endIndex: Int): List<MessageCommitSpan> =
    messages.mapIndexed { position, row ->
        val end = messages.getOrNull(position + 1)?.index?.minus(1) ?: endIndex
        MessageCommitSpan(row, if (end > row.index) WorkIntervalRange(row.index + 1, end) else null)
    }

internal fun List<MessageCommitSpan>.toGroups(summaries: List<WorkIntervalSummary>): List<HistoryProjectionItem.MessageCommitGroup> {
    val remaining = summaries.iterator()
    return map { (row, interval) ->
        val summary = interval?.let { remaining.next() }
        HistoryProjectionItem.MessageCommitGroup(
            HistoryRowKey(row.index, row.ordinal),
            (row.commit as StableMessageCommit).message, row.createdAt, interval?.toIntRange() ?: IntRange.EMPTY,
            summary?.itemCount ?: 0, elapsedBetween(row.createdAt, summary?.lastCreatedAt),
        )
    }.also { check(!remaining.hasNext()) }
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

internal fun StableAssistantMessage.isSilentTurnSeal(): Boolean = isFinal() && content.isEmpty() && alertKind == null
