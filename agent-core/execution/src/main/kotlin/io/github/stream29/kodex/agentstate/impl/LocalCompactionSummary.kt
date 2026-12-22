package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.IndexEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpToolCall
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.toResponseHistoryItems
import io.github.stream29.kodex.agentstorage.contract.KodexAgentStorage
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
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
import io.github.stream29.kodex.openai.escapeOpenAiDiagnosticText
import io.github.stream29.kodex.openai.client.OpenAiModerationBlockedException
import io.github.stream29.kodex.openai.client.OpenAiOperation
import io.github.stream29.kodex.openai.client.OpenAiOperationContext
import io.github.stream29.kodex.openai.client.OpenAiRetryableStreamException
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import io.github.stream29.kodex.openai.client.contract.OpenAiResponseHeaders
import io.github.stream29.kodex.openai.client.contract.OpenAiRetryAfter
import io.github.stream29.kodex.openai.client.contract.collectResponseEvents
import io.github.stream29.kodex.openai.client.explicitModerationReason
import io.github.stream29.kodex.openai.client.toFailureDiagnostic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlin.time.Clock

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
 * Reads commits from the current active model window (starting from the latest [CompactionPoint])
 * for local compaction summarization and handoff projection.
 */
public suspend fun readPlaintextCommitsForHandoff(
    storage: KodexAgentStorage,
    atIndex: Long,
): List<AgentCommit> {
    if (atIndex <= 0L) return emptyList()
    return readPlaintextCommitsForHandoff(storage, atIndex, storage.currentHead().revertClock)
}

internal suspend fun readPlaintextCommitsForHandoff(
    storage: KodexAgentStorage,
    atIndex: Long,
    expectedRevertClock: RevertClock,
): List<AgentCommit> {
    if (atIndex <= 0L) return emptyList()
    return storage.modelWindowAt(atIndex, expectedRevertClock).map { it.commit }
}

/**
 * Projects clean persisted commits into plaintext Responses API history items (stripping encrypted
 * reasoning items and upstream-exclusive encrypted compaction blobs).
 */
public fun projectPlaintextHistoryForCompaction(
    commits: List<AgentCommit>,
    agentId: AgentId? = null,
    revertClock: Long = 0L,
): List<ResponseItem.HistoryItem> =
    ModelHistoryProjection(
        agentId = agentId,
        revertClock = revertClock,
        includeEncryptedReasoning = false,
        includeNativeCompaction = false,
    ).project(commits.withoutStructuredProgress())

