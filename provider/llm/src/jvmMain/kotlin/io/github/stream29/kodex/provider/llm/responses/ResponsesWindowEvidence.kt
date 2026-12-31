package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.toFailedToolEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.provider.llm.CompactionPrefix
import io.github.stream29.kodex.provider.llm.CompactionSplit
import io.github.stream29.kodex.provider.llm.acp.AcpBranchIdentity
import io.github.stream29.kodex.provider.llm.acp.AcpInboundOriginSlotSpec
import io.github.stream29.kodex.provider.llm.acp.buildInboundOriginCompactionGroups
import io.github.stream29.kodex.provider.llm.acp.computeSuffixOriginalClosureThrough
import io.github.stream29.kodex.provider.llm.acp.isAcpInboundType
import io.github.stream29.kodex.provider.llm.acp.preserveCheckpointGroupForRecut
import io.github.stream29.kodex.provider.llm.acp.resolvePendingEmptyByGroup
import io.github.stream29.kodex.provider.llm.gemini.GEMINI_PURE_DISPATCH
import io.github.stream29.kodex.provider.llm.gemini.GEMINI_STORED_DISPATCH
import io.github.stream29.kodex.provider.llm.selectCompactionPrefix
import io.github.stream29.kodex.provider.llm.splitCompaction

private val DeepSeekEmptyThinkingCallId = Regex("call_[0-9]+_ET_\\S+")

internal fun String.isDeepSeekEmptyThinkingCallId(): Boolean =
    DeepSeekEmptyThinkingCallId.matches(this)

internal val ResponsesWindowTypes: Set<CommitType> =
    CommitType.IndexCommitTypes + CommitType.WorkCommitTypes + ResponsesReceiptTypes +
        CommitType.SnapshotPendingTools + CommitType.Continuation + CommitType.CompletedSuccess +
        CommitType.CompletedFailure

/** Only a closed settlement set inherits the binding of its generating Success. */
internal data class ReplayToolGroup(
    val callIds: Set<String>,
    val providerId: String?,
    val requestedModel: String?,
)

/**
 * Active-window slot only (W ++ D ++ Δ). Historical items belong exclusively in
 * [ResponsesEvidence.history]. [origin] is set only for real strict-suffix rows in D;
 * checkpoint-internal W items and settlement Δ items always keep [origin] null.
 */
internal data class ReplaySlot(
    val item: AgentCommit,
    val origin: HistoryPosition? = null,
    val delivered: Boolean = false,
    val inbound: Boolean = false,
    val generation: Long? = null,
    val group: ReplayToolGroup? = null,
    val privateBinding: CompactionPrivateBinding? = null,
)

/**
 * Single-window Responses evidence built strictly from one checkpoint and its strict suffix.
 * [history] and [artifact] are never mixed into [work].
 */
internal data class ResponsesEvidence(
    val history: List<CompactionRetainedItem>,
    val artifact: CompactionPoint?,
    val work: List<ReplaySlot>,
    val groups: List<CompactionGroup>,
    val windowState: CompactionWindowState?,
    val ambiguous: Boolean,
) {
    fun split(spans: List<IntRange> = emptyList()): CompactionSplit {
        check(!ambiguous) { "Cannot split an ambiguous legacy checkpoint." }
        val firstProtected = work.indexOfFirst { slot ->
            slot.item is UnknownWork ||
                (!slot.delivered && (slot.item is AgentCommit.Steerable ||
                    slot.item is AgentCommit.CompletedTool ||
                    slot.item is CompactionPoint.Summary))
        }.takeIf { it >= 0 } ?: work.size
        return splitCompaction(
            work = work.map { it.item },
            firstProtected = firstProtected,
            groups = groups,
            spans = work.generationSpans() + spans,
        )
    }

    /**
     * Legacy closed-range split used only by `acpSummaryAt` (`allowUnclosedInbound = true`):
     * protects checkpoint active items, `UnknownWork`, non-inbound undelivered items, and
     * settlement `Δ`, while allowing unclosed suffix inbound items to fold into `closed`.
     */
    fun splitAllowingUnclosedSuffixInbound(
        checkpointActiveCount: Int,
        settledCount: Int = 0,
        spans: List<IntRange> = emptyList(),
    ): CompactionSplit {
        check(!ambiguous) { "Cannot split an ambiguous legacy checkpoint." }
        val settledStart = (work.size - settledCount).coerceAtLeast(checkpointActiveCount)
        val firstProtected = work.withIndex().indexOfFirst { (index, slot) ->
            slot.item is UnknownWork ||
                index >= settledStart ||
                (!slot.delivered && (
                    index < checkpointActiveCount ||
                        slot.item is AgentCommit.CompletedTool ||
                        slot.item is CompactionPoint.Summary ||
                        (slot.item is AgentCommit.Steerable && !slot.item.isAcpInboundType())
                    ))
        }.takeIf { it >= 0 } ?: work.size
        val filteredGroups = groups.filter { it.end <= checkpointActiveCount || it.role != CompactionRole.Inbound }
        return splitCompaction(
            work = work.map { it.item },
            firstProtected = firstProtected,
            groups = filteredGroups,
            spans = work.generationSpans() + spans,
        )
    }

    fun prefix(split: CompactionSplit): CompactionPrefix {
        check(!ambiguous) { "Cannot re-cut an ambiguous legacy checkpoint." }
        val cut = split.closed.size
        require(cut in 0..work.size && cut + split.active.size == work.size) {
            "CompactionSplit does not match this evidence window."
        }
        require((0 until cut).all { work[it].item == split.closed[it] }) {
            "CompactionSplit closed items do not match this evidence window."
        }
        require((0 until split.active.size).all { work[cut + it].item == split.active[it] }) {
            "CompactionSplit active items do not match this evidence window."
        }
        val latestInbound = work.indexOfLast { it.inbound }.takeIf { it >= 0 }
        val trustedSpawnNames = (0 until cut).filterTo(mutableSetOf()) { i ->
            val slot = work[i]
            slot.item is StableSpawnTerminal && slot.group != null
        }
        return selectCompactionPrefix(
            oldP = history,
            oldAnchor = windowState?.anchor,
            closed = split.closed,
            latestInbound = latestInbound,
            trustedSpawnNames = trustedSpawnNames,
        )
    }
}

