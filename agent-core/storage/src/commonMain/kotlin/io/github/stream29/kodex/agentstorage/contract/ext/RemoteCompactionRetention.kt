package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.formatRetainedProgressNote
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.ResponseItem

private const val RemoteCompactionV2RetainedItemTokenBudget: Int = 64_000
private const val ApproximateCharactersPerToken: Int = 4

/**
 * Computes the bounded retained prefix (up to the 64,000-token retention budget) for a new
 * compaction checkpoint covering commits through [upToIndex].
 * ACP session stops are work history, not retained checkpoint items.
 */
public actual suspend fun KodexAgentStorage.buildCompactionRetainedItems(
    upToIndex: Long,
    expectedRevertClock: RevertClock?,
    requiredInbound: List<CompactionRetainedItem>,
): List<CompactionRetainedItem> = selectRetention(
    upToIndex, expectedRevertClock ?: currentHead().revertClock, requiredInbound,
)

private suspend fun KodexAgentStorage.selectRetention(
    upper: Long,
    epoch: RevertClock,
    required: List<CompactionRetainedItem>,
): List<CompactionRetainedItem> {
    require(upper >= 0)
    val point = getLastCommitsIn(1L..upper, setOf(CommitType.CompactionPoint), 1, epoch).lastOrNull()
    val checkpoint = point?.commit as? CompactionPoint
    val through = point?.position
    val lower = through?.commitIndex ?: 1L
    val previous = checkpoint?.collectRetainedItems().orEmpty()
    return selectItems(previous, required) { complete, full, consider ->
        var end = upper
        var limit = 32
        while (end >= lower && !complete()) {
            val types = if (full()) setOf(CommitType.IndexEventSteer) else
                setOf(CommitType.IndexEventNoSteer, CommitType.IndexEventSteer)
            val page = getLastCommitsIn(lower..end, types, limit, epoch)
            if (page.isEmpty()) break
            for (row in page.asReversed()) {
                if (through != null && row.position <= through || complete()) break
                (row.commit as? CompactionRetainedItem)?.let(consider)
            }
            end = page.first().commitIndex - 1
            limit = (limit * 2).coerceAtMost(512)
        }
    }
}

public actual fun CompactionPoint.boundedHistoryPrefix(): List<CompactionRetainedItem> =
    selectItems(collectRetainedItems(), emptyList()) { _, _, _ -> }

private inline fun selectItems(
    previous: List<CompactionRetainedItem>,
    required: List<CompactionRetainedItem>,
    scan: (() -> Boolean, () -> Boolean, (CompactionRetainedItem) -> Unit) -> Unit,
): List<CompactionRetainedItem> {
    val budget = RemoteCompactionV2RetainedItemTokenBudget.toLong()
    val requiredCost = required.sumOf { it.approximateTokenCount().coerceAtLeast(1L) }
    var requiredSlot = required.lastIndex
    val recent = mutableListOf<CompactionRetainedItem>()
    var optionalCost = 0L
    var full = requiredCost >= budget

    // Slots, not values, identify occurrences. Required inputs are the inbound suffix of unfinished work.
    val consider = fun(item: CompactionRetainedItem) {
        if (item is IndexEvent.NoSteer.ProgressNote && (item.systemNotice || item.message == "History reverted.")) return
        if (requiredSlot >= 0 && item.commitType == CommitType.IndexEventSteer && item == required[requiredSlot]) {
            requiredSlot--
            recent += item
            return
        }
        if (full) return
        val candidate = when (item) {
            is IndexEvent.NoSteer.SubagentCreated -> item.copy(prompt = "")
            else -> item
        }
        val cost = candidate.approximateTokenCount().coerceAtLeast(1L)
        if (requiredCost + optionalCost + cost > budget) {
            full = true
            return
        }
        optionalCost += cost
        recent += candidate
    }

    val complete = { full && requiredSlot < 0 }
    scan(complete, { full }, consider)
    for (item in previous.asReversed()) {
        if (complete()) break
        consider(item)
    }
    return required.take(requiredSlot + 1) + recent.asReversed()
}

