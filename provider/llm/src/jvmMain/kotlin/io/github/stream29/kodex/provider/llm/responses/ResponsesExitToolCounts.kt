package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesRequestMode

private const val MAX_ITEMS = 4096

/** One budget per layer. Charge before hashing or comparing a key. */
private class KeyBudget {
    private var remaining = 65_536

    fun accept(key: String?): Boolean {
        if (key == null) return true
        if (key.length > remaining) return false
        remaining -= key.length
        return true
    }
}

private class ToolSide {
    val calls = mutableMapOf<String, Int>()
    private val ids = mutableSetOf<String>()
    private var total = 0
    private var present = 0

    fun add(call: String, id: String?, budget: KeyBudget): Boolean {
        if (!budget.accept(call) || !budget.accept(id)) return false
        total++
        calls[call] = (calls[call] ?: 0) + 1
        if (id != null) {
            present++
            ids.add(id)
        }
        return true
    }

    fun counts(): String = "$total/${calls.size}/$present/${ids.size}"
    fun unmatched(other: ToolSide): Int =
        calls.entries.sumOf { (key, count) -> (count - (other.calls[key] ?: 0)).coerceAtLeast(0) }
}

private fun completedCounts(work: List<ReplaySlot>): String {
    if (work.size > MAX_ITEMS) return "limit"
    val budget = KeyBudget()
    val completed = ToolSide()
    val generations = mutableSetOf<Long>()
    val groupIds = mutableSetOf<String>()
    var recorded = 0
    var noOrigin = 0
    var noGroup = 0
    for (slot in work) {
        val item = slot.item as? AgentCommit.CompletedTool ?: continue
        val id = when (item) {
            is StableAwait -> item.itemId
            is StablePatch -> item.itemId
            is StableSpawnTerminal -> item.itemId
            is StableReadMedia -> item.itemId
            is StableFallbackJsonTool -> item.itemId
            is StableInvalidToolCall -> item.itemId
            is StableAcpToolCall, is StableServerToolSearch, is StableWebSearchCall, is StableImageGenerationCall -> continue
        }
        val call = item.callId ?: continue
        if (!completed.add(call, id?.value, budget)) return "limit"
        if (slot.origin == null) noOrigin++
        val generation = slot.generation
        val group = slot.group
        if (generation == null || group == null || call !in group.callIds) {
            noGroup++
        } else if (generations.add(generation)) {
            if (group.callIds.size > MAX_ITEMS - recorded) return "limit"
            recorded += group.callIds.size
            for (key in group.callIds) {
                if (!budget.accept(key)) return "limit"
                groupIds.add(key)
            }
        }
    }
    return "${completed.counts()},noOrigin=$noOrigin,group=$recorded/${groupIds.size},noGroup=$noGroup"
}

private fun projectedCounts(input: List<ResponseItem.HistoryItem>, size: Int): String {
    if (size > MAX_ITEMS) return "limit"
    val budget = KeyBudget()
    val calls = ToolSide()
    val results = ToolSide()
    for (i in input.size - size until input.size) {
        when (val item = input[i]) {
            is ResponseItem.ToolCall -> {
                val id = when (item) {
                    is ResponseItem.FunctionCall -> item.id
                    is ResponseItem.ClientToolSearchCall -> item.id
                    is ResponseItem.CustomToolCall -> item.id
                }
                if (!calls.add(item.callId, id?.value, budget)) return "limit"
            }
            is ResponseItem.ToolCallOutput -> {
                val id = when (item) {
                    is ResponseItem.FunctionCallOutput -> item.id
                    is ResponseItem.ClientToolSearchOutput -> item.id
                    is ResponseItem.CustomToolCallOutput -> item.id
                    is ResponseItem.McpToolCallOutput -> null
                }
                if (!results.add(item.callId, id?.value, budget)) return "limit"
            }
            else -> Unit
        }
    }
    return "calls:${calls.counts()},results:${results.counts()},left:${calls.unmatched(results)}/${results.unmatched(calls)}"
}

/** Each side reports total / distinct call IDs / present item IDs / distinct item IDs. */
internal fun responsesToolCounts(
    work: List<ReplaySlot>,
    input: List<ResponseItem.HistoryItem>,
    facts: ResponsesExitFacts?,
): String {
    val completed = runCatching { completedCounts(work) }.getOrDefault("?")
    val projected = runCatching { projectedCounts(input, input.size) }.getOrDefault("?")
    val selected = when (facts?.selected) {
        OpenAiResponsesRequestMode.Full -> "full:$projected"
        OpenAiResponsesRequestMode.Incremental -> {
            val n = facts.deltaSize
            if (n == null || n !in 1..input.size) "?"
            else "delta:$n:" + runCatching { projectedCounts(input, n) }.getOrDefault("?")
        }
        null -> "?"
    }
    return ";completed=$completed;projection=$projected;selected=$selected"
}