internal suspend fun KodexAgentStorage.responsesSlots(
    head: TimelineHead,
    settled: List<AgentCommit.CompletedTool> = emptyList(),
    throughPartIndex: Int = Int.MAX_VALUE,
    branch: AcpBranchIdentity? = null,
): ResponsesEvidence {
    val window = modelWindowAt(head, ResponsesWindowTypes, throughPartIndex)
    val pendingByFinalGroup = resolvePendingEmptyByGroup(window, head.revertClock)
    return window.responsesSlots(
        settled = settled,
        branch = branch,
        pendingEmptyAtGroup = { groupIndex -> pendingByFinalGroup[groupIndex] == true },
    )
}

internal fun ModelWindow.responsesSlots(
    settled: List<AgentCommit.CompletedTool> = emptyList(),
    branch: AcpBranchIdentity? = null,
    pendingEmptyAtGroup: (Long) -> Boolean = { true },
): ResponsesEvidence {
    val checkpointRow = checkpoint
    val checkpoint = checkpointRow?.commit as? CompactionPoint
    require(checkpointRow == null || checkpoint != null) { "ModelWindow checkpoint must be a CompactionPoint." }
    if (checkpointRow != null) {
        require(suffix.all { it.position > checkpointRow.position && it.commit !is CompactionPoint }) {
            "ModelWindow suffix must contain only non-checkpoint parts strictly after checkpoint."
        }
    } else {
        require(suffix.none { it.commit is CompactionPoint }) {
            "ModelWindow suffix must not contain a CompactionPoint."
        }
    }

    val expanded = checkpoint?.expandWindow()
    val history = expanded?.history.orEmpty()
    val artifact = expanded?.artifact
    val activeItems = expanded?.active.orEmpty()
    val windowState = expanded?.windowState
    val ambiguous = expanded?.ambiguous == true

    val receipts = suffix.filter { it.commit.responsesReceipt()?.responses?.outcome == "Success" }
    val steps = suffix.filter { it.commit is StableGeminiModelSteps }.groupBy { it.commitIndex }
    val geminiSteps = steps.keys
    val gemini = suffix.filter { it.commit.responsesReceipt()?.responses?.outcome == "Gemini:Success" }
    val geminiGroups = geminiSteps + gemini.map { it.commitIndex }
    val ordinary = receipts.groupBy { it.commitIndex }
        .filterValues { it.size == 1 }
        .mapValues { it.value.single() } - geminiGroups

    // Await settlement writes [remaining, local results..., steerables...]. Neither
    // the reduced snapshot nor a local result is model output. Hosted calls are.
    val generated = suffix.filter {
        it.commit is StableReasoning || it.commit is AssistantMessage ||
            it.commit is StableServerToolSearch || it.commit is StableWebSearchCall ||
            it.commit is StableImageGenerationCall ||
            it.commit is LlmRequestMeta || it.commit is StableResponsesObservation ||
            it.commit is StableGeminiModelSteps
    }.mapTo(mutableSetOf()) { it.commitIndex }
    val modelGroups = (receipts + gemini).mapTo(mutableSetOf()) { it.commitIndex } + geminiSteps
    val hasTools = settled.isNotEmpty() || suffix.any { it.commit is AgentCommit.CompletedTool }
    val owners = if (hasTools) settlementOwners(suffix, ordinary, modelGroups, settled) else emptyMap()

    val dispatches = suffix.filter { it.commit.responsesReceipt()?.responses?.outcome == "Gemini:DispatchPending" }
        .groupBy { it.commit.responsesReceipt()?.responses?.logicalRequestId }
    val stepGroups = geminiSteps.sorted()
    val geminiInputs = gemini.mapNotNull { success ->
        val output = steps[success.commitIndex]?.singleOrNull() ?: return@mapNotNull null
        val end = success.commit.responsesReceipt()?.responses ?: return@mapNotNull null
        val dispatch = dispatches[end.logicalRequestId]?.singleOrNull() ?: return@mapNotNull null
        val start = dispatch.commit.responsesReceipt()?.responses ?: return@mapNotNull null
        if (end.logicalRequestId.isBlank() || start.providerId != end.providerId || start.startedAt != end.startedAt ||
            dispatch.commitIndex >= output.commitIndex || output.position >= success.position
        ) return@mapNotNull null
        // Stored requests may send only a suffix; without an earlier step in this window,
        // coverage before the dispatch cannot be proven.
        val after = when (start.reason) {
            GEMINI_PURE_DISPATCH -> 0L
            GEMINI_STORED_DISPATCH -> {
                val prevIndex = stepGroups.binarySearch(output.commitIndex) - 1
                stepGroups.getOrNull(prevIndex) ?: return@mapNotNull null
            }
            else -> return@mapNotNull null
        }
        (after + 1) until dispatch.commitIndex
    }

    // Delivery is established strictly by original closure shared with AcpHistoryQueries and
    // AcpContinuation: pre-wire C, legacy null-wait cursors, compaction copies, alert Finals,
    // failed/aborted groups, non-empty pending tools, fake watermarks, and same-group items
    // never prove receipt.
    val coveredThrough = computeSuffixOriginalClosureThrough(
        checkpointRow = checkpointRow,
        suffix = suffix,
        responsesSuccessCommitIndices = receipts.mapTo(mutableSetOf()) { it.commitIndex } - geminiGroups,
        geminiGroups = geminiGroups,
        pendingEmptyAtGroup = pendingEmptyAtGroup,
    )

    fun isGeminiCoverable(item: AgentCommit): Boolean =
        item is AgentCommit.Steerable || item is CompactionPoint.Summary || item is AgentCommit.CompletedTool

    val responsesCoversCheckpoint = checkpointRow != null && checkpointRow.commitIndex <= coveredThrough
    val geminiCoversCheckpoint = checkpointRow != null && geminiInputs.any { checkpointRow.commitIndex in it }
    fun coveredBySuffixReceipt(item: AgentCommit): Boolean =
        item !is UnknownWork && (responsesCoversCheckpoint || (isGeminiCoverable(item) && geminiCoversCheckpoint))

    fun deliveredInSuffix(item: AgentCommit, at: HistoryPosition): Boolean =
        item !is UnknownWork && (at.commitIndex <= coveredThrough ||
            (isGeminiCoverable(item) && geminiInputs.any { at.commitIndex in it }))

    val rawGroups = if (ambiguous) emptyList() else windowState?.groups.orEmpty()
    val groupIndexAt = IntArray(activeItems.size) { -1 }
    for ((groupIndex, g) in rawGroups.withIndex()) {
        for (i in g.first until g.end) groupIndexAt[i] = groupIndex
    }

    val suffixOriginSpecs = mutableListOf<AcpInboundOriginSlotSpec>()
    val workSlots = buildList<ReplaySlot> {
        for ((index, item) in activeItems.withIndex()) {
            if (ambiguous) {
                add(ReplaySlot(item))
                continue
            }
            val gi = groupIndexAt[index]
            val g = if (gi >= 0) rawGroups[gi] else null
            // CompactionDelivery.Unknown is never treated as delivered or as a sent marker.
            val delivered = when {
                item is UnknownWork -> false
                g == null -> coveredBySuffixReceipt(item)
                g.status == CompactionDelivery.Covered -> true
                g.status == CompactionDelivery.Unknown -> false
                else -> coveredBySuffixReceipt(item)
            }
            val inbound = item is StableUserMessage && g?.role == CompactionRole.Inbound
            val genGroup = g?.takeIf {
                it.role == CompactionRole.Generation || (it.role == CompactionRole.Result && it.callIds.isNotEmpty())
            }
            // Negative IDs distinguish checkpoint-local generations from positive suffix commitIndex values.
            val generation = if (genGroup != null) -(gi + 1L) else null
            val toolGroup = if (genGroup != null && item is AgentCommit.CompletedTool && genGroup.callIds.isNotEmpty()) {
                ReplayToolGroup(genGroup.callIds.toSet(), genGroup.providerId, genGroup.requestedModel)
            } else null
            add(ReplaySlot(item, origin = null, delivered = delivered, inbound = inbound, generation = generation, group = toolGroup))
        }

        val responseCounts = suffix.asSequence()
            .filter { it.commit is LlmRequestMeta.Response || it.commit is StableResponsesObservation }
            .groupingBy { it.commitIndex }.eachCount()
        fun provenance(row: IndexedAgentCommit): CompactionPrivateBinding? {
            val end = ordinary[row.commitIndex] ?: return null
            if (end.position <= row.position || responseCounts[row.commitIndex] != 1) return null
            val response = end.commit as? LlmRequestMeta.Response ?: return null
            if (response.timingScope != LlmRequestMeta.ResponseTimingScope.ModelResponse) return null
            val diagnostics = response.diagnostics ?: return null
            return response.privateBinding?.takeIf {
                diagnostics.requestedModel == it.model && diagnostics.responses?.providerId == it.providerId
            }
        }
        var generation: Long? = null
        val starts = modelGroups.sorted()
        var cursor = 0
        for (row in suffix) {
            while (cursor < starts.size && starts[cursor] <= row.commitIndex) generation = starts[cursor++]
            val item = row.commit
            if (!item.isResponsesWorkCommit()) continue
            val tool = item is AgentCommit.CompletedTool
            val owner = if (tool) generation else row.commitIndex.takeIf {
                it in modelGroups && (item !is StableReasoning || ordinary[it]?.let { end -> row.position < end.position } == true)
            }
            val delivered = deliveredInSuffix(item, row.position)
            val generatedGroup = row.commitIndex in generated
            val slotIndex = size
            add(
                ReplaySlot(
                    item = item,
                    origin = row.position,
                    delivered = delivered,
                    inbound = item is StableUserMessage && !generatedGroup,
                    generation = owner,
                    group = if (tool) owners[owner] else null,
                    privateBinding = if (item is StableReasoning) provenance(row) else null,
                ),
            )
            if (branch != null) {
                suffixOriginSpecs += AcpInboundOriginSlotSpec(
                    slotIndex = slotIndex,
                    commit = item,
                    origin = row.position,
                    delivered = delivered,
                    generatedGroup = generatedGroup,
                )
            }
        }

        val frozenOwner = modelGroups.maxOrNull()
        for (tool in settled) {
            add(ReplaySlot(tool, origin = null, generation = frozenOwner, group = owners[frozenOwner]))
        }
    }

    val resolvedGroups = if (ambiguous) {
        windowState?.groups.orEmpty()
    } else {
        // Preserve businessId across re-cuts on Pending inbound groups; never promote Unknown.
        val checkpointGroups = rawGroups.map { g ->
            val allDelivered = (g.first until g.end).all { workSlots[it].delivered }
            preserveCheckpointGroupForRecut(g, allDelivered)
        }
        checkpointGroups + buildSuffixGroups(workSlots, activeItems.size, suffixOriginSpecs, branch)
    }

    return ResponsesEvidence(
        history = history,
        artifact = artifact,
        work = workSlots,
        groups = resolvedGroups,
        windowState = windowState,
        ambiguous = ambiguous,
    )
}

