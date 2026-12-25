package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.provider.llm.checkpointItem
import io.github.stream29.kodex.provider.llm.gemini.GEMINI_PURE_DISPATCH
import io.github.stream29.kodex.provider.llm.gemini.GEMINI_STORED_DISPATCH

private val DeepSeekEmptyThinkingCallId = Regex("call_[0-9]+_ET_\\S+")

internal fun String.isDeepSeekEmptyThinkingCallId(): Boolean =
    DeepSeekEmptyThinkingCallId.matches(this)

/** Only a closed settlement set inherits the binding of its generating Success. */
internal data class ReplayToolGroup(
    val callIds: Set<String>,
    val providerId: String?,
    val requestedModel: String?,
)

/** Positions belong to the visible timeline, never to a handoff's read-back range. */
internal data class ReplaySlot(
    val item: AgentCommit,
    val origin: HistoryPosition? = null,
    val delivered: Boolean = false,
    val inbound: Boolean = false,
    val generation: Long? = null,
    val group: ReplayToolGroup? = null,
)

private fun AgentCommit.expandInto(out: MutableList<AgentCommit>, retained: Boolean) {
    if (this is CompactionPoint) retainedItems.forEach { it.expandInto(out, true) }
    when (this) {
        is CompactionPoint.Repaired -> items.forEach { it.expandInto(out, true) }
        is CompactionPoint.Pruned -> items.forEach { it.expandInto(out, true) }
        is CompactionPoint.Summary -> out += copy(retainedItems = emptyList())
        is CompactionPoint.Native -> out += copy(retainedItems = emptyList())
        is CompactionPoint.Handoff -> out += copy(retainedItems = emptyList())
        is IndexEvent.NoSteer.SubagentCreated -> out += checkpointItem()
        is IndexEvent.NoSteer.ProgressNote -> if (retained) out += this
        is IndexEvent.NoSteer.CompactionRejected, is IndexEvent.NoSteer.FailureNotice, is Resume -> Unit
        else -> if (commitType in CommitType.IndexCommitTypes || commitType in CommitType.WorkCommitTypes) out += this
    }
}

private fun AgentCommit.expanded(): List<AgentCommit> = buildList { this@expanded.expandInto(this, false) }

private fun AgentCommit.canBecome(new: AgentCommit): Boolean = when {
    this == new -> true
    this is StableReasoning && new is StableReasoning -> item.copy(encryptedContent = null) == new.item
    new is CompactionPoint.Summary -> this is AgentCommit.CompletedTool || this is UnknownWork
    else -> false
}

/** Match a writer's ordered subsequence, retaining only provenance forced by both extrema. */
internal fun List<ReplaySlot>.recoverSlots(items: List<AgentCommit>): List<ReplaySlot> {
    // Ordinary progress is absent from the source projection even when a writer retained it.
    val targets = items.indices.filter {
        items[it] !is CompactionPoint.Handoff && items[it] !is IndexEvent.NoSteer.ProgressNote
    }
    fun match(reverse: Boolean): IntArray {
        val result = IntArray(items.size) { -1 }
        val step = if (reverse) -1 else 1
        var cursor = if (reverse) lastIndex else 0
        for (i in if (reverse) targets.asReversed() else targets) {
            var j = cursor
            while (j in indices && !get(j).item.canBecome(items[i])) j += step
            if (j !in indices) return IntArray(items.size) { -1 }
            result[i] = j
            cursor = j + step
        }
        return result
    }
    val left = match(false)
    val right = match(true)
    return items.mapIndexed { i, item ->
        val first = left[i]
        val last = right[i]
        if (first < 0 || last < first) return@mapIndexed ReplaySlot(item)
        // Each matching occurrence between the two complete embeddings is feasible.
        // Never give a replacement summary the delivery status of its source pair.
        var common: ReplaySlot? = null
        for (j in first..last) {
            val source = get(j)
            if (!source.item.canBecome(item)) continue
            if (item is CompactionPoint.Summary && source.item !is CompactionPoint.Summary) {
                return@mapIndexed ReplaySlot(item)
            }
            val previous = common
            common = if (previous == null) source.copy(item = item) else ReplaySlot(
                item, previous.origin.takeIf { it == source.origin },
                delivered = previous.delivered && source.delivered,
                inbound = previous.inbound && source.inbound,
                generation = previous.generation.takeIf { it == source.generation },
                group = previous.group.takeIf { previous.generation == source.generation && it == source.group },
            )
        }
        common ?: ReplaySlot(item)
    }
}

