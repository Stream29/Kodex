package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.openai.client.contract.RemoteCompactionPurpose
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.provider.llm.deepseek.*
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonPrimitive

internal suspend fun ModelRequest.commitRemoteResponsesWindow(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    headIndex: Long,
    purpose: RemoteCompactionPurpose,
    window: List<AgentCommit>,
    allowCipherRecovery: Boolean,
    compact: suspend () -> CompactionPoint.Native,
    recoverCipher: suspend () -> Long?,
    beforeCommit: suspend (Boolean) -> Unit = {},
): Long? {
    requireActiveTurn()
    val checkpoint = try {
        compact()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        failure.requireCipherRecovery(allowCipherRecovery, window)
        return recoverCipher()
    }
    val windowRequiresImage = window.containsImageCommitInput()
    return storage.commitRetainedView(listOfNotNull(
        checkpoint, settings.nextContextWindow(),
        Resume().takeIf { purpose != RemoteCompactionPurpose.Manual },
    ), headIndex, frontier.revertClock) { batch, head ->
        requireActiveTurn()
        beforeCommit(windowRequiresImage || batch.containsImageCommitInput())
        commit(frontier, batch, replayThrough = head)
    }
}

private class Segments(slots: List<ReplaySlot>, deepSeekTarget: AgentProviderConfig.Responses?) {
    val boundaries = mutableSetOf<Int>()
    val tools = mutableListOf<IntRange>()
    val cuts = mutableSetOf<Int>()

    init {
        val user = slots.indexOfLast { it.inbound }
        var start = -1
        var owner: Long? = null
        val pairs = mutableListOf<Int>()
        fun needsTitle(range: IntRange): Boolean {
            val target = deepSeekTarget ?: return false
            if (range.last <= user) return false
            val generation = owner ?: return true
            val group = slots[pairs.first()].group ?: return true
            if (group.callIds.size != pairs.size) return true
            // Settlement verified the payloads; a retained group must still contain every original ID.
            val ids = pairs.mapTo(mutableSetOf()) { i ->
                val slot = slots[i]
                if (slot.generation != generation || slot.group != group) return true
                (slot.item as AgentCommit.CompletedTool).callId ?: return true
            }
            if (ids != group.callIds) return true

            // Native groups need no reasoning proof. Imports must carry their own plaintext or ET marker.
            if (group.providerId == target.providerId && group.requestedModel == target.model.value) return false
            return ids.none { it.isDeepSeekEmptyThinkingCallId() } && range.none {
                slots[it].generation == generation && (slots[it].item as? StableReasoning)?.plaintext() != null
            }
        }
        fun finish() {
            if (pairs.isNotEmpty()) {
                val range = start..pairs.last()
                tools += range
                if (needsTitle(range)) cuts += pairs
            }
            pairs.clear()
            owner = null
            start = -1
        }
        for ((i, slot) in slots.withIndex()) {
            when (slot.item) {
                is IndexEvent.NoSteer.ProgressNote, is IndexEvent.NoSteer.SubagentCreated -> continue
                is StableReasoning, is AssistantMessage, is AgentCommit.CompletedTool -> {
                    if (pairs.isNotEmpty() && slot.item !is AgentCommit.CompletedTool ||
                        owner != null && slot.generation != null && owner != slot.generation) {
                        boundaries += i
                        finish()
                    }
                    if (start < 0) start = i
                    if (slot.generation != null) owner = slot.generation
                    if (slot.item is AgentCommit.CompletedTool) pairs += i
                }
                else -> finish()
            }
        }
        finish()
    }
}

