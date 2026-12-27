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

    /**
     * Switch-only selector. Never rejects a legal target on incompatible/oversized history,
     * never requires full-window projectability before generating candidates, never fabricates
     * tool pairs or titles for [StableAcpToolCall], and always retains `fresh(b, [])` as the
     * guaranteed local fallback. Ordinary compaction keeps using [select].
     */
    fun selectForSwitch(
        slots: List<ReplaySlot>,
        pointer: CompactionPoint.Handoff,
        limit: Long?,
        capacity: Long?,
        allowImages: Boolean = true,
        prefixAvailable: Boolean = true,
        goal: SwitchGoal? = null,
        resume: Boolean = true,
    ): SwitchWindowPlan {
        val boundary = HistoryPosition(pointer.throughCommitIndex, pointer.throughPartIndex)
        if (!prefixAvailable) {
            return SwitchWindowPlan(
                mode = SwitchWindowMode.ReplaceWindow,
                boundary = boundary,
                checkpoint = pointer,
                progressEvidence = SwitchProgressEvidence.Unknown("Workspace prefix is temporarily unavailable."),
            )
        }

        data class Evaluated(
            val mode: SwitchWindowMode,
            val checkpoint: CompactionPoint?,
            val size: Long,
            val hasUser: Boolean,
            val progressable: Boolean,
            val score: SwitchFactScore,
            val detail: String,
        )

        val visible = slots.filterNot { it.item is CompactionPoint.Handoff }
        val user = visible.indexOfLast { it.inbound }
        val userOrigin = visible.getOrNull(user)?.origin
        val last = visible.indexOfLast { it.inbound || it.item is StableAskUserEvent || it.item is IndexEvent.Steer.TurnAborted }

        fun isProgressable(recovered: List<ReplaySlot>, hasPointer: Boolean, hasUser: Boolean): Boolean {
            if (goal == null) return if (user >= 0) hasUser else true
            if (goal.evidenceAlternatives.isEmpty()) return false
            val origins = recovered.mapNotNullTo(mutableSetOf()) { it.origin }
            return goal.evidenceAlternatives.any { alt ->
                alt.all { it in origins } || (goal.canReadBack && hasPointer && canFitReadBack(alt, visible, recovered, capacity))
            }
        }

        fun evaluate(
            mode: SwitchWindowMode,
            checkpoint: CompactionPoint?,
            items: List<AgentCommit>,
            detail: String,
            requireExactUser: Boolean,
        ): Evaluated? {
            val isPurePointer = mode == SwitchWindowMode.ReplaceWindow && checkpoint === pointer
            if (!isPurePointer && items.hasUnreplayableRecord(opaque)) return null
            val recovered = if (mode == SwitchWindowMode.ReplayWindow) slots else slots.recoverSlots(items)
            val input = try {
                project(recovered)
            } catch (failure: ReplayProjectionFailure) {
                if (failure.position < 0) throw failure
                return null
            }
            if (!allowImages && (input.containsImageInput() || items.containsImageCommitInput())) return null
            val size = input.cost(protocol)
            if (capacity != null && size > capacity) return null
            val hasUser = if (user >= 0) {
                userOrigin != null && recovered.any { it.inbound && it.origin == userOrigin }
            } else true
            // Do not keep an ambiguous copy pretending to preserve the latest user occurrence.
            if (requireExactUser && user >= 0 && !hasUser) return null
            val hasPointer = items.any { it is CompactionPoint.Handoff }
            val progressable = isProgressable(recovered, hasPointer, hasUser)
            return Evaluated(
                mode = mode,
                checkpoint = checkpoint,
                size = size,
                hasUser = hasUser,
                progressable = progressable,
                score = switchFactScore(recovered),
                detail = detail,
            )
        }

        val valid = mutableListOf<Evaluated>()
        val seenCheckpoints = mutableSetOf<CompactionPoint>()

        val replayEvaluated = evaluate(
            mode = SwitchWindowMode.ReplayWindow,
            checkpoint = null,
            items = slots.map { it.item },
            detail = "replay_window",
            requireExactUser = false,
        )
        if (replayEvaluated != null) {
            valid += replayEvaluated
            val withinSoft = limit == null || replayEvaluated.size < limit
            if (withinSoft && (goal == null || replayEvaluated.progressable)) {
                return SwitchWindowPlan(
                    mode = SwitchWindowMode.ReplayWindow,
                    boundary = boundary,
                    checkpoint = null,
                    progressEvidence = if (goal != null || user < 0 || replayEvaluated.hasUser) {
                        SwitchProgressEvidence.Progressable("Full window replay preserved required facts.")
                    } else {
                        SwitchProgressEvidence.Unknown("Full window replay retained without proven user origin.")
                    },
                )
            }
        }

        val units = buildSwitchUnits(visible)
        val unitOf = IntArray(visible.size) { -1 }
        for ((unitIndex, unit) in units.withIndex()) {
            for (idx in unit.indices) unitOf[idx] = unitIndex
        }

        val trailingUserProbe = visible.getOrNull(user)?.takeIf { allowImages || !it.item.containsImageInput() }
            ?: ReplaySlot(StableUserMessage(listOf(ContentItem.InputText("u"))), inbound = true)

        fun isUnitCompatible(unit: SwitchUnit): Boolean {
            if (!unit.eligible) return false
            val unitSlots = unit.normalizedSlots
            if (unitSlots.map { it.item }.hasUnreplayableRecord(opaque)) return false
            if (!allowImages && unitSlots.containsImageSlotInput()) return false
            val probe = if (deepSeekTarget != null && unit.indices.any { visible[it].item is AgentCommit.CompletedTool } &&
                user >= 0 && unit.indices.last() <= user
            ) unitSlots + trailingUserProbe else unitSlots
            val input = try {
                project(probe)
            } catch (failure: ReplayProjectionFailure) {
                if (failure.position < 0) throw failure
                return false
            }
            if (!allowImages && input.containsImageInput()) return false
            return true
        }

        val compatibleUnitIndices = units.indices.filter { isUnitCompatible(units[it]) }
        val compatibleSet = compatibleUnitIndices.toSet()
        val compatibleIndices = compatibleUnitIndices.flatMap { units[it].indices }.sorted()
        val protectedSet = visible.indices.filterTo(mutableSetOf()) { i ->
            val s = visible[i]
            !s.delivered && (s.item is AgentCommit.Steerable || s.item is AgentCommit.CompletedTool || s.item is CompactionPoint.Summary)
        }
        if (last >= 0) protectedSet += last
        if (user >= 0) protectedSet += user
        // Expand protected items to whole compatible atomic units so tool groups are never split.
        val protectedUnits = protectedSet.mapNotNullTo(mutableSetOf()) { idx -> unitOf[idx].takeIf { it in compatibleSet } }
        val compatibleProtected = protectedUnits.flatMap { units[it].indices }.sorted()
        val split = visible.indices.firstOrNull { i ->
            val s = visible[i]
            i in protectedSet || !s.delivered
        } ?: visible.size
        val compatibleSuffix = compatibleIndices.filter { it >= split }
        val compatibleFromLast = if (last >= 0) compatibleProtected.filter { it >= last } else emptyList()
        val compatibleUserOnly = if (user >= 0 && unitOf[user] in compatibleSet) units[unitOf[user]].indices else emptyList()

        // Group cost estimate for O(n) recency packing when full compatible window exceeds hard capacity.
        val unitCosts = IntArray(units.size) { u ->
            if (u !in compatibleSet) Int.MAX_VALUE else {
                val unit = units[u]
                val probe = if (deepSeekTarget != null && unit.indices.any { visible[it].item is AgentCommit.CompletedTool } &&
                    user >= 0 && unit.indices.last() <= user
                ) unit.normalizedSlots + trailingUserProbe else unit.normalizedSlots
                val est = try {
                    val raw = project(probe).cost(protocol)
                    if (probe !== unit.normalizedSlots) (raw - project(listOf(trailingUserProbe)).cost(protocol)).coerceAtLeast(0L) else raw
                } catch (_: ReplayProjectionFailure) {
                    Long.MAX_VALUE
                }
                est.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }
        }
        val recentFit = if (capacity != null) buildList {
            var remaining = capacity - pointerCost(pointer)
            if (remaining > 0L) {
                for (u in compatibleUnitIndices.asReversed()) {
                    val cost = unitCosts[u].toLong()
                    if (cost <= remaining) {
                        addAll(units[u].indices)
                        remaining -= cost
                    }
                }
            }
        }.sorted() else emptyList()

        val anyRepaired = units.any { it.repaired }
        val anyDropped = compatibleIndices.size != visible.size

        fun buildPruned(indices: List<Int>): CompactionPoint? {
            if (indices.isEmpty()) return null
            val sorted = indices.distinct().sorted()
            val normalizedItems = sorted.map { idx -> units[unitOf[idx]].normalizedByIndex.getValue(idx).item }.toMutableList()
            val boundaryPos = sorted.count { it < split }
            normalizedItems.add(boundaryPos, pointer)
            return CompactionPoint.Pruned(normalizedItems)
        }

        fun disambiguatedVariants(base: List<Int>, targetOrigins: Set<HistoryPosition>): List<List<Int>> {
            if (base.isEmpty() || targetOrigins.isEmpty()) return emptyList()
            val sorted = base.distinct().sorted()
            val baseItems = sorted.map { idx -> units[unitOf[idx]].normalizedByIndex.getValue(idx).item }
            val recovered = slots.recoverSlots(baseItems)
            val variants = mutableListOf<List<Int>>()
            val pigeonhole = sorted.toMutableSet()
            val anchored = sorted.toMutableSet()
            var pigeonholeChanged = false
            var anchoredChanged = false
            for (pos in targetOrigins) {
                val targetIdx = visible.indexOfFirst { it.origin == pos }
                if (targetIdx < 0 || targetIdx !in sorted) continue
                val recoveredSlot = recovered.getOrNull(sorted.indexOf(targetIdx))
                if (recoveredSlot?.origin == pos) continue
                val targetItem = units[unitOf[targetIdx]].normalizedByIndex.getValue(targetIdx).item
                val confusableEarlier = compatibleIndices.filter { q ->
                    q < targetIdx && units[unitOf[q]].normalizedByIndex.getValue(q).item.canMatchSwitchItem(targetItem)
                }
                if (confusableEarlier.isNotEmpty()) {
                    for (q in confusableEarlier) {
                        val u = unitOf[q]
                        if (pigeonhole.addAll(units[u].indices)) pigeonholeChanged = true
                    }
                    val lastConfusable = confusableEarlier.last()
                    val anchor = compatibleIndices.lastOrNull { a ->
                        a in (lastConfusable + 1) until targetIdx &&
                            compatibleIndices.count { other ->
                                val item = units[unitOf[other]].normalizedByIndex.getValue(other).item
                                item.canMatchSwitchItem(units[unitOf[a]].normalizedByIndex.getValue(a).item)
                            } == 1
                    }
                    if (anchor != null) {
                        if (anchored.addAll(units[unitOf[anchor]].indices)) anchoredChanged = true
                    }
                }
            }
            if (pigeonholeChanged) variants += pigeonhole.sorted()
            if (anchoredChanged) variants += anchored.sorted()
            return variants
        }

        val requiredOrigins = buildSet {
            if (userOrigin != null) add(userOrigin)
            goal?.evidenceAlternatives?.forEach { addAll(it) }
        }

        val candidateSpecs = mutableListOf<Pair<String, CompactionPoint>>()
        if (anyRepaired && !anyDropped) {
            val repairedItems = compatibleIndices.map { idx -> units[unitOf[idx]].normalizedByIndex.getValue(idx).item }
            if (repairedItems.isNotEmpty()) {
                candidateSpecs += "repaired_full" to CompactionPoint.Repaired(repairedItems)
            }
        }
        val baseSets = mutableListOf<Pair<String, List<Int>>>(
            "compatible_all" to compatibleIndices,
            "compatible_suffix" to compatibleSuffix,
            "compatible_protected" to compatibleProtected,
            "compatible_from_last" to compatibleFromLast,
            "compatible_user_only" to compatibleUserOnly,
            "compatible_recent_fit" to recentFit,
        )
        if (goal != null) {
            val byOrigin = visible.withIndex().mapNotNull { (idx, slot) -> slot.origin?.let { it to idx } }.toMap()
            for ((altIdx, alt) in goal.evidenceAlternatives.withIndex()) {
                val altUnits = alt.mapNotNullTo(mutableSetOf()) { pos ->
                    byOrigin[pos]?.let { unitOf[it] }?.takeIf { it in compatibleSet }
                }
                if (altUnits.size == alt.size) {
                    val altOnly = altUnits.flatMap { units[it].indices }.sorted()
                    baseSets += "goal_${altIdx}_only" to altOnly
                    if (user >= 0 && unitOf[user] in compatibleSet) {
                        baseSets += "goal_${altIdx}_with_user" to (altOnly + units[unitOf[user]].indices).distinct().sorted()
                    }
                }
            }
        }
        for ((label, indices) in baseSets) {
            buildPruned(indices)?.let { candidateSpecs += label to it }
            for ((vIdx, variant) in disambiguatedVariants(indices, requiredOrigins).withIndex()) {
                buildPruned(variant)?.let { candidateSpecs += "${label}_disambig_$vIdx" to it }
            }
        }
        for ((label, point) in candidateSpecs) {
            if (!seenCheckpoints.add(point)) continue
            val items = when (point) {
                is CompactionPoint.Pruned -> point.items
                is CompactionPoint.Repaired -> point.items
                else -> listOf(point)
            }
            evaluate(SwitchWindowMode.ReplaceWindow, point, items, label, requireExactUser = user >= 0 && point.hasConfusableUser(visible, user))?.let {
                valid += it
            }
        }

        // Guaranteed local totality: always attempt fresh(b, []).
        val pure = evaluate(
            mode = SwitchWindowMode.ReplaceWindow,
            checkpoint = pointer,
            items = listOf(pointer),
            detail = "fresh_empty",
            requireExactUser = false,
        )
        if (pure != null) valid += pure

        val scope = when {
            resume && goal != null && valid.any { it.progressable } -> valid.filter { it.progressable }
            resume && goal == null && user >= 0 && valid.any { it.hasUser } -> valid.filter { it.hasUser }
            else -> valid
        }
        if (scope.isEmpty()) {
            val pointerCost = pointerCost(pointer)
            val gap = if (capacity != null && pointerCost > capacity) {
                "Pointer request exceeds target capacity ($pointerCost > $capacity)."
            } else {
                "No dispatchable candidate fit target constraints."
            }
            return SwitchWindowPlan(
                mode = SwitchWindowMode.ReplaceWindow,
                boundary = boundary,
                checkpoint = pointer,
                progressEvidence = SwitchProgressEvidence.Blocked(gap),
            )
        }

        val maximal = maximalSwitchCandidates(scope) { it.score }
        val replayWinner = maximal.firstOrNull { it.mode == SwitchWindowMode.ReplayWindow }
        val chosen = when {
            replayWinner != null && (limit == null || replayWinner.size < limit) -> replayWinner
            replayWinner != null && limit != null -> maximal.firstOrNull { it.mode == SwitchWindowMode.ReplaceWindow && it.size < limit } ?: replayWinner
            limit != null -> maximal.firstOrNull { it.size < limit } ?: maximal.first()
            else -> maximal.first()
        }
        val evidence = when {
            chosen.progressable && goal != null -> SwitchProgressEvidence.Progressable("Candidate '${chosen.detail}' satisfies goal evidence.")
            chosen.progressable && user >= 0 -> SwitchProgressEvidence.Progressable("Candidate '${chosen.detail}' retains proven latest user input.")
            chosen.progressable -> SwitchProgressEvidence.Progressable("Candidate '${chosen.detail}' is legal and dispatchable.")
            goal != null && goal.evidenceAlternatives.isEmpty() -> SwitchProgressEvidence.Unknown("Goal evidence requirements are unknown.")
            else -> SwitchProgressEvidence.Blocked("No legal dispatchable candidate preserved required facts; fell back to '${chosen.detail}'.")
        }
        return SwitchWindowPlan(
            mode = chosen.mode,
            boundary = boundary,
            checkpoint = chosen.checkpoint,
            progressEvidence = evidence,
        )
    }

    private fun pointerCost(pointer: CompactionPoint.Handoff): Long = try {
        project(listOf(ReplaySlot(pointer))).cost(protocol)
    } catch (_: ReplayProjectionFailure) {
        Long.MAX_VALUE
    }

    private fun canFitReadBack(
        evidence: Set<HistoryPosition>,
        visible: List<ReplaySlot>,
        recovered: List<ReplaySlot>,
        capacity: Long?,
    ): Boolean {
        if (capacity == null) return true
        val existingOrigins = recovered.mapNotNullTo(mutableSetOf()) { it.origin }
        val missing = visible.filter { it.origin != null && it.origin in evidence && it.origin !in existingOrigins }
        if (missing.size != evidence.count { it !in existingOrigins }) return false
        return try {
            project(recovered + missing).cost(protocol) <= capacity
        } catch (failure: ReplayProjectionFailure) {
            if (failure.position < 0) throw failure
            false
        }
    }

    private data class SwitchUnit(
        val indices: List<Int>,
        val normalizedByIndex: Map<Int, ReplaySlot>,
        val eligible: Boolean,
        val repaired: Boolean,
    ) {
        val normalizedSlots: List<ReplaySlot> get() = indices.map { normalizedByIndex.getValue(it) }
    }

    private fun buildSwitchUnits(visible: List<ReplaySlot>): List<SwitchUnit> {
        val units = mutableListOf<SwitchUnit>()
        var i = 0
        while (i < visible.size) {
            val slot = visible[i]
            val item = slot.item
            when {
                item is StableAcpToolCall -> {
                    // Never merge ACP fallback tools into native pairs or synthesize tool calls/titles.
                    units += SwitchUnit(listOf(i), mapOf(i to slot), eligible = false, repaired = false)
                    i++
                }
                deepSeekTarget != null && item is AgentCommit.CompletedTool && item.callId == null -> {
                    units += SwitchUnit(listOf(i), mapOf(i to slot), eligible = false, repaired = false)
                    i++
                }
                item is UnknownWork || (item is CompactionPoint.Native && listOf(item).hasUnreplayableRecord(opaque)) -> {
                    units += SwitchUnit(listOf(i), mapOf(i to slot), eligible = false, repaired = false)
                    i++
                }
                item is IndexEvent.NoSteer.ProgressNote && (item.systemNotice || item.message == "History reverted.") -> {
                    units += SwitchUnit(listOf(i), mapOf(i to slot), eligible = false, repaired = false)
                    i++
                }
                item is StableReasoning && listOf(item).hasUnreplayableRecord(opaque) -> {
                    val stripped = item.item.copy(encryptedContent = null)
                    val readable = stripped.summary.isNotEmpty() || !stripped.content.isNullOrEmpty()
                    val normalized = if (readable) slot.copy(item = StableReasoning(stripped)) else slot
                    units += SwitchUnit(listOf(i), mapOf(i to normalized), eligible = readable, repaired = true)
                    i++
                }
                item is AgentCommit.CompletedTool || (deepSeekTarget != null && (item is StableReasoning || item is AssistantMessage)) -> {
                    val groupIndices = mutableListOf<Int>()
                    val normalizedMap = mutableMapOf<Int, ReplaySlot>()
                    var repaired = false
                    var owner: Long? = null
                    var sawTool = false
                    var j = i
                    while (j < visible.size) {
                        val nextSlot = visible[j]
                        val nextItem = nextSlot.item
                        when (nextItem) {
                            is StableAcpToolCall -> break
                            is AgentCommit.CompletedTool -> {
                                if (deepSeekTarget != null && nextItem.callId == null) break
                                if (sawTool && owner != null && nextSlot.generation != null && owner != nextSlot.generation) break
                                if (sawTool && groupIndices.isNotEmpty() && visible[groupIndices.last()].group != nextSlot.group) break
                                sawTool = true
                                if (nextSlot.generation != null) owner = nextSlot.generation
                                groupIndices += j
                                normalizedMap[j] = nextSlot
                                j++
                            }
                            is StableReasoning, is AssistantMessage -> {
                                if (sawTool) break
                                if (owner != null && nextSlot.generation != null && owner != nextSlot.generation) break
                                if (nextSlot.generation != null) owner = nextSlot.generation
                                val norm = if (nextItem is StableReasoning && listOf(nextItem).hasUnreplayableRecord(opaque)) {
                                    val stripped = nextItem.item.copy(encryptedContent = null)
                                    val readable = stripped.summary.isNotEmpty() || !stripped.content.isNullOrEmpty()
                                    repaired = true
                                    if (!readable) break
                                    nextSlot.copy(item = StableReasoning(stripped))
                                } else nextSlot
                                groupIndices += j
                                normalizedMap[j] = norm
                                j++
                                if (deepSeekTarget == null) break
                            }
                            else -> break
                        }
                    }
                    if (groupIndices.isEmpty()) {
                        units += SwitchUnit(listOf(i), mapOf(i to slot), eligible = false, repaired = repaired)
                        i++
                    } else {
                        units += SwitchUnit(groupIndices, normalizedMap, eligible = true, repaired = repaired)
                        i = j
                    }
                }
                else -> {
                    val norm = if (item is CompactionRetainedItem) slot.copy(item = item.checkpointItem()) else slot
                    units += SwitchUnit(listOf(i), mapOf(i to norm), eligible = true, repaired = false)
                    i++
                }
            }
        }
        return units
    }
}

