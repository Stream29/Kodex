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
import io.github.stream29.kodex.provider.llm.WindowBranch
import io.github.stream29.kodex.provider.llm.decodeInboundOrigin
import io.github.stream29.kodex.provider.llm.encodeInboundOrigin
import io.github.stream29.kodex.provider.llm.selectCompactionPrefix
import io.github.stream29.kodex.provider.llm.splitCompaction

private val DeepSeekEmptyThinkingCallId = Regex("call_[0-9]+_ET_\\S+")

internal fun String.isDeepSeekEmptyThinkingCallId(): Boolean =
    DeepSeekEmptyThinkingCallId.matches(this)

internal val ResponsesWindowTypes: Set<CommitType> =
    CommitType.IndexCommitTypes + CommitType.WorkCommitTypes + CommitType.LogOther + CommitType.LogProviderRequest +
        CommitType.SnapshotPendingTools + CommitType.Continuation + CommitType.CompletedSuccess +
        CommitType.CompletedFailure

/** Only a closed settlement set inherits the binding of its generating Success. */
internal data class ReplayToolGroup(val callIds: Set<String>, val providerId: String?, val requestedModel: String?)

/**
 * Active-window slot (W ++ D ++ Δ). Only strict-suffix rows in D carry a non-null [origin].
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

/** Single-window evidence built strictly from one [CompactionPoint] and its strict suffix. */
internal data class ResponsesEvidence(
    val history: List<CompactionRetainedItem>,
    val artifact: CompactionPoint.Artifact?,
    val work: List<ReplaySlot>,
    val groups: List<CompactionGroup>,
    val windowState: CompactionWindowState?,
) {
    fun split(spans: List<IntRange> = emptyList()): CompactionSplit {
        val firstProtected = work.indexOfFirst { slot ->
            slot.item is UnknownWork ||
                (!slot.delivered && (slot.item is AgentCommit.Steerable || slot.item is AgentCommit.CompletedTool))
        }.takeIf { it >= 0 } ?: work.size
        return splitCompaction(work.map { it.item }, firstProtected, groups, work.generationSpans() + spans)
    }

    fun prefix(split: CompactionSplit): CompactionPrefix {
        val cut = split.closed.size
        require(cut in 0..work.size && cut + split.active.size == work.size) {
            "CompactionSplit does not match this evidence window."
        }
        require((0 until cut).all { work[it].item == split.closed[it] } &&
            (0 until split.active.size).all { work[cut + it].item == split.active[it] }
        ) {
            "CompactionSplit items do not match this evidence window."
        }
        val latestInbound = work.indexOfLast { it.inbound }.takeIf { it >= 0 }
        val trustedSpawnNames = (0 until cut).filterTo(mutableSetOf()) { i ->
            val slot = work[i]
            slot.item is StableSpawnTerminal && slot.group != null
        }
        return selectCompactionPrefix(history, windowState?.anchor, split.closed, latestInbound, trustedSpawnNames)
    }
}

/** Resolves `pendingEmpty` per commit group for non-alert `AssistantMessage.Final` rows in [window]. */
internal suspend fun KodexAgentStorage.resolvePendingEmptyByGroup(
    window: ModelWindow,
    revertClock: RevertClock,
): Map<Long, Boolean> {
    val pendingByFinalGroup = mutableMapOf<Long, Boolean>()
    for (row in window.suffix) {
        val final = row.commit as? AssistantMessage.Final ?: continue
        if (final.alertKind != null || row.commitIndex in pendingByFinalGroup) continue
        val inSuffix = window.suffix.lastOrNull {
            it.commitIndex <= row.commitIndex && it.commit is Snapshot.PendingTools
        }?.commit as? Snapshot.PendingTools
        pendingByFinalGroup[row.commitIndex] = if (inSuffix != null) {
            inSuffix.items.isEmpty()
        } else {
            (getEffectivePendingCommitAt(row.commitIndex, revertClock)?.commit as? Snapshot.PendingTools)?.items.isNullOrEmpty()
        }
    }
    return pendingByFinalGroup
}

