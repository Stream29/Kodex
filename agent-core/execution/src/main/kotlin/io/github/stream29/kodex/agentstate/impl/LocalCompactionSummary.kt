package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionCheckpoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.position
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.PlanCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableMessageCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSwitchHandoff
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableContextCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.activeMessageWindowAt
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.OpenAiOperation
import io.github.stream29.kodex.openai.client.OpenAiOperationContext
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.collectResponseEvents
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

private const val LocalCompactionInstructions: String =
    "You are compacting an ongoing engineering session into a self-contained plaintext handoff summary in the conversation's language. " +
        "Preserve confirmed requirements, constraints, key file paths, design decisions, completed changes, " +
        "unanswered user requests, verification outcomes, tool results and unresolved actions, and exact remaining next steps. " +
        "The input may include earlier partial summaries in chronological order. Output only the structured summary."

private const val LocalCompactionUserPrompt: String =
    "Summarize the conversation above into a concise, accurate handoff brief so work can resume seamlessly in a fresh context window."

private val summaryPrompt = ResponseItem.Message(
    role = MessageRole.User,
    content = listOf(ContentItem.InputText(LocalCompactionUserPrompt)),
)

internal fun estimateLocalSummaryTokens(items: List<ResponseItem.HistoryItem>): Long =
    estimateResponsesInputTokens(items + summaryPrompt, LocalCompactionInstructions, emptyList())

private val summaryOverhead = estimateLocalSummaryTokens(emptyList())

/**
 * Reads plaintext commits suitable for cross-provider / cross-runner handoff summarization.
 *
 * Native checkpoints and history-read instructions are not plaintext summaries. Backtrack
 * to a readable checkpoint and include the suffix after its logical boundary exactly once.
 */
public suspend fun readPlaintextCommitsForHandoff(
    storage: KodexAgentStorage,
    atIndex: Int,
): List<AgentCommit> {
    if (atIndex < 0) return emptyList()
    return readPlaintextCommitsForHandoff(storage, atIndex, storage.currentHead().revertClock)
}

internal suspend fun readPlaintextCommitsForHandoff(
    storage: KodexAgentStorage,
    atIndex: Int,
    expectedRevertClock: RevertClock,
): List<AgentCommit> {
    if (atIndex < 0) return emptyList()
    val activeWindow = storage.activeMessageWindowAt(atIndex, expectedRevertClock)
    if (activeWindow.none { it is StableContextCompaction ||
            it is StableSummaryCompaction && it.handoff?.readHistory == true }) return activeWindow
    var end = atIndex
    while (end >= 0) {
        val point = storage.getLastCommitsIn(
            0..end, setOf(AgentCommitType.SummaryCompaction), 1, expectedRevertClock,
        ).lastOrNull() ?: break
        val summary = point.commit as StableSummaryCompaction
        if (summary.handoff?.readHistory != true) {
            val through = summary.handoff?.through ?: point.position
            val suffix = storage.getCommitsIn(through.index..atIndex, AgentCommitType.CleanEventTypes, expectedRevertClock)
            return listOf(summary) + suffix.mapNotNull { row ->
                row.commit.takeIf { row.position > through && it !is CompactionCheckpoint }
            }
        }
        end = point.index - 1
    }
    return storage.getCommitsIn(0..atIndex, AgentCommitType.CleanEventTypes, expectedRevertClock)
        .mapNotNull { it.commit.takeUnless { item -> item is CompactionCheckpoint } }
}

/**
 * Projects clean persisted commits into plaintext Responses API history items (stripping encrypted
 * reasoning items and upstream-exclusive encrypted compaction blobs).
 */
public fun projectPlaintextHistoryForCompaction(
    commits: List<AgentCommit>,
): List<ResponseItem.HistoryItem> =
    ModelHistoryProjection(
        includeEncryptedReasoning = false,
        includeNativeCompaction = false,
    ).project(commits.withoutStructuredProgress())

/** The selector carries progress separately; do not let a summary model restate stale snapshots. */
internal fun List<AgentCommit>.withoutStructuredProgress(): List<AgentCommit> = mapNotNull { commit ->
    when (commit) {
        is PlanCommit, is StableMessageCommit, is StableSwitchHandoff -> null
        is StableSummaryCompaction -> commit.copy(retainedItems = commit.retainedItems.filterNot {
            it is StableMessageCommit || it is PlanCommit
        })
        is StableContextCompaction -> commit.copy(retainedItems = commit.retainedItems.filterNot {
            it is StableMessageCommit || it is PlanCommit
        })
        else -> commit
    }
}