/**
 * Optional goal evidence specification (`E_g`) for switch selection.
 * Each alternative set contains [HistoryPosition] occurrences that must all be available together.
 * An empty [evidenceAlternatives] means `E_g = ∅` (unknown), never `{∅}`.
 */
internal data class SwitchGoal(
    val evidenceAlternatives: List<Set<HistoryPosition>>,
    val canReadBack: Boolean = false,
)

internal enum class SwitchFactKind {
    Inbound,
    Constraint,
    Payload,
    Title,
}

internal data class SwitchFactScore(
    val layer0: Map<HistoryPosition, Set<SwitchFactKind>>,
    val layer1: Map<HistoryPosition, Set<SwitchFactKind>>,
)

private fun AgentCommit.canMatchSwitchItem(new: AgentCommit): Boolean = when {
    this == new -> true
    this is StableReasoning && new is StableReasoning -> item.copy(encryptedContent = null) == new.item
    else -> false
}

private fun CompactionPoint.hasConfusableUser(visible: List<ReplaySlot>, userIndex: Int): Boolean {
    val userItem = visible.getOrNull(userIndex)?.item ?: return false
    val items = when (this) {
        is CompactionPoint.Pruned -> items
        is CompactionPoint.Repaired -> items
        else -> return false
    }
    return items.any { it.canMatchSwitchItem(userItem) }
}