internal suspend fun KodexAgentStorage.responsesSlots(
    head: TimelineHead,
    settled: List<AgentCommit.CompletedTool> = emptyList(),
    throughPartIndex: Int = Int.MAX_VALUE,
    branch: WindowBranch? = null,
): ResponsesEvidence {
    val window = modelWindowAt(head, ResponsesWindowTypes, throughPartIndex)
    val pendingByFinalGroup = resolvePendingEmptyByGroup(window, head.revertClock)
    return window.responsesSlots(settled, branch) { pendingByFinalGroup[it] == true }
}

internal fun ModelWindow.responsesSlots(
    settled: List<AgentCommit.CompletedTool> = emptyList(),
    branch: WindowBranch? = null,
    pendingEmptyAtGroup: (Long) -> Boolean = { true },
): ResponsesEvidence {
    val checkpointRow = checkpoint
    val point = checkpointRow?.commit as? CompactionPoint
    require(checkpointRow == null || point != null) { "ModelWindow checkpoint must be a CompactionPoint." }
    var previousPosition: HistoryPosition? = checkpointRow?.position
    for (part in suffix) {
        require(part.commit !is CompactionPoint) { "ModelWindow suffix must not contain a CompactionPoint." }
        require(previousPosition == null || previousPosition < part.position) {
            "ModelWindow suffix must contain strictly ordered parts after checkpoint."
        }
        previousPosition = part.position
    }

    val history = point?.retainedItems.orEmpty()
    val artifact = point?.artifact
    val activeItems = point?.active.orEmpty()
    val windowState = point?.windowState?.let { state ->
        val safeBinding = state.privateBinding?.takeIf { it.isScopedTo(branch) }
        if (safeBinding == state.privateBinding) state else state.copy(privateBinding = null)
    }

    val suffixByGroup = suffix.groupBy { it.commitIndex }
    val cleanGroups = suffixByGroup.filterValues { !groupHasFailureAbortOrAlert(it) }.keys
    val steps = suffix.filter { it.commit is StableGeminiModelSteps }.groupBy { it.commitIndex }
    val geminiSteps = steps.keys
    val receipts = suffix.filter {
        it.commitIndex in cleanGroups && it.commit.receiptDiagnostics()?.responses?.outcome == "Success"
    }
    val gemini = suffix.filter { row ->
        row.commitIndex in cleanGroups && row.commit.receiptDiagnostics()?.responses?.outcome == "Gemini:Success"
    }
    val geminiByGroup = gemini.groupBy { it.commitIndex }
    val geminiGroups = geminiSteps + geminiByGroup.keys
    val receiptsByGroup = receipts.groupBy { it.commitIndex }
    val ordinary = receiptsByGroup.filterValues { it.size == 1 }.mapValues { it.value.single() } - geminiGroups

    // Local settlement snapshots/results are not model output; hosted calls and model logs are.
    val generated = suffix.filter {
        it.commit is StableReasoning || it.commit is AssistantMessage ||
            it.commit is StableServerToolSearch || it.commit is StableWebSearchCall ||
            it.commit is StableImageGenerationCall ||
            it.commit is LlmRequestMeta || it.commit is StableResponsesObservation ||
            it.commit is StableGeminiModelSteps
    }.mapTo(mutableSetOf()) { it.commitIndex }
    val modelGroups = (receipts + gemini).mapTo(mutableSetOf()) { it.commitIndex } + geminiSteps
    val hasTools = settled.isNotEmpty() || suffix.any { it.commit.isClientCompletedTool() }
    val owners = if (hasTools) settlementOwners(suffix, ordinary, modelGroups, settled) else emptyMap()

    // Delivery is proven only by clean committed success groups strictly after the checkpoint.
    // Dispatch logs, Usage-only rows, alert Finals, failed/aborted groups, non-empty pending tools,
    // and same-group items never prove receipt.
    val coveredThrough = computeSuffixOriginalClosureThrough(
        checkpointRow, suffixByGroup, cleanGroups, ordinary.keys, geminiGroups, pendingEmptyAtGroup,
    )
    val geminiCoveredThrough = geminiSteps.mapNotNull { groupIndex ->
        if (checkpointRow != null && groupIndex == checkpointRow.commitIndex) return@mapNotNull null
        if (groupIndex !in cleanGroups) return@mapNotNull null
        val output = steps[groupIndex]?.singleOrNull() ?: return@mapNotNull null
        val groupRows = suffixByGroup[groupIndex].orEmpty()
        val hasNonSuccessReceipt = groupRows.any { row ->
            row.commit.receiptDiagnostics()?.responses?.outcome?.let { it != "Gemini:Success" && it != "Success" } == true
        }
        if (hasNonSuccessReceipt) return@mapNotNull null
        val successReceipt = (geminiByGroup[groupIndex].orEmpty() + receiptsByGroup[groupIndex].orEmpty()).singleOrNull()
        val receiptOk = successReceipt != null && successReceipt.position > output.position
        val completedOk = groupRows.any { it.commit is Completed.Success && it.position > output.position }
        if (!receiptOk && !completedOk) return@mapNotNull null
        (groupIndex - 1L).takeIf { it > 0L }
    }.maxOrNull() ?: 0L

    fun isGeminiCoverable(item: AgentCommit): Boolean =
        item is AgentCommit.Steerable || item is AgentCommit.CompletedTool

    val responsesCoversCheckpoint = checkpointRow != null && checkpointRow.commitIndex <= coveredThrough
    val geminiCoversCheckpoint = checkpointRow != null && checkpointRow.commitIndex <= geminiCoveredThrough
    fun coveredBySuffixReceipt(item: AgentCommit): Boolean =
        item !is UnknownWork && (responsesCoversCheckpoint || (isGeminiCoverable(item) && geminiCoversCheckpoint))
    fun deliveredInSuffix(item: AgentCommit, at: HistoryPosition): Boolean =
        item !is UnknownWork && (at.commitIndex <= coveredThrough || (isGeminiCoverable(item) && at.commitIndex <= geminiCoveredThrough))

    val rawGroups = windowState?.groups.orEmpty()
    val groupIndexAt = IntArray(activeItems.size) { -1 }
    for ((gi, g) in rawGroups.withIndex()) for (i in g.first until g.end) groupIndexAt[i] = gi

    val suffixOriginSpecs = mutableListOf<InboundOriginSlotSpec>()
    val workSlots = buildList<ReplaySlot> {
        for ((index, item) in activeItems.withIndex()) {
            val gi = groupIndexAt[index]
            val g = if (gi >= 0) rawGroups[gi] else null
            // CompactionDelivery.Unknown is never treated as delivered or as a sent marker.
            val delivered = when {
                item is UnknownWork || g?.status == CompactionDelivery.Unknown -> false
                g?.status == CompactionDelivery.Covered -> true
                else -> coveredBySuffixReceipt(item)
            }
            val inbound = item is StableUserMessage && g?.role == CompactionRole.Inbound
            val genGroup = g?.takeIf {
                it.role == CompactionRole.Generation || (it.role == CompactionRole.Result && it.callIds.isNotEmpty())
            }
            // Negative IDs distinguish checkpoint-local generations from positive suffix commitIndex values.
            val generation = if (genGroup != null) -(gi + 1L) else null
            val toolGroup = if (genGroup != null && item.isClientCompletedTool() && genGroup.callIds.isNotEmpty()) {
                ReplayToolGroup(genGroup.callIds.toSet(), genGroup.providerId, genGroup.requestedModel)
            } else null
            add(ReplaySlot(item, null, delivered, inbound, generation, toolGroup))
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
            return response.privateBinding?.takeIf { binding ->
                binding.isScopedTo(branch) &&
                    diagnostics.requestedModel == binding.model &&
                    diagnostics.responses?.providerId == binding.providerId
            }
        }
        var generation: Long? = null
        val starts = modelGroups.sorted()
        var cursor = 0
        for (row in suffix) {
            while (cursor < starts.size && starts[cursor] <= row.commitIndex) generation = starts[cursor++]
            val item = row.commit
            if (!item.isResponsesWorkCommit()) continue
            val clientTool = item.isClientCompletedTool()
            val owner = when {
                clientTool -> generation
                item is StableAcpToolCall -> null
                else -> row.commitIndex.takeIf {
                    it in modelGroups && (item !is StableReasoning || ordinary[it]?.let { end -> row.position < end.position } == true)
                }
            }
            val delivered = deliveredInSuffix(item, row.position)
            val generatedGroup = row.commitIndex in generated
            val slotIndex = size
            add(
                ReplaySlot(
                    item, row.position, delivered, item is StableUserMessage && !generatedGroup,
                    owner, if (clientTool) owners[owner] else null, if (item is StableReasoning) provenance(row) else null,
                ),
            )
            if (branch != null) suffixOriginSpecs += InboundOriginSlotSpec(slotIndex, item, row.position, delivered, generatedGroup)
        }

        val frozenOwner = modelGroups.maxOrNull()
        for (tool in settled) {
            val clientTool = tool.isClientCompletedTool()
            add(
                ReplaySlot(
                    item = tool,
                    origin = null,
                    generation = if (clientTool) frozenOwner else null,
                    group = if (clientTool) owners[frozenOwner] else null,
                ),
            )
        }
    }

    // Preserve businessId across re-cuts on Pending inbound groups; never promote Unknown.
    // Clear stale branch-mismatched origin businessId conservatively when branch is known.
    val checkpointGroups = rawGroups.map { g ->
        val allDelivered = (g.first until g.end).all { workSlots[it].delivered }
        when {
            g.status == CompactionDelivery.Pending && allDelivered ->
                g.copy(status = CompactionDelivery.Covered, businessId = null)
            g.status == CompactionDelivery.Pending && g.role == CompactionRole.Inbound && branch != null && g.businessId != null -> {
                val decoded = decodeInboundOrigin(g.businessId)
                if (decoded == null || !decoded.matchesBranch(branch)) g.copy(businessId = null) else g
            }
            else -> g
        }
    }
    val resolvedGroups = checkpointGroups + buildSuffixGroups(workSlots, activeItems.size, suffixOriginSpecs, branch)
    return ResponsesEvidence(history, artifact, workSlots, resolvedGroups, windowState)
}