private fun CompactionRetainedItem.approximateTokenCount(): Long =
    when (this) {
        is StableUserMessage -> content.textTokenCount()
        is IndexEvent.NoSteer.ProgressNote -> formatRetainedProgressNote().orEmpty().approximateTokenCount()
        is StableScheduleEvent -> promptText.approximateTokenCount()
        is IndexEvent.NoSteer.SubagentCreated -> notice.approximateTokenCount()
        is StableAskUserEvent -> (toResponseHistoryItems().single() as ResponseItem.Message).content.textTokenCount()
    }

private fun List<ContentItem>.textTokenCount(): Long =
    sumOf { item ->
        when (item) {
            is ContentItem.InputText -> item.text.approximateTokenCount()
            is ContentItem.OutputText -> item.text.approximateTokenCount()
            is ContentItem.InputImage -> 0L
        }
    }

private fun String.approximateTokenCount(): Long =
    ((length.toLong() + ApproximateCharactersPerToken - 1) / ApproximateCharactersPerToken)

private fun CompactionPoint.collectRetainedItems(): List<CompactionRetainedItem> = when (this) {
    is CompactionPoint.Pruned -> items.flatMap {
        when (it) {
            is CompactionRetainedItem -> listOf(it)
            is CompactionPoint -> it.collectRetainedItems()
            else -> emptyList()
        }
    }
    is CompactionPoint.Repaired -> items.flatMap {
        when (it) {
            is CompactionRetainedItem -> listOf(it)
            is CompactionPoint -> it.collectRetainedItems()
            else -> emptyList()
        }
    }
    else -> retainedItems
}

public actual fun List<CompactionRetainedItem>.essentialHandoffRetainedItems(): List<CompactionRetainedItem> =
    filter { it is IndexEvent.NoSteer.ProgressNote && !it.systemNotice }

public actual suspend fun KodexAgentStorage.commitRetainedView(
    commits: List<AgentCommit>,
    through: Long,
    epoch: RevertClock,
    validate: suspend (List<AgentCommit>) -> Unit,
    rebuild: (suspend (Long) -> List<AgentCommit>)?,
    write: suspend (List<AgentCommit>, Long) -> Long,
): Long {
    var head = through
    var batch = commits
    while (true) {
        try {
            return write(batch, head)
        } catch (failure: MainTrackFrontierMismatchException) {
            if (!failure.progressDrift || failure.expectedReplayThrough != head || failure.actual.revertClock != epoch) throw failure
            if (rebuild == null && commits.any {
                    it is CompactionPoint &&
                        it !is CompactionPoint.Native &&
                        it !is CompactionPoint.Summary &&
                        it !is CompactionPoint.Handoff
                }
            ) throw failure
            head = failure.actualHeadIndex?.takeIf { it > head } ?: throw failure
        }
        batch = rebuild?.invoke(head) ?: commits.map { item ->
            when {
                item is CompactionPoint -> {
                    val required = item.retainedItems.filter { it.commitType == CommitType.IndexEventSteer }
                    val retained = buildCompactionRetainedItems(head, epoch, required)
                    when (item) {
                        is CompactionPoint.Summary -> item.copy(retainedItems = retained)
                        is CompactionPoint.Native -> item.copy(retainedItems = retained)
                        is CompactionPoint.Handoff -> {
                            val throughPosition = getLastCommitsIn(head..head, limit = 1, expectedRevertClock = epoch)
                                .lastOrNull()?.position
                            item.copy(
                                cut = item.cut.copy(
                                    throughCommitIndex = throughPosition?.commitIndex ?: item.throughCommitIndex,
                                    throughPartIndex = throughPosition?.partIndex ?: item.throughPartIndex,
                                ),
                                retainedItems = retained.essentialHandoffRetainedItems(),
                            )
                        }
                        else -> item
                    }
                }
                else -> item
            }
        }
        validate(batch)
    }
}
