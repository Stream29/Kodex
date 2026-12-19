package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSwitchHandoff
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.SwitchMode
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontierMismatchException
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.formatRetainedProgressNote
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.isSystemNotice
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdateResult
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableScheduleEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSubagentCreatedEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.position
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
    upToIndex: Int,
    expectedRevertClock: RevertClock?,
    requiredInbound: List<CompactionRetainedItem>,
): List<CompactionRetainedItem> = selectRetention(
    upToIndex, expectedRevertClock ?: currentHead().revertClock, requiredInbound,
)

public actual suspend fun KodexAgentStorage.handoffProgressAt(
    index: Int,
    expectedRevertClock: RevertClock,
    nativeOnly: Boolean,
): List<StableMessageCommit> = selectRetention(
    index, expectedRevertClock, emptyList(), progressOnly = true, nativeOnly = nativeOnly,
).filterIsInstance<StableMessageCommit>()

internal val CompactionRetainedItem.hasTodo: Boolean get() = when (this) {
    is StableMessageCommit -> todo != null && !isSystemNotice
    is StablePlanUpdate -> result == StablePlanUpdateResult.Success
    is StableAcpPlanUpdate -> true
    else -> false
}

private val todoTypes = AgentCommitType.MessageCommitTypes + AgentCommitType.PlanUpdate + AgentCommitType.AcpPlanUpdate

private suspend fun KodexAgentStorage.selectRetention(
    upper: Int,
    epoch: RevertClock,
    required: List<CompactionRetainedItem>,
    progressOnly: Boolean = false,
    nativeOnly: Boolean = false,
): List<CompactionRetainedItem> {
    require(upper >= 0)
    val point = getLastCommitsIn(0..upper, AgentCommitType.CompactionCheckpointTypes, 1, epoch).lastOrNull()
    val checkpoint = point?.commit as? CompactionCheckpoint
    val through = checkpoint?.handoff?.through ?: point?.position
    val lower = through?.index ?: 0
    val previous = checkpoint?.retainedItems.orEmpty()
    val budget = RemoteCompactionV2RetainedItemTokenBudget.toLong()
    val requiredCost = required.sumOf { it.approximateTokenCount().coerceAtLeast(1L) }
    var requiredSlot = required.lastIndex
    val recent = mutableListOf<CompactionRetainedItem>()
    val reserved = mutableSetOf<Int>()
    var optionalCost = 0L
    var latest = -1
    var full = nativeOnly || requiredCost >= budget

    // Slots, not values, identify occurrences. Required inputs are the inbound suffix of unfinished work.
    fun consider(item: CompactionRetainedItem) {
        if (item is StableMessageCommit && (item.isSystemNotice ||
                item.todo == null && !item.acpNative && item.message == "History reverted.")) return
        if (latest < 0 && item.hasTodo) {
            latest = recent.size
            recent += item
            return
        }
        if (requiredSlot >= 0 && item.commitType in AgentCommitType.InboundSteerTypes && item == required[requiredSlot]) {
            requiredSlot--
            reserved += recent.size
            recent += item
            return
        }
        if (full || progressOnly && item !is StableMessageCommit) return
        val candidate = when {
            item is StableMessageCommit && item.todo != null -> item.copy(todo = null)
            item.hasTodo -> return
            item is StableSubagentCreatedEvent -> item.copy(prompt = "")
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
        val types = when {
            !full && !progressOnly -> AgentCommitType.CompactionRetainedTypes
            requiredSlot >= 0 -> todoTypes + (AgentCommitType.CompactionRetainedTypes intersect AgentCommitType.InboundSteerTypes)
            else -> todoTypes
        }
        val page = getLastCommitsIn(lower..end, types, limit, epoch)
        if (page.isEmpty()) break
        for (row in page.asReversed()) {
            if (through != null && row.position <= through || complete()) break
            consider(row.commit as CompactionRetainedItem)
        }
        end = page.first().index - 1
        limit = (limit * 2).coerceAtMost(512)
    }
    if (!progressOnly) for (item in previous.asReversed()) {
        if (complete()) break
        consider(item)
    }
    val snapshot = recent.getOrNull(latest)
    if (nativeOnly) {
        val note = snapshot as? StableMessageCommit ?: return emptyList()
        val prior = previous.lastOrNull { it.hasTodo }
        return when {
            note.todo.isNullOrEmpty() -> if (prior != null) listOf(note) else emptyList()
            note.acpNative -> listOf(note)
            else -> emptyList()
        }
    }
    val snapshotCost = snapshot?.approximateTokenCount()?.coerceAtLeast(1L) ?: 0L
    require(snapshotCost <= budget) { "The latest todo exceeds the retention budget; read the original history." }
    var remaining = budget - requiredCost - snapshotCost
    val selected = mutableListOf<CompactionRetainedItem>()
    for ((slot, item) in recent.withIndex()) {
        if (slot == latest) {
            if (!progressOnly || item is StableMessageCommit) selected += item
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
        is StableMessageCommit -> formatRetainedProgressNote().orEmpty().approximateTokenCount()
        is StableScheduleEvent -> promptText.approximateTokenCount()
        is StableSubagentCreatedEvent -> notice.approximateTokenCount()
        is StableAskUserEvent ->
            (
                24L +
                    askId.value.decimalDigitCount() +
                    arguments.approximateTokenCount() +
                    response.approximateTokenCount()
                )
        is StablePlanUpdate -> arguments.approximateTokenCount() +
            ((result as? StablePlanUpdateResult.Failure)?.message ?: PlanUpdatedOutput).approximateTokenCount()
        is StableAcpPlanUpdate ->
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

public actual suspend fun KodexAgentStorage.commitRetainedView(
    commits: List<AgentCommit>,
    through: Int,
    epoch: RevertClock,
    validate: suspend (List<AgentCommit>) -> Unit,
    write: suspend (List<AgentCommit>, Int) -> Int,
): Int {
    var head = through
    var batch = commits
    while (true) {
        try {
            return write(batch, head)
        } catch (failure: MainTrackFrontierMismatchException) {
            if (!failure.progressDrift || failure.expectedReplayThrough != head || failure.actual.revertClock != epoch) throw failure
            head = failure.actualHeadIndex?.takeIf { it > head } ?: throw failure
        }
        batch = commits.map { item ->
            when {
                item is CompactionCheckpoint -> {
                    val required = item.retainedItems.filter { it.commitType in AgentCommitType.InboundSteerTypes }
                    val retained = buildCompactionRetainedItems(head, epoch, required)
                    when (item) {
                        is StableSummaryCompaction -> item.copy(retainedItems = retained)
                        is StableContextCompaction -> item.copy(retainedItems = retained)
                    }
                }
                item is StableSwitchHandoff && (item.progress.isNotEmpty() || item.clipped.isNotEmpty()) ->
                    item.copy(progress = handoffProgressAt(head, epoch, nativeOnly = item.mode != SwitchMode.Clip))
                else -> item
            }
        }
        validate(batch)
    }
}