private fun CompactionPrivateBinding.isScopedTo(branch: WindowBranch?): Boolean =
    agentId != null && revertClock != null &&
        (branch == null || (agentId == branch.agentId && revertClock == branch.revertClock.value))

private fun AgentCommit.receiptDiagnostics(): TokenCountDiagnostics? = when (this) {
    is StableResponsesObservation -> diagnostics
    is LlmRequestMeta.Response -> diagnostics
    else -> null
}

private fun AgentCommit.isResponsesWorkCommit(): Boolean =
    (commitType in CommitType.IndexCommitTypes || commitType in CommitType.WorkCommitTypes) &&
        this !is CompactionPoint &&
        this !is IndexEvent.NoSteer.FailureNotice &&
        this !is IndexEvent.NoSteer.CompactionRejected

private fun AgentCommit.isClientCompletedTool(): Boolean =
    this is StableAwait || this is StablePatch || this is StableSpawnTerminal ||
        this is StableReadMedia || this is StableFallbackJsonTool || this is StableInvalidToolCall

private fun AgentCommit.isInboundEvent(): Boolean =
    commitType == CommitType.IndexEventSteer || commitType == CommitType.WorkEvent

private fun groupHasFailureAbortOrAlert(groupRows: List<IndexedAgentCommit>): Boolean =
    groupRows.any { row ->
        val commit = row.commit
        commit is Completed.Failure ||
            commit is IndexEvent.Steer.TurnAborted ||
            (commit is AssistantMessage && commit.alertKind != null)
    }