/**
 * Builds a deterministic plaintext handoff summary directly from commits when no LLM summary call
 * is available (e.g., pure ACP-only setup without any Responses provider).
 */
public fun buildDeterministicPlaintextSummary(commits: List<AgentCommit>): String {
    if (commits.isEmpty()) return "Previous conversation history was compacted."
    val lines = mutableListOf<String>()
    for (commit in commits.filter {
        it is StableSummaryCompaction || it is StableUserMessage || it is StableAssistantMessage ||
            it is StableAcpToolCall
    }.takeLast(40)) {
        when (commit) {
            is StableSummaryCompaction -> {
                if (commit.summary.isNotBlank()) lines += "Prior summary:\n${commit.summary.take(1500)}"
            }
            is StableUserMessage -> {
                val text = commit.content.filterIsInstance<ContentItem.InputText>()
                    .joinToString("\n") { it.text }.trim()
                if (text.isNotEmpty()) lines += "User: ${text.take(600)}"
            }
            is StableAssistantMessage -> {
                val text = commit.content.filterIsInstance<ContentItem.OutputText>()
                    .joinToString("\n") { it.text }.trim()
                if (text.isNotEmpty()) lines += "Assistant: ${text.take(800)}"
            }
            is StableAcpToolCall -> {
                val detail = commit.summary?.take(200) ?: commit.status
                lines += "Tool [${commit.title}]: $detail"
            }
            else -> Unit
        }
    }
    return if (lines.isEmpty()) {
        "Previous conversation history was compacted."
    } else {
        lines.joinToString("\n\n").take(8_000)
    }
}

/**
 * Generates a plaintext [io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableSummaryCompaction]
 * summary against [target] using [model] (used by `LocalSummary` compaction and cross-provider
 * `reconfigureAgentExecution` handoffs). [budget] includes the summary instructions and prompt.
 * Each rejection lowers the request ceiling; each merge pass must reduce total history cost.
 */