private fun switchFactScore(recovered: List<ReplaySlot>): SwitchFactScore {
    val layer0 = mutableMapOf<HistoryPosition, MutableSet<SwitchFactKind>>()
    val layer1 = mutableMapOf<HistoryPosition, MutableSet<SwitchFactKind>>()
    for (slot in recovered) {
        val pos = slot.origin ?: continue
        when {
            slot.inbound -> layer0.getOrPut(pos) { mutableSetOf() } += SwitchFactKind.Inbound
            slot.item is StableAskUserEvent || slot.item is IndexEvent.Steer.TurnAborted ||
                (!slot.delivered && slot.item is AgentCommit.Steerable) ->
                layer0.getOrPut(pos) { mutableSetOf() } += SwitchFactKind.Constraint
            !slot.delivered ->
                layer1.getOrPut(pos) { mutableSetOf() } +=
                    if (slot.item is CompactionPoint.Summary) SwitchFactKind.Title else SwitchFactKind.Payload
        }
    }
    return SwitchFactScore(layer0, layer1)
}

/**
 * Confirmed recency partial order:
 * - Compare Layer 0 (current inbound/active constraints) first; only if equal compare Layer 1.
 * - Within a differing layer, inspect the latest differing occurrence `p` in the symmetric difference.
 * - Strictly larger fact set at `p` wins (+1 / -1); otherwise returns 0 (equal or incomparable) and stops.
 */