/** The selector carries progress separately; do not let a summary model restate stale snapshots. */
internal fun List<AgentCommit>.withoutStructuredProgress(): List<AgentCommit> = mapNotNull { commit ->
    when (commit) {
        is IndexEvent.NoSteer.ProgressNote -> null
        is CompactionPoint.Summary -> commit.copy(retainedItems = commit.retainedItems.filterNot {
            it is IndexEvent.NoSteer.ProgressNote
        })
        is CompactionPoint.Native -> commit.copy(retainedItems = commit.retainedItems.filterNot {
            it is IndexEvent.NoSteer.ProgressNote
        })
        is CompactionPoint.Handoff -> commit.copy(retainedItems = commit.retainedItems.filterNot {
            it is IndexEvent.NoSteer.ProgressNote
        })
        is CompactionPoint.Pruned -> commit.copy(items = commit.items.withoutStructuredProgress())
        is CompactionPoint.Repaired -> commit.copy(items = commit.items.withoutStructuredProgress())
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
        it is CompactionPoint.Summary || it is StableUserMessage || it is AssistantMessage ||
            it is StableAcpToolCall
    }.takeLast(40)) {
        when (commit) {
            is CompactionPoint.Summary -> {
                if (commit.summary.isNotBlank()) lines += "Prior summary:\n${commit.summary.take(1500)}"
            }
            is StableUserMessage -> {
                val text = commit.content.filterIsInstance<ContentItem.InputText>()
                    .joinToString("\n") { it.text }.trim()
                if (text.isNotEmpty()) lines += "User: ${text.take(600)}"
            }
            is AssistantMessage -> {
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
 * Generates a plaintext [io.github.stream29.kodex.agentstorage.cleanmodels.stable.CompactionPoint.Summary]
 * summary against [target] using [model] (used by `LocalSummary` compaction and cross-provider
 * `reconfigureAgentExecution` handoffs). [budget] includes the summary instructions and prompt.
 * Each rejection lowers the request ceiling; each merge pass must reduce total history cost.
 * [maxTransientRetries] caps total zero-output transient retries shared across all batches (default `0`);
 * [beforeAttempt] guards each attempt and post-backoff retry.
 */
public suspend fun requestLocalCompactionSummary(
    client: OpenAiClient,
    target: ProviderTarget,
    model: OpenAiModelId,
    historyInput: List<ResponseItem.HistoryItem>,
    reasoningEffort: ReasoningEffort = ReasoningEffort.Low,
    budget: Long? = null,
    maxTransientRetries: Int = 0,
    clock: Clock = Clock.System,
    retryDelay: suspend (Long) -> Unit = { delay(it) },
    beforeAttempt: suspend () -> Unit = {},
): String {
    currentCoroutineContext().ensureActive()
    require(historyInput.isNotEmpty()) { "No readable history to summarize." }
    require(maxTransientRetries >= 0) { "maxTransientRetries must be non-negative: $maxTransientRetries" }
    var limit = (budget ?: Long.MAX_VALUE).coerceAtLeast(0L) - summaryOverhead
    var groups = summaryGroups(historyInput)
    groups.firstOrNull { it.tokens > limit }?.let { group ->
        error(
            "One complete history group needs ${group.tokens + summaryOverhead} estimated summary input tokens " +
                "(budget $budget). Choose a summary model with a larger context window.",
        )
    }
    var transientRetriesUsed = 0
    var rejection: Exception? = null
    while (true) {
        val total = groups.sumOf { it.tokens }
        val next = mutableListOf<SummaryGroup>()
        var start = 0
        var targetSize = limit
        while (start < groups.size) {
            currentCoroutineContext().ensureActive()
            val first = groups[start]
            if (first.tokens > limit) throw checkNotNull(rejection).withObservedRetries(transientRetriesUsed)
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
            beforeAttempt()
            val summary = try {
                requestSummaryBatch(client, target, model, input, reasoningEffort, retriesUsed = transientRetriesUsed)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (failure is LocalSummaryFailure &&
                    transientRetriesUsed < maxTransientRetries &&
                    failure.isTransientRetryable
                ) {
                    transientRetriesUsed += 1
                    currentCoroutineContext().ensureActive()
                    retryDelay(responsesRetryDelayMillis(transientRetriesUsed, failure.retryAfter, clock))
                    currentCoroutineContext().ensureActive()
                    continue
                }
                val diagnostic = (failure as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
                if (diagnostic?.reason != OpenAiFailureReason.ContextLengthExceeded || batch.size == 1 ||
                    diagnostic.termination !in setOf(
                        OpenAiFailureTermination.ResponseFailed,
                        OpenAiFailureTermination.ResponseIncomplete,
                        OpenAiFailureTermination.HttpError,
                    )
                ) throw failure.withObservedRetries(transientRetriesUsed)
                rejection = failure
                limit = size - 1
                // Bisect by estimated cost, allowing a larger indivisible group up to the new hard limit.
                targetSize = size / 2
                continue
            }
            if (start == 0 && end == groups.size) return summary
            val reduced = SummaryGroup(CompactionPoint.Summary(summary).toResponseHistoryItems(), processed = true)
            // Keep a short segment verbatim when a wrapped summary would expand it.
            next += if (reduced.tokens < size) reduced else SummaryGroup(input, processed = true)
            start = end
        }
        if (next.sumOf { it.tokens } >= total) {
            throw rejection?.withObservedRetries(transientRetriesUsed) ?: IllegalStateException(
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

internal class LocalSummaryFailure(
    override val failureDiagnostic: OpenAiFailureDiagnostic,
    override val retries: Int = 0,
    internal val retryAfter: OpenAiRetryAfter? = null,
    internal val observedOutput: Boolean = false,
    internal val lastResponseStatus: String? = null,
    cause: Throwable? = null,
) : IllegalStateException(
    formatLocalSummaryFailureMessage(
        diagnostic = failureDiagnostic,
        retries = retries,
        observedOutput = observedOutput,
        lastResponseStatus = lastResponseStatus,
    ),
    cause,
), OpenAiFailureDiagnosticCarrier {
    override val operationId: Long? = null

    internal val isTransientRetryable: Boolean = !observedOutput && isRetryableLocalSummaryDiagnostic(failureDiagnostic)

    internal fun withRetries(updatedRetries: Int): LocalSummaryFailure =
        if (updatedRetries == retries) {
            this
        } else {
            LocalSummaryFailure(
                failureDiagnostic = failureDiagnostic,
                retries = updatedRetries,
                retryAfter = retryAfter,
                observedOutput = observedOutput,
                lastResponseStatus = lastResponseStatus,
                cause = cause,
            )
        }
}

private fun Exception.withObservedRetries(retriesUsed: Int): Exception =
    if (this is LocalSummaryFailure && retries != retriesUsed) withRetries(retriesUsed) else this

private fun isRetryableLocalSummaryDiagnostic(diagnostic: OpenAiFailureDiagnostic): Boolean {
    val isPureMissingTerminal =
        diagnostic.termination == OpenAiFailureTermination.MissingTerminal &&
            diagnostic.reason == null
    val status = diagnostic.httpStatus
    val isTransientServerError =
        diagnostic.reason == OpenAiFailureReason.ServerError &&
            diagnostic.termination in setOf(
                OpenAiFailureTermination.ResponseFailed,
                OpenAiFailureTermination.HttpError,
            ) &&
            (status == null || status in 200..299 || status >= 500)
    return isPureMissingTerminal || isTransientServerError
}

private fun formatLocalSummaryFailureMessage(
    diagnostic: OpenAiFailureDiagnostic,
    retries: Int,
    observedOutput: Boolean,
    lastResponseStatus: String?,
): String = buildString {
    append("Local summary failed (${diagnostic.reason ?: diagnostic.termination})")
    diagnostic.httpStatus?.let { append(" (HTTP $it)") }
    append(": ")
    val detail = diagnostic.errorMessage
        ?: diagnostic.incompleteReason
        ?: diagnostic.errorCode
        ?: if (diagnostic.termination == OpenAiFailureTermination.MissingTerminal) {
            "Local summary stream ended before completion."
        } else {
            "No details"
        }
    append(escapeOpenAiDiagnosticText(detail))
    listOf(
        "code" to diagnostic.errorCode,
        "type" to diagnostic.errorType,
        "incomplete reason" to diagnostic.incompleteReason,
        "request ID" to diagnostic.requestId,
        "response ID" to diagnostic.responseId,
        "response status" to lastResponseStatus,
    ).forEach { (name, value) ->
        if (!value.isNullOrBlank()) append(" $name=${escapeOpenAiDiagnosticText(value)};")
    }
    append(" observedOutput=$observedOutput; retries=$retries;")
}

private suspend fun requestSummaryBatch(
    client: OpenAiClient,
    target: ProviderTarget,
    model: OpenAiModelId,
    historyInput: List<ResponseItem.HistoryItem>,
    reasoningEffort: ReasoningEffort,
    retriesUsed: Int,
): String {
    var headers: OpenAiResponseHeaders? = null
    var retryAfter: OpenAiRetryAfter? = null
    var latestDiagnostic: OpenAiFailureDiagnostic? = null
    var observedResponseId: String? = null
    var lastResponseStatus: String? = null
    var observedOutput = false
    var completed: ResponsesStreamEvent.Completed? = null

    withContext(OpenAiOperationContext(OpenAiOperation.Compaction)) {
        try {
            client.createResponse(
                model = model,
                input = historyInput + summaryPrompt,
                instructions = LocalCompactionInstructions,
                store = false,
                tools = emptyList(),
                reasoning = Reasoning(effort = reasoningEffort),
                onResponseHeaders = { observedHeaders ->
                    headers = observedHeaders
                    retryAfter = observedHeaders.retryAfter ?: retryAfter
                },
                target = target,
            ).collectResponseEvents(target.protocol) { observed ->
                val event = observed.event
                event.explicitModerationReason()?.let { reason ->
                    val details = event.toFailureDiagnostic() ?: event.otherModerationDiagnostic()
                    val responseId = details?.responseId?.takeIf(String::isNotBlank)
                        ?: (event as? ResponsesStreamEvent.Metadata)?.responseId?.takeIf(String::isNotBlank)
                        ?: observedResponseId
                    throw OpenAiModerationBlockedException(
                        reason = reason,
                        httpStatus = details?.httpStatus ?: headers?.httpStatus,
                        requestId = details?.requestId?.takeIf(String::isNotBlank)
                            ?: headers?.requestId?.takeIf(String::isNotBlank),
                        responseId = responseId,
                        diagnostic = details,
                    )
                }
                when (event) {
                    is ResponsesStreamEvent.Created -> {
                        event.response.id.takeIf(String::isNotBlank)?.let { observedResponseId = it }
                        event.response.status?.takeIf(String::isNotBlank)?.let { lastResponseStatus = it }
                        if (event.response.output.isNotEmpty()) observedOutput = true
                        event.toFailureDiagnostic()?.let { latestDiagnostic = it }
                    }
                    is ResponsesStreamEvent.InProgress -> {
                        event.response.id.takeIf(String::isNotBlank)?.let { observedResponseId = it }
                        event.response.status?.takeIf(String::isNotBlank)?.let { lastResponseStatus = it }
                        if (event.response.output.isNotEmpty()) observedOutput = true
                        event.toFailureDiagnostic()?.let { latestDiagnostic = it }
                    }
                    is ResponsesStreamEvent.Metadata -> {
                        event.responseId?.takeIf(String::isNotBlank)?.let { observedResponseId = it }
                    }
                    is ResponsesStreamEvent.OutputItemAdded,
                    is ResponsesStreamEvent.OutputItemDone,
                    is ResponsesStreamEvent.ContentPartAdded,
                    is ResponsesStreamEvent.ContentPartDone,
                    is ResponsesStreamEvent.OutputTextDelta,
                    is ResponsesStreamEvent.OutputTextDone,
                    is ResponsesStreamEvent.ReasoningTextDelta,
                    is ResponsesStreamEvent.ReasoningTextDone,
                    is ResponsesStreamEvent.ReasoningSummaryTextDelta,
                    is ResponsesStreamEvent.ReasoningSummaryTextDone,
                    is ResponsesStreamEvent.ReasoningSummaryPartAdded,
                    is ResponsesStreamEvent.FunctionCallArgumentsDelta,
                    is ResponsesStreamEvent.FunctionCallArgumentsDone,
                    is ResponsesStreamEvent.ToolCallInputDelta,
                    is ResponsesStreamEvent.ToolCallInputDone,
                    is ResponsesStreamEvent.WebSearchCallInProgress,
                    is ResponsesStreamEvent.WebSearchCallSearching,
                    is ResponsesStreamEvent.WebSearchCallCompleted -> {
                        observedOutput = true
                    }
                    is ResponsesStreamEvent.Completed -> {
                        check(observed.outputAligned) { "Conflicting local summary output." }
                        completed = event
                    }
                    is ResponsesStreamEvent.Incomplete,
                    is ResponsesStreamEvent.Error,
                    is ResponsesStreamEvent.Failed -> {
                        val base = checkNotNull(event.toFailureDiagnostic())
                        val diagnostic = base.copy(
                            httpStatus = base.httpStatus ?: headers?.httpStatus,
                            requestId = base.requestId?.takeIf(String::isNotBlank)
                                ?: headers?.requestId?.takeIf(String::isNotBlank),
                            responseId = base.responseId?.takeIf(String::isNotBlank) ?: observedResponseId,
                        )
                        throw LocalSummaryFailure(
                            failureDiagnostic = diagnostic,
                            retries = retriesUsed,
                            retryAfter = retryAfter,
                            observedOutput = observedOutput,
                            lastResponseStatus = lastResponseStatus,
                        )
                    }
                    is ResponsesStreamEvent.Other -> Unit
                }
            }
        } catch (failure: OpenAiRetryableStreamException) {
            val base = failure.failureDiagnostic ?: failure.diagnostic
            val diagnostic = base.copy(
                httpStatus = base.httpStatus ?: headers?.httpStatus,
                requestId = base.requestId?.takeIf(String::isNotBlank)
                    ?: headers?.requestId?.takeIf(String::isNotBlank),
                responseId = base.responseId?.takeIf(String::isNotBlank) ?: observedResponseId,
            )
            throw LocalSummaryFailure(
                failureDiagnostic = diagnostic,
                retries = retriesUsed,
                retryAfter = failure.retryAfter ?: retryAfter,
                observedOutput = observedOutput,
                lastResponseStatus = lastResponseStatus,
                cause = failure,
            )
        }
    }

    val finished = completed ?: run {
        val base = latestDiagnostic ?: OpenAiFailureDiagnostic(OpenAiFailureTermination.MissingTerminal)
        val diagnostic = base.copy(
            termination = OpenAiFailureTermination.MissingTerminal,
            httpStatus = base.httpStatus ?: headers?.httpStatus,
            requestId = base.requestId?.takeIf(String::isNotBlank)
                ?: headers?.requestId?.takeIf(String::isNotBlank),
            responseId = base.responseId?.takeIf(String::isNotBlank) ?: observedResponseId,
        )
        throw LocalSummaryFailure(
            failureDiagnostic = diagnostic,
            retries = retriesUsed,
            retryAfter = retryAfter,
            observedOutput = observedOutput,
            lastResponseStatus = lastResponseStatus,
        )
    }

    val output = finished.response.output
    check(output.all { it is ResponseItem.Reasoning || it is ResponseItem.Message && it.role == MessageRole.Assistant }) {
        "Unexpected non-summary output."
    }
    val resolved = output.filterIsInstance<ResponseItem.Message>().flatMap { it.content }
        .filterIsInstance<ContentItem.OutputText>().joinToString("\n") { it.text }.trim()
    require(resolved.isNotBlank()) { "Local compaction summary model returned an empty summary." }
    return resolved
}