private fun isSafeGenuineFinalTrailer(commit: AgentCommit): Boolean = when (commit) {
    is Snapshot.PendingTools -> commit.items.isEmpty()
    is KodexAgentSettings, is LlmRequestMeta.Usage, is Completed.Success,
    is IndexEvent.NoSteer.ProgressNote, is Snapshot.AskUser, -> true
    is LlmRequestMeta.Response -> commit.timingScope == LlmRequestMeta.ResponseTimingScope.PromptTurn
    is StableRetry -> commit.attempt <= 0
    else -> false
}

private fun computeSuffixOriginalClosureThrough(
    checkpointRow: IndexedAgentCommit?,
    suffixByGroup: Map<Long, List<IndexedAgentCommit>>,
    cleanGroups: Set<Long>,
    responsesSuccessCommitIndices: Set<Long>,
    geminiGroups: Set<Long>,
    pendingEmptyAtGroup: (Long) -> Boolean,
): Long {
    var coveredThrough = responsesSuccessCommitIndices
        .filter { checkpointRow == null || it != checkpointRow.commitIndex }
        .maxOfOrNull { it - 1L }?.coerceAtLeast(0L) ?: 0L
    for ((groupIndex, groupRows) in suffixByGroup) {
        if (checkpointRow != null && checkpointRow.commitIndex == groupIndex) continue
        if (groupIndex !in cleanGroups || groupIndex in geminiGroups) continue
        val prior = groupIndex - 1L
        if (prior <= 0L) continue
        val inlinePending = groupRows.lastOrNull { it.commit is Snapshot.PendingTools }?.commit as? Snapshot.PendingTools
        val groupPendingEmpty = inlinePending?.items?.isEmpty() ?: pendingEmptyAtGroup(groupIndex)
        for (row in groupRows) {
            val closed = when (val commit = row.commit) {
                is LlmRequestMeta.Response -> commit.timingScope == LlmRequestMeta.ResponseTimingScope.PromptTurn
                is AssistantMessage.Final -> commit.alertKind == null && groupPendingEmpty && groupRows.all { part ->
                    part.position <= row.position || isSafeGenuineFinalTrailer(part.commit)
                }
                is Completed.Success -> true
                else -> false
            }
            if (closed) coveredThrough = maxOf(coveredThrough, prior)
        }
    }
    return coveredThrough
}