private suspend fun KodexAgentStorage.beforePoint(at: HistoryPosition, epoch: RevertClock): List<IndexedAgentCommit> {
    val types = CommitType.IndexCommitTypes + CommitType.WorkCommitTypes
    val pages = mutableListOf<List<IndexedAgentCommit>>()
    var end = at.commitIndex
    while (end > 0) {
        // Both stores limit distinct commit groups and return their parts in ascending order.
        val page = getLastCommitsIn(1L..end, types, 64, epoch)
        if (page.isEmpty()) break
        val visible = page.filter { it.position < at }
        val start = visible.indexOfLast { it.commit is CompactionPoint }
        pages += visible.drop(start.coerceAtLeast(0))
        if (start >= 0) break
        end = page.first().commitIndex - 1
    }
    return pages.asReversed().flatten()
}

internal suspend fun KodexAgentStorage.responsesSlots(
    rows: List<IndexedAgentCommit>, epoch: RevertClock, through: HistoryPosition,
    settled: List<AgentCommit.CompletedTool>, deepSeek: Boolean, selecting: Boolean,
): List<ReplaySlot> {
    val layers = mutableListOf<List<IndexedAgentCommit>>()
    var window = rows
    val needPending = deepSeek && (settled.isNotEmpty() || rows.any { row ->
        row.commit.expanded().any { it is AgentCommit.CompletedTool }
    })
    if (!selecting && !needPending) return buildList {
        for (row in rows) for (item in row.commit.expanded()) {
            add(ReplaySlot(item, row.position.takeUnless { row.commit is CompactionPoint }))
        }
        settled.forEach { add(ReplaySlot(it)) }
    }
    while (true) {
        layers += window
        val first = window.firstOrNull() ?: break
        val point = first.commit as? CompactionPoint ?: break
        if (point.expanded().none {
                it is StableUserMessage || it is AgentCommit.CompletedTool || it is StableReasoning ||
                    selecting && (it is AgentCommit.Steerable || it is CompactionPoint.Summary)
            }) break
        window = beforePoint(first.position, epoch)
    }
    val history = layers.asReversed().flatten()
    // A tool-only generation has no visible row before its first settlement.
    val first = history.firstOrNull()
    val lower = if (needPending && first?.commit !is CompactionPoint) 1L else first?.commitIndex ?: through.commitIndex
    val types = if (needPending) ResponsesReceiptTypes + CommitType.SnapshotPendingTools else ResponsesReceiptTypes
    val evidence = getCommitsIn(lower..through.commitIndex, types, epoch)
        .filter { it.position <= through }
    val receipts = evidence.filter { it.commit.responsesReceipt()?.responses?.outcome == "Success" }
    val steps = evidence.filter { it.commit is StableGeminiModelSteps }.groupBy { it.commitIndex }
    val geminiSteps = steps.keys
    val gemini = evidence.filter { it.commit.responsesReceipt()?.responses?.outcome == "Gemini:Success" }
    val ordinary = receipts.groupBy { it.commitIndex }.filterValues { it.size == 1 }
        .mapValues { it.value.single() } - (geminiSteps + gemini.map { it.commitIndex })
    // Await settlement writes [remaining, local results..., steerables...]. Neither
    // the reduced snapshot nor a local result is model output. Hosted calls are.
    val generated = history.filter { it.commit is StableReasoning || it.commit is AssistantMessage ||
        it.commit is StableServerToolSearch || it.commit is StableWebSearchCall ||
        it.commit is StableImageGenerationCall }.mapTo(mutableSetOf()) { it.commitIndex }
    generated += evidence.filter { it.commit is LlmRequestMeta || it.commit is StableResponsesObservation ||
        it.commit is StableGeminiModelSteps }.map { it.commitIndex }
    val modelGroups = (receipts + gemini).mapTo(mutableSetOf()) { it.commitIndex } + geminiSteps
    val owners = if (needPending) settlementOwners(history, evidence, ordinary, modelGroups, settled) else emptyMap()
    // A receipt can only cover occurrences in its own visible window. Carry delivery
    // across a cut only through the surviving slots, never through the pointer range.
    val dispatches = evidence.filter { it.commit.responsesReceipt()?.responses?.outcome == "Gemini:DispatchPending" }
        .groupBy { it.commit.responsesReceipt()?.responses?.logicalRequestId }
    val stepGroups = geminiSteps.sorted()
    val covered = gemini.mapNotNull { success ->
        val output = steps[success.commitIndex]?.singleOrNull() ?: return@mapNotNull null
        val end = success.commit.responsesReceipt()?.responses ?: return@mapNotNull null
        val dispatch = dispatches[end.logicalRequestId]?.singleOrNull() ?: return@mapNotNull null
        val start = dispatch.commit.responsesReceipt()?.responses ?: return@mapNotNull null
        if (end.logicalRequestId.isBlank() || start.providerId != end.providerId || start.startedAt != end.startedAt ||
            dispatch.commitIndex >= output.commitIndex || output.position >= success.position) return@mapNotNull null
        // Stored requests may send only a suffix. Any usable cursor requires a
        // preceding model step, so only rows beyond every possible cursor are certain.
        val after = when (start.reason) {
            GEMINI_PURE_DISPATCH -> 0L
            GEMINI_STORED_DISPATCH -> stepGroups.getOrNull(stepGroups.binarySearch(output.commitIndex) - 1) ?: 0L
            else -> return@mapNotNull null
        }
        dispatch.commitIndex to (after + 1 until dispatch.commitIndex)
    }
    var lastSuccess: HistoryPosition? = null
    val geminiInputs = mutableListOf<LongRange>()
    fun delivered(item: AgentCommit, at: HistoryPosition): Boolean {
        if (item is UnknownWork) return false
        fun beforeInputEnd(receipt: HistoryPosition?): Boolean =
            receipt != null && at < receipt && at.commitIndex != receipt.commitIndex
        if (beforeInputEnd(lastSuccess)) return true
        return (item is AgentCommit.Steerable || item is CompactionPoint.Summary ||
            item is AgentCommit.CompletedTool) && geminiInputs.any { at.commitIndex in it }
    }
    var slots = emptyList<ReplaySlot>()
    var generation: Long? = null
    val starts = modelGroups.sorted()
    var cursor = 0
    val ordered = layers.asReversed()
    var responsesIndex = 0
    var geminiIndex = 0
    for ((index, layer) in ordered.withIndex()) {
        val cut = ordered.getOrNull(index + 1)?.firstOrNull()?.position
        lastSuccess = null
        geminiInputs.clear()
        while (responsesIndex < receipts.size && (cut == null || receipts[responsesIndex].position < cut)) {
            lastSuccess = receipts[responsesIndex++].position
        }
        while (geminiIndex < covered.size && (cut == null || covered[geminiIndex].first < cut.commitIndex)) {
            geminiInputs += covered[geminiIndex++].second
        }
        slots = buildList {
            for (row in layer) {
                while (cursor < starts.size && starts[cursor] <= row.commitIndex) generation = starts[cursor++]
                val point = row.commit as? CompactionPoint
                val items = row.commit.expanded()
                if (point != null) {
                    // Summary/Native/Handoff own their last slot; only retained inputs come from the old window.
                    val local = point is CompactionPoint.Repaired || point is CompactionPoint.Pruned
                    val retained = if (local) items else items.dropLast(1)
                    for (slot in slots.recoverSlots(retained)) {
                        add(slot.copy(delivered = slot.delivered || delivered(slot.item, row.position)))
                    }
                    if (!local) add(ReplaySlot(items.last(), row.position, delivered(items.last(), row.position)))
                } else for (item in items) {
                    val tool = item is AgentCommit.CompletedTool
                    val owner = if (tool) generation else row.commitIndex.takeIf {
                        it in modelGroups && (item !is StableReasoning || ordinary[it]?.let { end -> row.position < end.position } == true)
                    }
                    add(ReplaySlot(item, row.position, delivered(item, row.position),
                        inbound = item is StableUserMessage && row.commitIndex !in generated,
                        generation = owner, group = if (tool) owners[owner] else null))
                }
            }
        }
    }
    val frozenOwner = modelGroups.maxOrNull()
    return slots + settled.map { ReplaySlot(it, generation = frozenOwner, group = owners[frozenOwner]) }
}

