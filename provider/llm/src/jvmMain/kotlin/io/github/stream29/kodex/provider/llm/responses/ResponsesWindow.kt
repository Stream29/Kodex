package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstate.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstorage.contract.MainTrackFrontier
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.provider.llm.deepseek.*
import kotlinx.coroutines.CancellationException

internal suspend fun ModelRequest.commitRemoteResponsesWindow(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    headIndex: Long,
    sentInput: () -> List<ResponseItem>,
    compact: suspend () -> CompactionPoint.Native,
    recoverCipher: suspend (HistoryPosition, Exception) -> Long?,
    beforeCommit: suspend (Boolean) -> Unit = {},
    blocksCompaction: Boolean = false,
    through: HistoryPosition? = null,
    onRefused: ((HandoffRefusal) -> Unit)? = null,
    wrapCheckpoint: ((CompactionPoint.Native) -> CompactionPoint)? = null,
    rebuild: (suspend (Long, CompactionPoint.Native) -> List<AgentCommit>?)? = null,
): Long? {
    requireActiveTurn()
    if (blocksCompaction) {
        onRefused?.invoke(HandoffRefusal.BlockedBySampling)
        return null
    }
    val frozenThrough = through ?: if (headIndex > 0L) {
        storage.getLastCommitsIn(headIndex..headIndex, limit = 1, expectedRevertClock = frontier.revertClock)
            .lastOrNull()?.position
    } else {
        null
    }
    val nativeCheckpoint = try {
        compact()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        if (!failure.isInvalidEncryptedContentFailure() || !sentInput().containsPrivateInput()) throw failure
        val invalidThrough = frozenThrough ?: throw failure
        return try {
            recoverCipher(invalidThrough, failure)
        } catch (error: Exception) {
            if (error !== failure) error.addSuppressed(failure)
            throw error
        }
    }
    val initialCheckpoint = wrapCheckpoint?.invoke(nativeCheckpoint) ?: nativeCheckpoint
    val windowRequiresImage = sentInput().containsImageResponseInput()
    return storage.commitRetainedView(
        commits = listOfNotNull(
            initialCheckpoint,
            settings.nextContextWindow(),
        ),
        through = headIndex,
        revertClock = frontier.revertClock,
        rebuild = rebuild?.let { cb -> { newHead -> cb(newHead, nativeCheckpoint) } },
    ) { batch, head ->
        requireActiveTurn()
        beforeCommit(windowRequiresImage || batch.containsImageCommitInput())
        try {
            commit(frontier, batch, replayThrough = head)
        } catch (failure: Exception) {
            if (checkpointCommitEntered || failure.isNonSwallowableCompactionControlFailure()) throw failure
            val index = head + 1L
            val matches = try {
                currentFrontier() == frontier.copy(mainTrackIndex = index) &&
                    storage.getCommitsIn(index..index, expectedRevertClock = frontier.revertClock).map { it.commit } == batch
            } catch (readFailure: Exception) {
                if (readFailure.isNonSwallowableCompactionControlFailure()) throw readFailure
                failure.addSuppressed(readFailure)
                false
            }
            if (!matches) throw RecoverableTurnInterruptionException("Remote checkpoint write is unconfirmed.", failure)
            index
        }
    }
}

internal fun maxHistoryPosition(first: HistoryPosition?, second: HistoryPosition?): HistoryPosition? = when {
    first == null -> second
    second == null -> first
    first >= second -> first
    else -> second
}

internal fun ResponsesEvidence.containsImageInput(): Boolean =
    history.containsImageRetainedInput() || work.containsImageSlotInput()

private class WorkSegments(slots: List<ReplaySlot>, deepSeekTarget: LlmConfig.DeepSeek?) {
    val boundaries = mutableSetOf<Int>()
    val tools = mutableListOf<IntRange>()
    val invalidToolRanges = mutableListOf<IntRange>()