private data class InboundOriginSlotSpec(
    val slotIndex: Int,
    val commit: AgentCommit,
    val origin: HistoryPosition,
    val delivered: Boolean,
    val generatedGroup: Boolean,
)

private fun buildInboundOriginCompactionGroups(
    slots: List<InboundOriginSlotSpec>,
    branch: WindowBranch,
): List<CompactionGroup> {
    val eligible = slots.filter { !it.delivered && !it.generatedGroup && it.commit.isInboundEvent() }
    if (eligible.isEmpty()) return emptyList()
    val result = mutableListOf<CompactionGroup>()
    var firstSlot = eligible[0].slotIndex
    var lastSlot = firstSlot
    var startOrigin = eligible[0].origin
    var lastOrigin = startOrigin
    fun flush() {
        result += CompactionGroup(
            firstSlot, lastSlot + 1, CompactionRole.Inbound, CompactionDelivery.Pending,
            businessId = encodeInboundOrigin(branch, startOrigin),
        )
    }
    for (i in 1 until eligible.size) {
        val next = eligible[i]
        val contiguousSlot = next.slotIndex == lastSlot + 1
        val contiguousPart = next.origin.commitIndex == lastOrigin.commitIndex &&
            next.origin.partIndex.toLong() == lastOrigin.partIndex.toLong() + 1L
        if (contiguousSlot && contiguousPart) {
            lastSlot = next.slotIndex
            lastOrigin = next.origin
        } else {
            flush()
            firstSlot = next.slotIndex
            lastSlot = next.slotIndex
            startOrigin = next.origin
            lastOrigin = next.origin
        }
    }
    flush()
    return result
}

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
    suffixOriginSpecs: List<InboundOriginSlotSpec>,
    branch: WindowBranch?,
): List<CompactionGroup> {
    if (startIndex >= work.size) return emptyList()
    val result = mutableListOf<CompactionGroup>()
    val byGeneration = linkedMapOf<Long, MutableList<Int>>()
    val activeOriginGroups = branch?.let { buildInboundOriginCompactionGroups(suffixOriginSpecs, it) }.orEmpty()
    val coveredByOriginGroup = BooleanArray(work.size)
    for (group in activeOriginGroups) {
        result += group
        for (i in group.first until group.end) coveredByOriginGroup[i] = true
    }
    for (index in startIndex until work.size) {
        val slot = work[index]
        if (slot.inbound && !coveredByOriginGroup[index]) {
            result += CompactionGroup(
                index, index + 1, CompactionRole.Inbound,
                if (slot.delivered) CompactionDelivery.Covered else CompactionDelivery.Pending,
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
                    (slot.generation != null || slot.inbound || slot.item is AgentCommit.Steerable || slot.item.isInboundEvent()))
        }
        // Keep interrupted generations protected via generationSpans without mislabeling foreign steers.
        if (hasForeignSlot) continue
        val toolIndices = indices.filter { work[it].item.isClientCompletedTool() }
        if (toolIndices.isEmpty()) continue
        val toolGroup = work[toolIndices.first()].group
            ?.takeIf { expected -> toolIndices.all { work[it].group == expected } }
        val safeCallIds = toolGroup?.callIds?.toList()
            ?.takeIf { ids -> ids.isNotEmpty() && ids.none(String::isBlank) && ids.toSet().size == ids.size }
        val allDelivered = (first..last).all { work[it].delivered }
        if (safeCallIds != null) {
            result += CompactionGroup(
                first, last + 1, CompactionRole.Generation,
                if (allDelivered) CompactionDelivery.Covered else CompactionDelivery.Pending,
                callIds = safeCallIds,
                providerId = toolGroup.providerId?.takeIf(String::isNotBlank),
                requestedModel = toolGroup.requestedModel?.takeIf(String::isNotBlank),
            )
        } else if (!allDelivered) {
            result += CompactionGroup(first, last + 1, CompactionRole.Generation, CompactionDelivery.Pending)
        }
    }
    return result.sortedBy { it.first }
}