private fun AgentCommit.isResponsesWorkCommit(): Boolean =
    (commitType in CommitType.IndexCommitTypes || commitType in CommitType.WorkCommitTypes) &&
        this !is CompactionPoint &&
        this !is IndexEvent.NoSteer.FailureNotice &&
        this !is IndexEvent.NoSteer.CompactionRejected

private fun List<ReplaySlot>.generationSpans(): List<IntRange> {
    val ranges = mutableMapOf<Long, IntRange>()
    for ((index, slot) in withIndex()) {
        val gen = slot.generation ?: continue
        ranges[gen] = ranges[gen]?.let { it.first..index } ?: (index..index)
    }
    return ranges.values.filter { it.first < it.last }
}

private fun buildSuffixGroups(
    work: List<ReplaySlot>,
    startIndex: Int,
    suffixOriginSpecs: List<AcpInboundOriginSlotSpec>,
    branch: AcpBranchIdentity?,
): List<CompactionGroup> {
    if (startIndex >= work.size) return emptyList()
    val result = mutableListOf<CompactionGroup>()
    val byGeneration = linkedMapOf<Long, MutableList<Int>>()
    val activeOriginGroups = if (branch != null) {
        buildInboundOriginCompactionGroups(suffixOriginSpecs, branch)
    } else {
        emptyList()
    }
    val coveredByOriginGroup = BooleanArray(work.size)
    for (group in activeOriginGroups) {
        result += group
        for (i in group.first until group.end) coveredByOriginGroup[i] = true
    }
    for (index in startIndex until work.size) {
        val slot = work[index]
        if (slot.inbound && !coveredByOriginGroup[index]) {
            result += CompactionGroup(
                first = index,
                end = index + 1,
                role = CompactionRole.Inbound,
                status = if (slot.delivered) CompactionDelivery.Covered else CompactionDelivery.Pending,
            )
        }
        slot.generation?.let { gen -> byGeneration.getOrPut(gen) { mutableListOf() }.add(index) }
    }
    for ((gen, indices) in byGeneration) {
        val first = indices.first()
        val last = indices.last()
        val hasForeignSlot = (first..last).any { idx ->
            val slot = work[idx]
            coveredByOriginGroup[idx] ||
                (slot.generation != gen &&
                    (slot.generation != null || slot.inbound || slot.item is AgentCommit.Steerable || slot.item.isAcpInboundType()))
        }
        // Keep interrupted generations protected via generationSpans without mislabeling foreign steers.
        if (hasForeignSlot) continue
        val toolIndices = indices.filter { work[it].item is AgentCommit.CompletedTool }
        if (toolIndices.isEmpty()) continue
        val toolGroup = work[toolIndices.first()].group
            ?.takeIf { expected -> toolIndices.all { work[it].group == expected } }
        val safeCallIds = toolGroup?.callIds?.toList()
            ?.takeIf { ids -> ids.isNotEmpty() && ids.none(String::isBlank) && ids.toSet().size == ids.size }
        val allDelivered = (first..last).all { work[it].delivered }
        if (safeCallIds != null) {
            result += CompactionGroup(
                first = first,
                end = last + 1,
                role = CompactionRole.Generation,
                status = if (allDelivered) CompactionDelivery.Covered else CompactionDelivery.Pending,
                callIds = safeCallIds,
                providerId = toolGroup?.providerId?.takeIf(String::isNotBlank),
                requestedModel = toolGroup?.requestedModel?.takeIf(String::isNotBlank),
            )
        } else if (!allDelivered) {
            result += CompactionGroup(
                first = first,
                end = last + 1,
                role = CompactionRole.Generation,
                status = CompactionDelivery.Pending,
            )
        }
    }
    return result.sortedBy { it.first }
}