    init {
        val user = slots.indexOfLast { it.inbound }
        var start = -1
        var owner: Long? = null
        val pairs = mutableListOf<Int>()

        fun validateDeepSeekRange(range: IntRange, requireAfterUser: Boolean): Boolean {
            val target = deepSeekTarget ?: return false
            if (requireAfterUser && range.last <= user) return false
            val generation = owner ?: return true
            val group = slots[pairs.first()].group ?: return true
            if (group.callIds.size != pairs.size) return true
            // Settlement verified payloads; a retained group must still carry every original ID.
            val ids = pairs.mapTo(mutableSetOf()) { i ->
                val slot = slots[i]
                if (slot.generation != generation || slot.group != group) return true
                (slot.item as AgentCommit.CompletedTool).callId ?: return true
            }
            if (ids != group.callIds) return true
            val hasProof = ids.any { it.isDeepSeekEmptyThinkingCallId() } || range.any {
                slots[it].generation == generation && (slots[it].item as? StableReasoning)?.plaintext() != null
            }
            val native = group.providerId == target.providerId && group.requestedModel == target.model.value
            return !native && !hasProof
        }

        fun finish() {
            if (pairs.isNotEmpty()) {
                val range = start..pairs.last()
                tools += range
                if (validateDeepSeekRange(range, requireAfterUser = true)) invalidToolRanges += range
            }
            pairs.clear()
            owner = null
            start = -1
        }

        for ((i, slot) in slots.withIndex()) {
            when (slot.item) {
                is IndexEvent.NoSteer.ProgressNote, is IndexEvent.NoSteer.SubagentCreated -> continue
                is StableAcpToolCall -> finish()
                is StableReasoning, is AssistantMessage, is AgentCommit.CompletedTool -> {
                    if (pairs.isNotEmpty() && slot.item !is AgentCommit.CompletedTool ||
                        owner != null && slot.generation != null && owner != slot.generation
                    ) {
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

internal fun responsesToolRanges(
    slots: List<ReplaySlot>,
    deepSeekTarget: LlmConfig.DeepSeek? = null,
): List<IntRange> = WorkSegments(slots, deepSeekTarget).tools

private fun sanitizeReasoning(item: StableReasoning): StableReasoning =
    item.copy(item = item.item.copy(encryptedContent = null))

private fun hasNonEmptyEncryptedContent(item: StableReasoning): Boolean =
    !item.item.encryptedContent.isNullOrEmpty()

internal class ResponsesWindow(
    private val settings: KodexAgentSettings,
    private val config: LlmConfig.Responses,
    private val protocol: OpenAiResponsesProtocol,
    private val prefix: String,
    private val tools: List<ToolSpec>,
    private val agent: AgentId?,
    private val epoch: Long,
    private val checkpointPosition: HistoryPosition? = null,
    private val privateInvalidThrough: HistoryPosition? = settings.privateInvalidThrough,
    private val privateBindingGeneration: String? = null,
) {
    private val runner = settings.runner as AgentRunnerSettings.Responses
    private val deepSeekTarget: LlmConfig.DeepSeek? = when {
        protocol.policy === DeepSeekResponses -> config as? LlmConfig.DeepSeek
            ?: throw ReplayProjectionFailure(-1, "DeepSeek protocol requires LlmConfig.DeepSeek.")
        config is LlmConfig.DeepSeek ->
            throw ReplayProjectionFailure(-1, "LlmConfig.DeepSeek requires DeepSeekResponses protocol.")
        else -> null
    }

    internal fun currentPrivateBinding(): CompactionPrivateBinding? {
        if (!protocol.policy.nativeCompaction || agent == null) return null
        val generation = privateBindingGeneration?.takeIf(String::isNotBlank) ?: return null
        return CompactionPrivateBinding(
            protocol = protocol.name,
            providerId = config.providerId,
            model = config.model.value,
            cwd = settings.cwd,
            generation = generation,
            agentId = agent,
            revertClock = epoch,
        )
    }

    private fun authorizationTarget(invalidThrough: HistoryPosition?): PrivateAuthorizationTarget =
        PrivateAuthorizationTarget(
            protocol = protocol.name,
            providerId = config.providerId,
            model = config.model.value,
            cwd = settings.cwd,
            generation = privateBindingGeneration,
            agentId = agent,
            revertClock = epoch,
            protocolAllowsNative = protocol.policy.nativeCompaction,
            invalidThrough = invalidThrough,
        )

    private fun pointPrivateTrusted(
        windowState: CompactionWindowState?,
        invalidThrough: HistoryPosition?,
    ): Boolean = isPrivateContentReusable(
        target = authorizationTarget(invalidThrough),
        provenance = windowState?.privateBinding,
        originPosition = checkpointPosition,
    )

    private fun slotPrivateTrusted(
        slot: ReplaySlot,
        windowState: CompactionWindowState?,
        invalidThrough: HistoryPosition?,
    ): Boolean {
        val origin = slot.origin ?: return pointPrivateTrusted(windowState, invalidThrough)
        return isPrivateContentReusable(authorizationTarget(invalidThrough), slot.privateBinding, origin)
    }

    private fun hasMaskedPrivateContent(
        evidence: ResponsesEvidence,
        invalidThrough: HistoryPosition?,
    ): Boolean {
        if (evidence.artifact is CompactionPoint.Native && !pointPrivateTrusted(evidence.windowState, invalidThrough)) {
            return true
        }
        return evidence.work.any { slot ->
            slot.item is StableReasoning &&
                hasNonEmptyEncryptedContent(slot.item) &&
                !slotPrivateTrusted(slot, evidence.windowState, invalidThrough)
        }
    }

    internal fun sanitizeSlot(
        slot: ReplaySlot,
        windowState: CompactionWindowState?,
        invalidThrough: HistoryPosition?,
    ): ReplaySlot {
        val item = slot.item
        if (item !is StableReasoning || !hasNonEmptyEncryptedContent(item)) return slot
        val encrypted = item.item.encryptedContent
        if (encrypted.isNullOrBlank() || !slotPrivateTrusted(slot, windowState, invalidThrough)) {
            return slot.copy(item = sanitizeReasoning(item))
        }
        return slot
    }

    private fun portableArtifact(artifact: CompactionPoint?): CompactionPoint? = when (artifact) {
        null -> null
        is CompactionPoint.Native -> {
            val pos = checkpointPosition
            if (pos != null) {
                CompactionPoint.Handoff(pos.commitIndex, pos.partIndex)
            } else {
                CompactionPoint.Summary(
                    "Your context window has been compacted. The preceding messages are selected excerpts from your conversation history.\n\n" +
                        "Earlier private checkpoint content cannot be replayed on this target.",
                )
            }
        }
        is CompactionPoint.Summary -> artifact.copy(retainedItems = emptyList(), windowState = null)
        is CompactionPoint.Handoff -> artifact.copy(retainedItems = emptyList(), windowState = null)
        is CompactionPoint.Pruned, is CompactionPoint.Repaired ->
            throw ReplayProjectionFailure(0, "Unexpected composite checkpoint artifact.")
    }

    private fun projectHistoryItem(item: CompactionRetainedItem): List<ResponseItem.HistoryItem> =
        if (deepSeekTarget == null) {
            item.toCompactionRetainedResponseHistoryItems()
        } else {
            when (item) {
                is ToolIntentTitle,
                is StableSubagentAskEvent,
                is StableSubagentCompletedEvent,
                -> item.toCompactionRetainedResponseHistoryItems()
                is StableUserMessage,
                is StableAskUserEvent,
                is StableScheduleEvent,
                is IndexEvent.NoSteer.ProgressNote,
                is IndexEvent.NoSteer.SubagentCreated,
                is AssistantMessage.Commentary,
                is AssistantMessage.Final,
                -> projectDeepSeekHistory(
                    listOf(item),
                    config.model,
                    retainedProgress = true,
                )
            }
        }

    fun project(evidence: ResponsesEvidence): ResponsesRequestInput =
        project(evidence, privateInvalidThrough)

    /** A new point follows the frozen frontier. Re-expand its outer state, not old suffix credentials. */
    fun projectCandidate(point: CompactionPoint, through: HistoryPosition): ResponsesRequestInput {
        val next = through.commitIndex + 1L
        val candidate = ModelWindow(IndexedAgentCommit(next, point), emptyList()).responsesSlots()
        return ResponsesWindow(
            settings, config, protocol, prefix, tools, agent, epoch,
            HistoryPosition(next, 0), privateInvalidThrough, privateBindingGeneration,
        ).project(candidate)
    }

    private fun project(
        evidence: ResponsesEvidence,
        invalidThrough: HistoryPosition?,
    ): ResponsesRequestInput {
        if (!protocol.policy.supports(runner, tools)) {
            throw ReplayProjectionFailure(-1, "Unsupported options or tools.")
        }
        if (evidence.ambiguous) {
            throw ReplayProjectionFailure(0, "Ambiguous legacy checkpoint boundaries.")
        }
        val effectiveArtifact = when (val artifact = evidence.artifact) {
            null -> null
            is CompactionPoint.Native -> {
                if (pointPrivateTrusted(evidence.windowState, invalidThrough) && artifact.encryptedContent.isNotBlank()) {
                    artifact.copy(retainedItems = emptyList(), windowState = null)
                } else {
                    portableArtifact(artifact)
                }
            }
            is CompactionPoint.Summary -> artifact.copy(retainedItems = emptyList(), windowState = null)
            is CompactionPoint.Handoff -> artifact.copy(retainedItems = emptyList(), windowState = null)
            is CompactionPoint.Pruned, is CompactionPoint.Repaired ->
                throw ReplayProjectionFailure(0, "Unexpected composite checkpoint artifact.")
        }
        val sanitizedWork = evidence.work.mapIndexed { index, slot ->
            when (slot.item) {
                is UnknownWork -> throw ReplayProjectionFailure(index, "Incompatible Responses history.")
                is CompactionPoint -> throw ReplayProjectionFailure(index, "Unexpected checkpoint inside active work.")
                else -> sanitizeSlot(slot, evidence.windowState, invalidThrough)
            }
        }
        val historyItems = evidence.history.flatMap(::projectHistoryItem)
        val input = if (deepSeekTarget != null) {
            val artifactItems = effectiveArtifact?.let {
                projectDeepSeekHistory(listOf(it).renderHandoffs(agent, epoch), config.model, retainedProgress = true)
            }.orEmpty()
            val segments = WorkSegments(sanitizedWork, deepSeekTarget)
            val workItems = projectDeepSeekHistory(
                sanitizedWork.map { it.item }.renderHandoffs(agent, epoch),
                config.model,
                segments.boundaries,
                retainedProgress = true,
            )
            for ((index, item) in workItems.withIndex()) {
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
            segments.invalidToolRanges.firstOrNull()?.let {
                throw ReplayProjectionFailure(it.first, "Incompatible active DeepSeek tool group.")
            }
            historyItems + artifactItems + workItems
        } else {
            val modelProjection = ModelHistoryProjection(agent, epoch)
            val artifactItems = effectiveArtifact?.let { modelProjection.project(listOf(it)) }.orEmpty()
            val workItems = modelProjection.project(sanitizedWork.map { it.item })
            historyItems + artifactItems + workItems
        }
        return ResponsesRequestInput(responsesRequestInstructions(settings, prefix), input, tools)
    }

    private fun readable(evidence: ResponsesEvidence, invalidThrough: HistoryPosition?): ResponsesRequestInput? = try {
        project(evidence, invalidThrough)
    } catch (failure: ReplayProjectionFailure) {
        if (failure.position < 0) throw failure
        null
    }

    fun select(
        evidence: ResponsesEvidence,
        pointer: CompactionPoint.Handoff,
        limit: Long?,
        cause: HandoffCause,
        capacity: Long?,
        allowImages: Boolean = true,
        blocksCompaction: Boolean = false,
        onRefused: ((HandoffRefusal) -> Unit)? = null,
    ): CompactionPoint? {
        if (!protocol.policy.supports(runner, tools)) {
            throw ReplayProjectionFailure(-1, "Unsupported options or tools.")
        }
        if (blocksCompaction) {
            onRefused?.invoke(HandoffRefusal.BlockedBySampling)
            return null
        }
        val pointerPosition = HistoryPosition(pointer.throughCommitIndex, pointer.throughPartIndex)
        if (cause == HandoffCause.Cipher && !hasMaskedPrivateContent(evidence, privateInvalidThrough)) {
            onRefused?.invoke(HandoffRefusal("Cannot compact: no masked private content requires cipher recovery."))
            return null
        }

        val currentInput = readable(evidence, privateInvalidThrough)
        val currentRequiresImage = currentInput?.containsImageInput() == true || evidence.containsImageInput()
        val currentImageViolation = !allowImages && currentRequiresImage
        val currentCost = currentInput?.cost(protocol)
        val currentOverflow = capacity != null && currentCost != null &&
            (currentCost > capacity || cause == HandoffCause.Rejected && currentCost == capacity)
        val needsRepair = currentInput == null || currentImageViolation || cause == HandoffCause.Cipher
        val hardFailure = currentOverflow || currentInput == null || currentImageViolation
        val bare = pointer.copy(retainedItems = emptyList(), windowState = null)
        // Never cut a pending generation in half. Only a proved hard failure can
        // substitute the read-back pointer for the entire unrepresentable group.
        fun lastResort(): CompactionPoint.Handoff? {
            if (!hardFailure) return null
            val cost = projectCandidate(bare, pointerPosition).cost(protocol)
            if ((capacity != null && cost >= capacity) ||
                (cause == HandoffCause.Rejected && currentCost != null && cost >= currentCost)) {
                onRefused?.invoke(HandoffRefusal("The fixed request and history pointer exceed the target budget."))
                return null
            }
            return bare
        }
        if (evidence.ambiguous) return lastResort()

        if (!needsRepair && !currentOverflow && cause == HandoffCause.Soft && limit == null) {
            onRefused?.invoke(HandoffRefusal("Cannot compact: soft compaction is not needed without a token limit."))
            return null
        }

        val workSegments = WorkSegments(evidence.work, deepSeekTarget)
        val split = evidence.split(workSegments.tools)
        val cut = split.closed.size
        val activeSlots = evidence.work.subList(cut, evidence.work.size).map {
            sanitizeSlot(it, evidence.windowState, privateInvalidThrough)
        }
        val activeItems = activeSlots.map { it.item }
        if (activeItems.any { it is UnknownWork || it is CompactionPoint }) return lastResort()
        if (!allowImages && activeItems.containsImageCommitInput()) return lastResort()

        var prefix = evidence.prefix(split)
        val unsupported = mutableSetOf<Int>()
        for ((index, item) in prefix.retainedItems.withIndex()) {
            if (!allowImages && item.containsImageRetainedInput()) {
                unsupported += index
                continue
            }
            val projectable = try {
                projectHistoryItem(item)
                true
            } catch (failure: ReplayProjectionFailure) {
                if (failure.position < 0) throw failure
                false
            }
            if (!projectable) unsupported += index
        }
        if (unsupported.isNotEmpty()) {
            prefix = prefix.excluding(unsupported)
        }

        val hasTrustedActivePrivate = activeItems.any { it.containsPrivateContent() }
        fun buildCandidate(current: CompactionPrefix): CompactionPoint {
            val state = CompactionWindowState(
                v = 1,
                anchor = current.anchor,
                groups = split.groups,
                privateBinding = if (hasTrustedActivePrivate) currentPrivateBinding() else null,
                acp = null,
            )
            val inner = bare.copy(retainedItems = current.retainedItems)
            return if (activeItems.isEmpty()) {
                inner.copy(windowState = state)
            } else {
                CompactionPoint.Pruned(listOf(inner) + activeItems, windowState = state)
            }
        }

        val allowFallback = needsRepair || currentOverflow || cause == HandoffCause.Rejected || cause == HandoffCause.Manual
        var fallback: CompactionPoint? = null
        while (true) {
            val candidatePoint = buildCandidate(prefix)
            val input = try {
                projectCandidate(candidatePoint, pointerPosition)
            } catch (failure: ReplayProjectionFailure) {
                if (failure.position < 0) throw failure
                // Retained history was checked individually. The active segment failed.
                return fallback ?: lastResort()
            }
            if (!allowImages && input.containsImageInput()) return fallback ?: lastResort()
            val size = input.cost(protocol)
            val overCapacity = capacity != null && size >= capacity
            val overSoft = cause == HandoffCause.Soft && limit != null && size >= limit
            val noShrink = !needsRepair && currentCost != null && size >= currentCost
            if (!overCapacity && !noShrink) {
                if (!overSoft) return candidatePoint
                if (allowFallback && fallback == null) fallback = candidatePoint
            }
            val tokensToDrop = when {
                overCapacity && capacity != null -> (size - capacity).coerceAtLeast(1L)
                overSoft && limit != null -> (size - limit + 1L).coerceAtLeast(1L)
                noShrink && currentCost != null -> (size - currentCost + 1L).coerceAtLeast(1L)
                else -> 1L
            }
            val next = prefix.retreat(tokensToDrop)
            if (next == null) {
                if (fallback == null && overCapacity && hardFailure) return lastResort()
                if (fallback == null) {
                    val refusal = when {
                        overCapacity -> HandoffRefusal("Cannot compact: no replayable handoff fits within the target context capacity.")
                        noShrink -> HandoffRefusal("Cannot compact: no smaller replayable handoff fits the current window.")
                        overSoft -> HandoffRefusal("Cannot compact: no replayable handoff fits below the soft compaction limit.")
                        else -> null
                    }
                    if (refusal != null) onRefused?.invoke(refusal)
                }
                return fallback
            }
            prefix = next
        }
    }
}
