package io.github.stream29.kodex.cli.app

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import kotlinx.serialization.json.*

private val HistoryTypes = AgentCommitType.CleanEventTypes - AgentCommitType.Reasoning

internal suspend fun readAgentHistory(agent: AgentBusiness, id: AgentId, command: AgentHistoryCommand): JsonObject {
    val nonce = agent.getCacheNonce(id)
    fun changed(): Nothing = throw OperationRejected(
        "history_changed", "The timeline was replaced. Start a new page without --cache-nonce.",
    )
    if (command.cacheNonce != null && command.cacheNonce != nonce) changed()
    val latest = agent.getLatestIndex(id)
    val limit = (command.limit ?: 24).toLong()
    val after = command.after
    val end = if (after == null) {
        minOf(latest.toLong(), command.before?.toLong()?.minus(1) ?: latest.toLong())
    } else {
        minOf(latest.toLong(), after.toLong() + limit)
    }
    val start = if (after == null) maxOf(0L, end - limit + 1) else after.toLong() + 1
    // Page by whole indices, so a boundary cannot drop a second commit at the same index.
    val commits = if (start <= end) {
        agent.getFirstCommitsIn(id, nonce, start.toInt(), end.toInt(), HistoryTypes, limit = Int.MAX_VALUE)
    } else emptyList()
    if (agent.getCacheNonce(id) != nonce) changed()
    return buildJsonObject {
        put("agentId", id.value)
        put("cacheNonce", nonce)
        put("latestIndex", latest)
        if (start <= end) {
            put("fromInclusive", start)
            put("toInclusive", end)
            if (start > 0) put("nextBefore", start)
        }
        if (end < latest) put("nextAfter", end)
        put("events", buildJsonArray { commits.forEach { add(it.historyEntry()) } })
    }
}

private fun IndexedAgentCommit.historyEntry(): JsonObject = buildJsonObject {
    put("index", index)
    put("type", commit.commitType.wireName)
    if (commit.commitType in AgentCommitType.TurnStartBoundaryTypes ||
        commit.commitType in AgentCommitType.CompactionCheckpointTypes
    ) put("boundary", true)
    when (val item = commit) {
        is StableUserMessage -> {
            put("text", item.content.historyText())
            item.authorAgentId?.let { put("authorAgentId", it.value) }
            item.authorName?.let { put("authorName", it) }
        }
        is StableAssistantMessage -> {
            put("text", item.content.historyText())
            item.alertKind?.let { put("alertKind", it) }
        }
        is StableDeveloperMessage -> put("text", item.content.historyText())
        is StableAgentMessage -> {
            put("authorName", item.author)
            put("recipient", item.recipient)
            put("text", item.content.toString().historySummary())
        }
        is PlanCommit -> {
            item.arguments.explanation?.let { put("summary", it.historySummary()) }
            put("plan", buildJsonArray {
                for (step in item.arguments.plan.take(40)) add(buildJsonObject {
                    put("step", step.step.historySummary())
                    put("status", step.status.name.lowercase())
                })
            })
        }
        is StableAcpToolCall -> {
            put("tool", item.title.historySummary())
            put("status", item.status)
            item.summary?.let { put("summary", it.historySummary()) }
        }
        is StableCommandExecution -> {
            when (val action = item.action) {
                is StableCommandExecutionAction.ExecCommand -> put("command", action.arguments.command.historySummary())
                is StableCommandExecutionAction.WriteStdin -> put("tool", "write_stdin")
            }
            when (val result = item.result) {
                is StableCommandExecutionResult.Output -> put("summary", result.value.toString().historySummary())
                is StableCommandExecutionResult.Failure -> put("error", result.message.historySummary())
            }
        }
        is StableFallbackJsonTool -> {
            put("tool", item.name)
            item.success?.let { put("success", it) }
            put("summary", item.result.toString().historySummary())
        }
        is StableSummaryCompaction -> put("summary", item.summary.historySummary())
        is StableTurnAborted -> {
            put("reason", item.reason.name)
            item.message?.let { put("summary", it.historySummary()) }
        }
        else -> Unit
    }
}

private fun List<ContentItem>.historyText(): String = joinToString("\n") {
    when (it) {
        is ContentItem.InputText -> it.text
        is ContentItem.OutputText -> it.text
        is ContentItem.InputImage -> "[image omitted]"
    }
}.historySummary(4_000)

private fun String.historySummary(limit: Int = 800): String =
    if (length <= limit) this else take(limit) + "…"
