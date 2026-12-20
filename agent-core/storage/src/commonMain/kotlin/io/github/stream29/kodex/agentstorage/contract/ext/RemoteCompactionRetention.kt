package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.formatRetainedProgressNote
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.PlanItemArg
import io.github.stream29.kodex.openai.StepStatus
import io.github.stream29.kodex.openai.UpdatePlanArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputArgs
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestion
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputQuestionOption
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse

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

internal val CompactionRetainedItem.hasTodo: Boolean get() = when (this) {
    is IndexEvent.NoSteer.ProgressNote -> todo != null && !systemNotice
    is StablePlanUpdate -> result == StablePlanUpdateResult.Success
    is IndexEvent.NoSteer.PlanUpdate -> true
    else -> false
}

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
    val budget = RemoteCompactionV2RetainedItemTokenBudget.toLong()
    val requiredCost = required.sumOf { it.approximateTokenCount().coerceAtLeast(1L) }
    var requiredSlot = required.lastIndex
    val recent = mutableListOf<CompactionRetainedItem>()
    val reserved = mutableSetOf<Int>()
    var optionalCost = 0L
    var latest = -1
    var full = requiredCost >= budget

    // Slots, not values, identify occurrences. Required inputs are the inbound suffix of unfinished work.
    fun consider(item: CompactionRetainedItem) {
        if (item is IndexEvent.NoSteer.ProgressNote && (item.systemNotice ||
                item.todo == null && item.message == "History reverted.")) return
        if (latest < 0 && item.hasTodo) {
            latest = recent.size
            recent += item
            return
        }
        if (requiredSlot >= 0 && item.commitType == CommitType.IndexEventSteer && item == required[requiredSlot]) {
            requiredSlot--
            reserved += recent.size
            recent += item
            return
        }
        if (full) return
        val candidate = when {
            item is IndexEvent.NoSteer.ProgressNote && item.todo != null -> item.copy(todo = null)
            item.hasTodo -> return
            item is IndexEvent.NoSteer.SubagentCreated -> item.copy(prompt = "")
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

    var end = upper
    var limit = 32
    fun complete() = full && latest >= 0 && requiredSlot < 0
    while (end >= lower && !complete()) {
        val types = if (full && requiredSlot < 0) setOf(CommitType.IndexEventNoSteer) else
            setOf(CommitType.IndexEventNoSteer, CommitType.IndexEventSteer)
        val page = getLastCommitsIn(lower..end, types, limit, epoch)
        if (page.isEmpty()) break
        for (row in page.asReversed()) {
            if (through != null && row.position <= through || complete()) break
            (row.commit as? CompactionRetainedItem)?.let(::consider)
        }
        end = page.first().commitIndex - 1
        limit = (limit * 2).coerceAtMost(512)
    }
    for (item in previous.asReversed()) {
        if (complete()) break
        consider(item)
    }
    val snapshot = recent.getOrNull(latest)
    val snapshotCost = snapshot?.approximateTokenCount()?.coerceAtLeast(1L) ?: 0L
    require(snapshotCost <= budget) { "The latest todo exceeds the retention budget; read the original history." }
    var remaining = budget - requiredCost - snapshotCost
    val selected = mutableListOf<CompactionRetainedItem>()
    for ((slot, item) in recent.withIndex()) {
        if (slot == latest) {
            selected += item
        } else if (slot in reserved) {
            selected += item
        } else {
            val cost = item.approximateTokenCount().coerceAtLeast(1L)
            if (cost <= remaining) {
                remaining -= cost
                selected += item
            }
        }
    }
    return required.take(requiredSlot + 1) + selected.asReversed()
}

private fun CompactionRetainedItem.approximateTokenCount(): Long =
    when (this) {
        is StableUserMessage -> content.textTokenCount()
        is IndexEvent.NoSteer.ProgressNote -> formatRetainedProgressNote().orEmpty().approximateTokenCount()
        is StableScheduleEvent -> promptText.approximateTokenCount()
        is IndexEvent.NoSteer.SubagentCreated -> notice.approximateTokenCount()
        is StableAskUserEvent ->
            (
                24L +
                    askId.value.decimalDigitCount() +
                    arguments.approximateTokenCount() +
                    response.approximateTokenCount()
                )
        is StablePlanUpdate -> arguments.approximateTokenCount() +
            ((result as? StablePlanUpdateResult.Failure)?.message ?: PlanUpdatedOutput).approximateTokenCount()
        is IndexEvent.NoSteer.PlanUpdate ->
            arguments.approximateTokenCount() +
                PlanUpdatedOutput.approximateTokenCount()
    }

private fun UpdatePlanArgs.approximateTokenCount(): Long =
    (
        16L +
            (explanation?.approximateTokenCount() ?: 0L) +
            plan.sumOf(PlanItemArg::approximateTokenCount)
        )

private fun PlanItemArg.approximateTokenCount(): Long =
    24L +
        step.approximateTokenCount() +
        when (status) {
            StepStatus.Pending -> 2L
            StepStatus.InProgress -> 3L
            StepStatus.Completed -> 3L
        }

private fun RequestUserInputArgs.approximateTokenCount(): Long =
    (
        24L +
            questions.sumOf(RequestUserInputQuestion::approximateTokenCount) +
            (autoResolutionMs?.decimalDigitCount() ?: 0L)
        )

private fun RequestUserInputQuestion.approximateTokenCount(): Long =
    32L +
        id.approximateTokenCount() +
        header.approximateTokenCount() +
        question.approximateTokenCount() +
        (if (isOther) 12L else 0L) +
        (if (isSecret) 12L else 0L) +
        (options?.let { values ->
            12L +
                values.sumOf(RequestUserInputQuestionOption::approximateTokenCount) +
                (values.size - 1).coerceAtLeast(0)
        } ?: 0L)

private fun RequestUserInputQuestionOption.approximateTokenCount(): Long =
    16L + label.approximateTokenCount() + description.approximateTokenCount()

private fun RequestUserInputResponse.approximateTokenCount(): Long =
    (
        16L +
            answers.entries.sumOf { (key, answer) ->
                4L + key.approximateTokenCount() + answer.approximateTokenCount()
            }
        )

private fun RequestUserInputAnswer.approximateTokenCount(): Long =
    16L +
        answers.sumOf { answer -> answer.approximateTokenCount() } +
        (answers.size - 1).coerceAtLeast(0)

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

private fun Long.decimalDigitCount(): Long {
    var value = this
    var digits = 1L
    if (value < 0) {
        digits += 1
        value = -value
    }
    while (value >= 10) {
        value /= 10
        digits += 1
    }
    return digits
}

private const val PlanUpdatedOutput: String = "Plan updated"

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

private fun List<CompactionRetainedItem>.essentialHandoffRetention(): List<CompactionRetainedItem> =
    filter { item ->
        when (item) {
            is IndexEvent.NoSteer.ProgressNote -> !item.systemNotice
            is IndexEvent.NoSteer.PlanUpdate -> true
            is StablePlanUpdate -> item.result == StablePlanUpdateResult.Success
            else -> false
        }
    }

public actual suspend fun KodexAgentStorage.commitRetainedView(
    commits: List<AgentCommit>,
    through: Long,
    epoch: RevertClock,
    validate: suspend (List<AgentCommit>) -> Unit,
    write: suspend (List<AgentCommit>, Long) -> Long,
): Long {
    var head = through
    var batch = commits
    while (true) {
        try {
            return write(batch, head)
        } catch (failure: MainTrackFrontierMismatchException) {
            if (!failure.progressDrift || failure.expectedReplayThrough != head || failure.actual.revertClock != epoch) throw failure
            if (commits.any {
                    it is CompactionPoint &&
                        it !is CompactionPoint.Native &&
                        it !is CompactionPoint.Summary &&
                        it !is CompactionPoint.Handoff
                }
            ) throw failure
            head = failure.actualHeadIndex?.takeIf { it > head } ?: throw failure
        }
        batch = commits.map { item ->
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
                                throughCommitIndex = throughPosition?.commitIndex ?: item.throughCommitIndex,
                                throughPartIndex = throughPosition?.partIndex ?: item.throughPartIndex,
                                retainedItems = retained.essentialHandoffRetention(),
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