private fun PendingToolCall.canTransitionTo(next: PendingToolCall): Boolean = when {
    this == next -> true
    this is PendingAwait && next is PendingAwait ->
        callId == next.callId && itemId == next.itemId && arguments == next.arguments &&
            timeoutAt == next.timeoutAt && !outcomeFrozen && next.outcomeFrozen &&
            immediateOutcome == null && next.immediateOutcome == null
    this is PendingPatch && next is PendingPatch ->
        callId == next.callId && itemId == next.itemId && diff == next.diff && (
            (dispatchState == PatchDispatchState.NotDispatched && next.dispatchState is PatchDispatchState.MayHaveRun) ||
                (dispatchState is PatchDispatchState.MayHaveRun && next.dispatchState == PatchDispatchState.NotDispatched)
            )
    this !is PendingSpawnTerminal -> false
    next is PendingSpawnTerminal -> terminalId == null && next.terminalId != null &&
        next.copy(terminalId = null, dispatchTicket = null, startedAt = null) == this
    next is PendingSpawnTerminalAwait -> callId == next.callId && itemId == next.itemId &&
        arguments == next.arguments && terminalId == next.terminalId && startedAt == next.startedAt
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
    val results = suffix.filter { it.commit.isClientCompletedTool() || it.commit is StableAcpToolCall }.groupBy { it.commitIndex }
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
        val receipt = ordinary.getValue(group).commit.receiptDiagnostics()
        valid[group] = ReplayToolGroup(initial, receipt?.responses?.providerId, receipt?.requestedModel)
    }
    for (group in (generations + snapshots.keys + results.keys).sorted()) {
        val records = snapshots[group].orEmpty()
        val snapshot = records.singleOrNull()?.commit as? Snapshot.PendingTools
        val calls = snapshot?.items?.filterIsInstance<PendingToolCall>().orEmpty()
        val ids = calls.mapTo(linkedSetOf()) { it.callId }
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
