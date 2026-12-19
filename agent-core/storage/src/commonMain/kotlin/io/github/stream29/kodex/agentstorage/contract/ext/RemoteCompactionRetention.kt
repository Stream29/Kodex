package io.github.stream29.kodex.agentstorage.contract.ext

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionRetainedItem
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpPlanUpdate
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAskUserEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.formatRetainedProgressNote
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.isSystemNotice
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StablePlanUpdate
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
): List<CompactionRetainedItem> {
    require(upToIndex >= 0) { "Index $upToIndex must be non-negative." }

    val revertClock = expectedRevertClock ?: currentHead().revertClock
    val previousPoint = getLastCommitsIn(
        range = 0..upToIndex,
        types = AgentCommitType.CompactionCheckpointTypes,
        limit = 1,
        expectedRevertClock = revertClock,
    ).lastOrNull()
    val previousCompaction = previousPoint?.commit as? CompactionCheckpoint
    val through = previousCompaction?.handoff?.through ?: previousPoint?.position
    val lowerBound = through?.index ?: 0

    var usedTokens = 0L
    val retainedReversed = mutableListOf<CompactionRetainedItem>()

    fun tryRetain(item: CompactionRetainedItem): Boolean {
        if (item is StableMessageCommit && item.isSystemNotice) return true
        val next = usedTokens + item.approximateTokenCount().coerceAtLeast(1)
        if (next <= RemoteCompactionV2RetainedItemTokenBudget) {
            usedTokens = next
            // The original history row owns the prompt; checkpoints retain the creation notice only.
            retainedReversed += if (item is StableSubagentCreatedEvent && item.prompt.isNotEmpty()) item.copy(prompt = "") else item
            return true
        }
        return false
    }

    var upperBound = upToIndex
    var groupsPerPage = 32
    while (upperBound >= lowerBound) {
        val page = getLastCommitsIn(
            range = lowerBound..upperBound,
            types = AgentCommitType.CompactionRetainedTypes,
            limit = groupsPerPage,
            expectedRevertClock = revertClock,
        )
        if (page.isEmpty()) break
        for (record in page.asReversed()) {
            if (through != null && record.position <= through) break
            val item = record.commit as? CompactionRetainedItem ?: continue
            if (!tryRetain(item)) {
                retainedReversed.reverse()
                return retainedReversed
            }
        }
        val oldestFetchedIndex = page.first().index
        if (oldestFetchedIndex <= lowerBound) break
        upperBound = oldestFetchedIndex - 1
        if (groupsPerPage < 512) groupsPerPage *= 2
    }

    if (previousCompaction != null) {
        val priorItems = previousCompaction.retainedItems
        for (i in priorItems.indices.reversed()) {
            if (!tryRetain(priorItems[i])) {
                retainedReversed.reverse()
                return retainedReversed
            }
        }
    }

    retainedReversed.reverse()
    return retainedReversed
}

private fun CompactionRetainedItem.approximateTokenCount(): Int =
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
                ).toApproximateTokenCount()
        is StablePlanUpdate ->
            arguments.approximateTokenCount() +
                PlanUpdatedOutput.approximateTokenCount()
        is StableAcpPlanUpdate ->
            arguments.approximateTokenCount() +
                PlanUpdatedOutput.approximateTokenCount()
    }

private fun UpdatePlanArgs.approximateTokenCount(): Int =
    (
        16L +
            (explanation?.approximateTokenCount()?.toLong() ?: 0L) +
            plan.sumOf(PlanItemArg::approximateTokenCount)
        ).toApproximateTokenCount()

private fun PlanItemArg.approximateTokenCount(): Long =
    24L +
        step.approximateTokenCount() +
        when (status) {
            StepStatus.Pending -> 2L
            StepStatus.InProgress -> 3L
            StepStatus.Completed -> 3L
        }

private fun RequestUserInputArgs.approximateTokenCount(): Int =
    (
        24L +
            questions.sumOf(RequestUserInputQuestion::approximateTokenCount) +
            (autoResolutionMs?.decimalDigitCount() ?: 0L)
        ).toApproximateTokenCount()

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

private fun RequestUserInputResponse.approximateTokenCount(): Int =
    (
        16L +
            answers.entries.sumOf { (key, answer) ->
                4L + key.approximateTokenCount() + answer.approximateTokenCount()
            }
        ).toApproximateTokenCount()

private fun RequestUserInputAnswer.approximateTokenCount(): Long =
    16L +
        answers.sumOf { answer -> answer.approximateTokenCount() } +
        (answers.size - 1).coerceAtLeast(0)

private fun List<ContentItem>.textTokenCount(): Int =
    sumOf { item ->
        when (item) {
            is ContentItem.InputText -> item.text.approximateTokenCount()
            is ContentItem.OutputText -> item.text.approximateTokenCount()
            is ContentItem.InputImage -> 0
        }
    }

private fun String.approximateTokenCount(): Int =
    ((length.toLong() + ApproximateCharactersPerToken - 1) / ApproximateCharactersPerToken)
        .coerceAtMost(Int.MAX_VALUE.toLong())
        .toInt()

private fun Long.toApproximateTokenCount(): Int =
    coerceAtMost(Int.MAX_VALUE.toLong())
        .toInt()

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