private fun PendingToolCall.canTransitionTo(next: PendingToolCall): Boolean = when {
    this == next -> true
    this !is PendingSpawnTerminal -> false
    next is PendingSpawnTerminal -> terminalId == null && next.terminalId != null &&
        next.copy(terminalId = null, dispatchTicket = null) == this
    next is PendingSpawnTerminalAwait -> callId == next.callId && itemId == next.itemId &&
        arguments == next.arguments && terminalId == next.terminalId
    else -> false
}

private fun PendingToolCall.settles(result: AgentCommit.CompletedTool): Boolean = when (this) {
    is PendingAwait -> result is StableAwait && callId == result.callId && itemId == result.itemId && arguments == result.arguments
    is PendingSpawnTerminal -> result is StableSpawnTerminal && callId == result.callId && itemId == result.itemId && arguments == result.arguments
    is PendingSpawnTerminalAwait -> result is StableSpawnTerminal && callId == result.callId && itemId == result.itemId && arguments == result.arguments
    is PendingReadMedia -> result is StableReadMedia && callId == result.callId && itemId == result.itemId && arguments == result.arguments
    is PendingPatch -> result is StablePatch && callId == result.callId && itemId == result.itemId && diff == result.diff
    is PendingInvalidToolCall -> result is StableInvalidToolCall && toFailedToolEvent(result.message) == result
}