public suspend fun requestLocalCompactionSummary(
    client: OpenAiClient,
    target: ProviderTarget,
    model: OpenAiModelId,
    historyInput: List<ResponseItem.HistoryItem>,
    reasoningEffort: ReasoningEffort = ReasoningEffort.Low,
    budget: Long? = null,
): String {
    currentCoroutineContext().ensureActive()
    require(historyInput.isNotEmpty()) { "No readable history to summarize." }
    var limit = (budget ?: Long.MAX_VALUE).coerceAtLeast(0L) - summaryOverhead
    var groups = summaryGroups(historyInput)
    groups.firstOrNull { it.tokens > limit }?.let { group ->
        error(
            "One complete history group needs ${group.tokens + summaryOverhead} estimated summary input tokens " +
                "(budget $budget). Choose a summary model with a larger context window.",
        )
    }
    var rejection: Exception? = null
    while (true) {
        val total = groups.sumOf { it.tokens }
        val next = mutableListOf<SummaryGroup>()
        var start = 0
        var targetSize = limit
        while (start < groups.size) {
            currentCoroutineContext().ensureActive()
            val first = groups[start]
            if (first.tokens > limit) throw checkNotNull(rejection)
            var end = start + 1
            var size = first.tokens
            while (end < groups.size && size + groups[end].tokens <= targetSize) {
                size += groups[end++].tokens
            }
            // Carry a single partial summary forward; never summarize it again in isolation.
            if (end == start + 1 && first.processed) {
                next += first
                start = end
                continue
            }
            val batch = groups.subList(start, end)
            val input = batch.flatMap { it.items }
            val summary = try {
                requestSummaryBatch(client, target, model, input, reasoningEffort)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val diagnostic = (failure as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
                if (diagnostic?.reason != OpenAiFailureReason.ContextLengthExceeded || batch.size == 1 ||
                    diagnostic.termination !in setOf(
                        OpenAiFailureTermination.ResponseFailed,
                        OpenAiFailureTermination.ResponseIncomplete,
                        OpenAiFailureTermination.HttpError,
                    )
                ) throw failure
                rejection = failure
                limit = size - 1
                // Bisect by estimated cost, allowing a larger indivisible group up to the new hard limit.
                targetSize = size / 2
                continue
            }
            if (start == 0 && end == groups.size) return summary
            val reduced = SummaryGroup(StableSummaryCompaction(summary).toResponseHistoryItems(), processed = true)
            // Keep a short segment verbatim when a wrapped summary would expand it.
            next += if (reduced.tokens < size) reduced else SummaryGroup(input, processed = true)
            start = end
        }
        if (next.sumOf { it.tokens } >= total) {
            throw rejection ?: IllegalStateException(
                "Local summary did not reduce the input enough to merge complete history groups. " +
                    "Choose a summary model with a larger context window.",
            )
        }
        groups = next
    }
}

private data class SummaryGroup(
    val items: List<ResponseItem.HistoryItem>,
    val processed: Boolean = false,
) {
    val tokens = estimateHistoryItemsTokens(items)
}

/** DeepSeek can emit several calls before any results; hosted searches have no call ID. */
private fun summaryGroups(history: List<ResponseItem.HistoryItem>): List<SummaryGroup> = buildList {
    val calls = mutableSetOf<String>()
    var searches = 0
    var start = 0
    for ((index, item) in history.withIndex()) {
        when (item) {
            is ResponseItem.ToolCall -> require(calls.add(item.callId)) { "Duplicate tool call at history[$index]." }
            is ResponseItem.ToolCallOutput -> require(calls.remove(item.callId)) { "Orphan tool result at history[$index]." }
            is ResponseItem.ServerToolSearchCall -> searches++
            is ResponseItem.ServerToolSearchOutput -> require(--searches >= 0) { "Orphan hosted search result at history[$index]." }
            else -> Unit
        }
        if (calls.isEmpty() && searches == 0 && item !is ResponseItem.Reasoning) {
            add(SummaryGroup(history.subList(start, index + 1)))
            start = index + 1
        }
    }
    require(calls.isEmpty() && searches == 0) { "Cannot summarize an incomplete tool exchange." }
    if (start < history.size) add(SummaryGroup(history.subList(start, history.size)))
}

private class LocalSummaryFailure(
    override val failureDiagnostic: OpenAiFailureDiagnostic,
) : IllegalStateException(
    "Local summary failed (${failureDiagnostic.reason ?: failureDiagnostic.termination}): " +
        (failureDiagnostic.errorMessage ?: failureDiagnostic.incompleteReason ?: failureDiagnostic.errorCode ?: "No details"),
), OpenAiFailureDiagnosticCarrier {
    override val retries: Int? = null
    override val operationId: Long? = null
}

private suspend fun requestSummaryBatch(
    client: OpenAiClient,
    target: ProviderTarget,
    model: OpenAiModelId,
    historyInput: List<ResponseItem.HistoryItem>,
    reasoningEffort: ReasoningEffort,
): String {
    var completed: ResponsesStreamEvent.Completed? = null

    withContext(OpenAiOperationContext(OpenAiOperation.Compaction)) {
        client.createResponse(
            model = model,
            input = historyInput + summaryPrompt,
            instructions = LocalCompactionInstructions,
            store = false,
            tools = emptyList(),
            reasoning = Reasoning(effort = reasoningEffort),
            target = target,
        ).collectResponseEvents(target.protocol) { observed ->
            when (val event = observed.event) {
                is ResponsesStreamEvent.Completed -> {
                    check(observed.outputAligned) { "Conflicting local summary output." }
                    completed = event
                }
                is ResponsesStreamEvent.Incomplete,
                is ResponsesStreamEvent.Error,
                is ResponsesStreamEvent.Failed -> throw LocalSummaryFailure(checkNotNull(event.toFailureDiagnostic()))
                else -> Unit
            }
        }
    }

    val output = checkNotNull(completed) { "Local summary stream ended before completion." }.response.output
    check(output.all { it is ResponseItem.Reasoning || it is ResponseItem.Message && it.role == MessageRole.Assistant }) {
        "Unexpected non-summary output."
    }
    val resolved = output.filterIsInstance<ResponseItem.Message>().flatMap { it.content }
        .filterIsInstance<ContentItem.OutputText>().joinToString("\n") { it.text }.trim()
    require(resolved.isNotBlank()) { "Local compaction summary model returned an empty summary." }
    return resolved
}