private fun PendingToolCall.canTransitionTo(next: PendingToolCall): Boolean = when {
    this == next -> true
    this is PendingPatch && next is PendingPatch ->
        callId == next.callId && itemId == next.itemId && diff == next.diff && (
            (dispatchState == PatchDispatchState.NotDispatched && next.dispatchState is PatchDispatchState.MayHaveRun) ||
                (dispatchState is PatchDispatchState.MayHaveRun && next.dispatchState == PatchDispatchState.NotDispatched)
            )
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

/** Validate original groups strictly within the current window's suffix. Publish only closed sets. */
private fun settlementOwners(
    suffix: List<IndexedAgentCommit>,
    ordinary: Map<Long, IndexedAgentCommit>,
    generations: Set<Long>,
    settled: List<AgentCommit.CompletedTool>,
): Map<Long, ReplayToolGroup> {
    val snapshots = suffix.filter { it.commit is Snapshot.PendingTools }.groupBy { it.commitIndex }
    val results = suffix.filter { it.commit is AgentCommit.CompletedTool }.groupBy { it.commitIndex }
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
            owner = group.takeIf {
                receipt != null && complete && records.single().position > receipt.position &&
                    calls.isNotEmpty() && completed.isEmpty()
            }
            initial = ids
            remaining.clear()
            calls.associateByTo(remaining) { it.callId }
        } else if (owner != null) {
            if (!complete || completed.any { !consume(it.commit as AgentCommit.CompletedTool) } ||
                calls.size != remaining.size || calls.any { remaining[it.callId]?.canTransitionTo(it) != true }
            ) {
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