/** Validate original groups, including results omitted by a later checkpoint. Publish only closed sets. */
private fun settlementOwners(
    history: List<IndexedAgentCommit>, evidence: List<IndexedAgentCommit>, ordinary: Map<Long, IndexedAgentCommit>,
    generations: Set<Long>, settled: List<AgentCommit.CompletedTool>,
): Map<Long, ReplayToolGroup> {
    val snapshots = evidence.filter { it.commit is Snapshot.PendingTools }.groupBy { it.commitIndex }
    val results = history.filter { it.commit is AgentCommit.CompletedTool }.groupBy { it.commitIndex }
    val valid = mutableMapOf<Long, ReplayToolGroup>()
    var owner: Long? = null
    var initial = emptySet<String>()
    val remaining = mutableMapOf<String, PendingToolCall>()
    fun consume(result: AgentCommit.CompletedTool): Boolean {
        val call = result.toResponseHistoryItems().firstOrNull() as? ResponseItem.ToolCall ?: return false
        val pending = remaining.remove(call.callId) ?: return false
        return pending.matches(call) && pending.settles(result)
    }
    fun close() {
        val group = owner ?: return
        if (remaining.isNotEmpty()) return
        val receipt = ordinary.getValue(group).commit.responsesReceipt()
        valid[group] = ReplayToolGroup(initial, receipt?.responses?.providerId, receipt?.requestedModel)
    }
    for (group in (generations + snapshots.keys + results.keys).sorted()) {
        val records = snapshots[group].orEmpty()
        val snapshot = records.singleOrNull()?.commit as? Snapshot.PendingTools
        val calls = snapshot?.items?.filterIsInstance<PendingToolCall>().orEmpty()
        val ids = calls.mapTo(mutableSetOf()) { it.callId }
        val complete = snapshot != null && snapshot.items.size == calls.size && ids.size == calls.size
        val completed = results[group].orEmpty()
        if (group in generations) {
            close()
            val receipt = ordinary[group]
            owner = group.takeIf { receipt != null && complete && records.single().position > receipt.position &&
                calls.isNotEmpty() && completed.isEmpty() }
            initial = ids
            remaining.clear()
            calls.associateByTo(remaining) { it.callId }
        } else if (owner != null) {
            if (!complete || completed.any { !consume(it.commit as AgentCommit.CompletedTool) } ||
                calls.size != remaining.size || calls.any { remaining[it.callId]?.canTransitionTo(it) != true }) {
                owner = null
            } else calls.associateByTo(remaining) { it.callId }
        }
    }
    if (settled.all(::consume)) close()
    return valid
}

private fun PendingToolCall.custom(): Boolean =
    this is PendingPatch || this is PendingInvalidToolCall && invocation is PendingInvalidToolInvocation.Custom

private fun PendingToolCall.matches(call: ResponseItem.ToolCall): Boolean {
    if (callId != call.callId || toolNamespace != null) return false
    val custom = custom()
    return when (call) {
        is ResponseItem.FunctionCall -> !custom && toolName == call.name
        is ResponseItem.CustomToolCall -> custom && toolName == call.name
        else -> false
    }
}
