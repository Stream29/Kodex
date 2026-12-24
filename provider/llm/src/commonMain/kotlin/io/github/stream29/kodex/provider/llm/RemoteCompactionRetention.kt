package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.estimateHistoryItemsTokens
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toCompactionRetainedResponseHistoryItems
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.contract.RevertClock

private const val RemoteCompactionV2RetainedItemTokenBudget: Int = 64_000

/**
 * Computes the bounded retained prefix (up to the 64,000-token retention budget) for a new
 * compaction checkpoint covering commits through [upToIndex].
 * ACP session stops are work history, not retained checkpoint items.
 */
internal suspend fun KodexAgentStorage.buildCompactionRetainedItems(
    upToIndex: Long,
    expectedRevertClock: RevertClock? = null,
    requiredInbound: List<CompactionRetainedItem> = emptyList(),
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

internal fun CompactionPoint.boundedHistoryPrefix(): List<CompactionRetainedItem> =
    selectItems(collectRetainedItems(), emptyList()) { _, _, _ -> }

private inline fun selectItems(
    previous: List<CompactionRetainedItem>,
    required: List<CompactionRetainedItem>,
    scan: (() -> Boolean, () -> Boolean, (CompactionRetainedItem) -> Unit) -> Unit,
): List<CompactionRetainedItem> {
    var optionalBudget = RemoteCompactionV2RetainedItemTokenBudget.toLong()
    for (item in required) {
        val cost = item.retainedTokenCount()
        optionalBudget = if (cost >= optionalBudget) 0L else optionalBudget - cost
    }
    var requiredSlot = required.lastIndex
    val recent = mutableListOf<CompactionRetainedItem>()

    // Slots, not values, identify occurrences. Required inputs are the inbound suffix of unfinished work.
    val consider = fun(item: CompactionRetainedItem) {
        if (item is IndexEvent.NoSteer.ProgressNote && (item.systemNotice || item.message == "History reverted.")) return
        if (requiredSlot >= 0 && item.commitType == CommitType.IndexEventSteer && item == required[requiredSlot]) {
            requiredSlot--
            recent += item
            return
        }
        if (optionalBudget == 0L) return
        val candidate = when (item) {
            is IndexEvent.NoSteer.SubagentCreated -> item.copy(prompt = "")
            else -> item
        }
        val cost = candidate.retainedTokenCount()
        if (cost > optionalBudget) {
            optionalBudget = 0L
            return
        }
        optionalBudget -= cost
        recent += candidate
    }

    val full = { optionalBudget == 0L }
    val complete = { full() && requiredSlot < 0 }
    scan(complete, full, consider)
    for (item in previous.asReversed()) {
        if (complete()) break
        consider(item)
    }
    return required.take(requiredSlot + 1) + recent.asReversed()
}

private fun CompactionRetainedItem.retainedTokenCount(): Long =
    estimateHistoryItemsTokens(toCompactionRetainedResponseHistoryItems()).coerceAtLeast(1L)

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

internal fun List<CompactionRetainedItem>.essentialHandoffRetainedItems(): List<CompactionRetainedItem> =
    filter { it is IndexEvent.NoSteer.ProgressNote && !it.systemNotice }

internal suspend fun KodexAgentStorage.commitRetainedView(
    commits: List<AgentCommit>,
    through: Long,
    epoch: RevertClock,
    validate: suspend (List<AgentCommit>) -> Unit = {},
    rebuild: (suspend (Long) -> List<AgentCommit>)? = null,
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