internal class ResponsesWindow(
    private val settings: KodexAgentSettings,
    private val protocol: OpenAiResponsesProtocol,
    private val prefix: String,
    private val tools: List<ToolSpec>,
    private val agent: AgentId?,
    private val epoch: Long,
    private val opaque: Boolean = protocol.policy.nativeCompaction,
) {
    private val runner = settings.runner as AgentRunnerSettings.Responses
    private val deepSeekTarget = runner.providerConfig.takeIf { protocol.policy === DeepSeekResponses }

    fun project(slots: List<ReplaySlot>): ResponsesRequestInput = project(slots, null)

    // Validate the original pairs and payloads before replacing any group with titles.
    private fun project(slots: List<ReplaySlot>, beforeCut: Segments?): ResponsesRequestInput {
        if (!protocol.policy.supports(runner, tools)) throw ReplayProjectionFailure(-1, "Unsupported options or tools.")
        val items = slots.map { it.item }
        if (items.hasUnreplayableRecord(opaque)) throw ReplayProjectionFailure(0, "Incompatible Responses history.")
        val input = if (deepSeekTarget != null) {
            val segments = beforeCut ?: Segments(slots, deepSeekTarget)
            val projected = projectDeepSeekHistory(items.renderHandoffs(agent, epoch), runner.providerConfig.model,
                segments.boundaries, retainedProgress = true)
            for ((index, item) in projected.withIndex()) {
                val output = when (item) {
                    is ResponseItem.FunctionCallOutput -> item.output
                    is ResponseItem.CustomToolCallOutput -> item.output
                    else -> continue
                }
                val body = output.body as? FunctionCallOutputBody.ContentItems ?: continue
                if (body.items.any { it is FunctionCallOutputContentItem.EncryptedContent }) {
                    throw ReplayProjectionFailure(index, "Encrypted tool output cannot be replayed by DeepSeek.")
                }
            }
            if (beforeCut == null) segments.cuts.firstOrNull()?.let {
                throw ReplayProjectionFailure(it, "Incompatible active DeepSeek tool group.")
            }
            projected
        } else ModelHistoryProjection(agent, epoch).project(listOf(CompactionPoint.Repaired(items)))
        return ResponsesRequestInput(responsesRequestInstructions(settings, prefix), input, tools)
    }

    private fun readable(slots: List<ReplaySlot>): ResponsesRequestInput? = try {
        project(slots)
    } catch (failure: ReplayProjectionFailure) {
        if (failure.position < 0) throw failure
        null
    }

    fun select(
        slots: List<ReplaySlot>, pointer: CompactionPoint.Handoff, limit: Long?, cause: HandoffCause, capacity: Long?,
    ): CompactionPoint? {
        val segments = Segments(slots, deepSeekTarget)
        val cuts = segments.cuts
        val cipher = cause == HandoffCause.Cipher
        val rejected = cause == HandoffCause.Rejected
        val nativeRejected = cipher && deepSeekTarget == null && slots.any { it.item is CompactionPoint.Native }
        var removedNative = false
        var prune = cuts.isNotEmpty()
        val compatible = slots.map { slot ->
            val item = slot.item
            val replacement = when {
                item is StableReasoning && (listOf(item).hasUnreplayableRecord(opaque) ||
                    cipher && !nativeRejected && !item.item.encryptedContent.isNullOrEmpty()) ->
                    item.copy(item = item.item.copy(encryptedContent = null))
                item is CompactionPoint.Native && (nativeRejected || listOf(item).hasUnreplayableRecord(opaque)) -> {
                    // Retained inputs already have their own slots. Keep this boundary
                    // through validation and title replacement; pruned() emits one pointer.
                    removedNative = true
                    prune = true
                    pointer
                }
                item is UnknownWork -> {
                    prune = true
                    CompactionPoint.Summary("Unreadable historical record; do not infer actions or effects.")
                }
                else -> item
            }
            slot.copy(item = replacement, delivered = slot.delivered && item !is UnknownWork)
        }
        val validated = project(compatible, segments)
        val repair = prune || compatible != slots
        if (cipher && !repair) return null
        val cost = if (repair) 0L else validated.cost(protocol)
        val overflow = !repair && capacity != null && cost > capacity
        if (!repair && !overflow && cause == HandoffCause.Soft && limit == null) return null
        val fixed = if (cuts.isEmpty()) compatible else compatible.mapIndexed { i, slot ->
            if (i !in cuts) return@mapIndexed slot
            val item = slot.item
            val name = if (item is StableSpawnTerminal) item.arguments.name else when (
                val call = item.toResponseHistoryItems().firstOrNull()
            ) {
                is ResponseItem.FunctionCall -> call.name
                is ResponseItem.CustomToolCall -> call.name
                else -> throw ReplayProjectionFailure(i, "Missing local tool title.")
            }
            slot.copy(item = CompactionPoint.Summary("Historical tool intent only: ${JsonPrimitive(name)}"), delivered = false)
        }
        val visible = fixed.filterNot { it.item is CompactionPoint.Handoff }
        val user = visible.indexOfLast { it.inbound }
        val last = visible.indexOfLast { it.inbound || it.item is StableAskUserEvent || it.item is IndexEvent.Steer.TurnAborted }
        val protected = visible.indices.filterTo(mutableSetOf()) { i ->
            val s = visible[i]
            !s.delivered && (s.item is AgentCommit.Steerable || s.item is AgentCommit.CompletedTool || s.item is CompactionPoint.Summary)
        }
        if (last >= 0) protected += last
        if (user >= 0) protected += user
        // Map original units across pointer removal without merging adjacent segments.
        val positions = IntArray(fixed.size)
        var next = 0
        for (i in fixed.indices) if (fixed[i].item !is CompactionPoint.Handoff) positions[i] = next++
        val units = segments.tools.map {
            positions[it.first]..positions[it.last]
        }
        for (range in units) {
            if (visible[range.last].item is AgentCommit.CompletedTool && range.any { it in protected }) {
                protected.addAll(range)
            }
        }
        var split = visible.indices.firstOrNull { it in protected || !visible[it].delivered } ?: visible.size
        // A title is no longer a tool; still start its current
        // suffix at the original leading reasoning/message, not at the title.
        for (range in units) if (split in range) split = range.first
        fun pruned(indices: List<Int>, boundary: Int): CompactionPoint.Pruned {
            val items = indices.map { visible[it].item }.toMutableList()
            items.add(indices.count { it < boundary }, pointer)
            return CompactionPoint.Pruned(items)
        }
        val all = visible.indices.toList()
        val full = if (repair && !prune) CompactionPoint.Repaired(fixed.map { it.item }) else pruned(all, split)
        val required = all.filter { it in protected }
        val minimum = pruned(required, 0)
        val candidates = listOf(full, pruned(all.drop(split), 0), minimum).distinct()
        var fallback: CompactionPoint? = null
        var minimumBlocked = false
        fun evaluate(candidate: CompactionPoint, keepUser: Boolean = user >= 0): Boolean {
            val items = when (candidate) {
                is CompactionPoint.Pruned -> candidate.items
                is CompactionPoint.Repaired -> candidate.items
                else -> error("Not a local window")
            }
            if (removedNative && items.all { it is CompactionPoint.Handoff }) return false
            val recovered = slots.recoverSlots(items)
            val input = readable(recovered)
            val lostUser = keepUser && recovered.none { it.inbound && it.origin == visible[user].origin }
            if (input == null || lostUser) {
                if (candidate == minimum) minimumBlocked = true
                return false
            }
            val size = input.cost(protocol)
            if (capacity != null && size > capacity) {
                if (candidate == minimum) minimumBlocked = true
                return false
            }
            if (!repair) {
                // Re-rendering or moving the pointer alone is not a reduction.
                if (items.count { it !is CompactionPoint.Handoff } >= visible.size) return false
                if (size >= cost && !(rejected && input.unmeteredParts() < validated.unmeteredParts())) return false
            }
            if (fallback == null && (repair || overflow || rejected || cause == HandoffCause.Manual)) fallback = candidate
            return limit == null || size < limit
        }
        for (candidate in candidates) if (evaluate(candidate)) return candidate
        if (fallback != null) return fallback
        if (!repair && !overflow && !rejected) return null
        // DS-R9 III.5: only the protected combination itself can exhaust this
        // guarantee. A soft miss or rejection of a larger prefix is not proof.
        val minimumRejected = rejected && !repair && required.size == visible.size
        if (last > 0 && required.any { it < last } && (minimumBlocked || minimumRejected)) {
            val smaller = pruned(required.filter { it >= last }, 0)
            if (evaluate(smaller, keepUser = user >= last)) return smaller
        }
        return fallback
    }
}