internal fun compareSwitchFactMap(
    a: Map<HistoryPosition, Set<SwitchFactKind>>,
    b: Map<HistoryPosition, Set<SwitchFactKind>>,
): Int {
    val latestDiff = (a.keys + b.keys)
        .filter { pos -> a[pos].orEmpty() != b[pos].orEmpty() }
        .maxOrNull() ?: return 0
    val fa = a[latestDiff].orEmpty()
    val fb = b[latestDiff].orEmpty()
    return when {
        fa.containsAll(fb) && fa.size > fb.size -> 1
        fb.containsAll(fa) && fb.size > fa.size -> -1
        else -> 0
    }
}

internal fun compareSwitchFactScore(a: SwitchFactScore, b: SwitchFactScore): Int {
    if (a.layer0 != b.layer0) return compareSwitchFactMap(a.layer0, b.layer0)
    return compareSwitchFactMap(a.layer1, b.layer1)
}

/** Anti-chain filter: never pass a partial order to `sortedWith`. */
internal fun <T> maximalSwitchCandidates(candidates: List<T>, score: (T) -> SwitchFactScore): List<T> =
    candidates.filter { candidate ->
        val candidateScore = score(candidate)
        candidates.none { other -> compareSwitchFactScore(score(other), candidateScore) > 0 }
    }
