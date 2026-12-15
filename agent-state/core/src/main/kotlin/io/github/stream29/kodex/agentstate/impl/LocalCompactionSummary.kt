package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommit
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitTrack
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAcpPlanUpdate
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
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.Reasoning
import io.github.stream29.kodex.openai.ReasoningEffort
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.OpenAiOperation
import io.github.stream29.kodex.openai.client.OpenAiOperationContext
import io.github.stream29.kodex.openai.client.contract.OpenAiClient
import kotlinx.coroutines.withContext

private const val LocalCompactionInstructions: String =
    "You are compacting an ongoing engineering session into a self-contained plaintext handoff summary in the conversation's language. " +
        "Preserve confirmed requirements, constraints, key file paths, design decisions, completed changes, " +
        "verification outcomes, and exact remaining next steps. Output only the structured summary."

private const val LocalCompactionUserPrompt: String =
    "Summarize the conversation above into a concise, accurate handoff brief so work can resume seamlessly in a fresh context window."

private val summaryPrompt = ResponseItem.Message(
    role = MessageRole.User,
    content = listOf(ContentItem.InputText(LocalCompactionUserPrompt)),
)

internal fun estimateLocalSummaryTokens(items: List<ResponseItem.HistoryItem>): Long =
    estimateResponsesInputTokens(items + summaryPrompt, LocalCompactionInstructions, emptyList())

/**
 * Reads plaintext commits suitable for cross-provider / cross-runner handoff summarization.
 *
 * When the current active window begins with an upstream-exclusive encrypted [StableContextCompaction],
 * backtracks through persisted `agent_commits` (stopping at the most recent plaintext
 * [StableSummaryCompaction] if any, or index 0) and omits native checkpoints. This is
 * only for explicit summary compaction, not direct replay or switching.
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
    if (activeWindow.none { it is StableContextCompaction }) return activeWindow
    val lastPlainSummary = storage.getLastCommitsIn(
        0..atIndex,
        setOf(AgentCommitType.SummaryCompaction),
        limit = 1,
        expectedRevertClock = expectedRevertClock,
    ).lastOrNull()
    val startIndex = lastPlainSummary?.index ?: 0
    val rawCommits = storage.getCommitsIn(startIndex..atIndex, AgentCommitType.CleanEventTypes, expectedRevertClock)
    return rawCommits.mapNotNull { indexed ->
        indexed.commit.takeUnless {
            it is StableContextCompaction ||
                (lastPlainSummary != null && indexed.index == startIndex && indexed.ordinal < lastPlainSummary.ordinal)
        }
    }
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
    ).project(commits)

/**
 * Builds a deterministic plaintext handoff summary directly from commits when no LLM summary call
 * is available (e.g., pure ACP-only setup without any Responses provider).
 */
public fun buildDeterministicPlaintextSummary(commits: List<AgentCommit>): String {
    if (commits.isEmpty()) return "Previous conversation history was compacted."
    val lines = mutableListOf<String>()
    for (commit in commits.filter { it.commitType.track == AgentCommitTrack.State }.takeLast(40)) {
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
            is StableAcpPlanUpdate -> {
                val planText = commit.arguments.plan.joinToString("; ") { "${it.step} (${it.status})" }
                if (planText.isNotEmpty()) lines += "Plan: ${planText.take(400)}"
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
 * `reconfigureAgentExecution` handoffs).
 */
public suspend fun requestLocalCompactionSummary(
    client: OpenAiClient,
    target: ProviderTarget?,
    model: OpenAiModelId,
    historyInput: List<ResponseItem.HistoryItem>,
): String {
    val deltaBuf = StringBuilder()
    var finalText: String? = null
    var completed = false

    withContext(OpenAiOperationContext(OpenAiOperation.Compaction)) {
        client.createResponse(
            model = model,
            input = historyInput + summaryPrompt,
            instructions = LocalCompactionInstructions,
            store = false,
            tools = emptyList(),
            reasoning = Reasoning(effort = ReasoningEffort.Low),
            target = target,
        ).collect { event ->
            when (event) {
                is ResponsesStreamEvent.OutputTextDelta -> deltaBuf.append(event.delta)
                is ResponsesStreamEvent.OutputTextDone -> {
                    if (event.text.isNotBlank()) finalText = event.text
                }
                is ResponsesStreamEvent.OutputItemDone -> {
                    val msg = event.item as? ResponseItem.Message
                    val text = msg?.content
                        ?.filterIsInstance<ContentItem.OutputText>()
                        ?.joinToString("\n") { it.text }
                        ?.trim()
                    if (!text.isNullOrBlank()) finalText = text
                }
                is ResponsesStreamEvent.Failed -> {
                    val msg = event.response.error?.message ?: "Local compaction summary request failed."
                    throw IllegalStateException(msg)
                }
                is ResponsesStreamEvent.Completed -> {
                    completed = true
                    val text = event.response.output.filterIsInstance<ResponseItem.Message>()
                        .flatMap { it.content }.filterIsInstance<ContentItem.OutputText>()
                        .joinToString("\n") { it.text }.trim()
                    if (text.isNotBlank()) finalText = text
                }
                is ResponsesStreamEvent.Error, is ResponsesStreamEvent.Incomplete ->
                    error("Local compaction summary request failed or was interrupted.")
                else -> Unit
            }
        }
    }

    check(completed) { "Local compaction ended without a completed response." }
    val resolved = (finalText ?: deltaBuf.toString()).trim()
    require(resolved.isNotBlank()) { "Local compaction summary model returned an empty summary." }
    return resolved
}
