package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.RevertClock
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.provider.llm.deepseek.*

internal fun maxHistoryPosition(first: HistoryPosition?, second: HistoryPosition?): HistoryPosition? = when {
    first == null -> second
    second == null -> first
    first >= second -> first
    else -> second
}

internal fun ResponsesEvidence.containsImageInput(): Boolean = history.containsImageRetainedInput() || work.containsImageSlotInput()
internal fun CompactionPoint.containsWindowImageInput(): Boolean = retainedItems.containsImageRetainedInput() || active.containsImageCommitInput()

internal fun AgentCommit.containsCommitPrivateContent(): Boolean = when (this) {
    is CompactionPoint -> artifact is CompactionPoint.Native || active.any { it.containsCommitPrivateContent() }
    is StableReasoning -> !item.encryptedContent.isNullOrEmpty()
    else -> false
}

/** Ordered RL33 §6 projection ladder for a single W turn (max 4 distinct projections). */
internal enum class ResponsesProjectionTier { Original, PrivateOrIdRevoked, CompactedActive, BareHandoff }

internal data class ResponsesWindowSelection(val checkpoint: CompactionPoint, val tier: ResponsesProjectionTier, val projectedCost: Long, val requiresImage: Boolean)

/** Pure RemoteV2 closed-prefix cut; structured progress notes stay out of the remote input. */
internal data class RemoteCompactionPlan(
    val prefix: CompactionPrefix,
    val split: CompactionSplit,
    val remoteEvidence: ResponsesEvidence,
    val remoteInput: List<ResponseItem.HistoryItem>,
    val activeItems: List<AgentCommit>,
    val privateBinding: CompactionPrivateBinding,
    val originalCost: Long,
)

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

internal fun responsesToolRanges(slots: List<ReplaySlot>, deepSeekTarget: LlmConfig.DeepSeek? = null): List<IntRange> =
    WorkSegments(slots, deepSeekTarget).tools

private fun sanitizeReasoning(item: StableReasoning): StableReasoning = item.copy(item = item.item.copy(encryptedContent = null))
private fun hasNonEmptyEncryptedContent(item: StableReasoning): Boolean = !item.item.encryptedContent.isNullOrEmpty()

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
    private val branch: WindowBranch? = agent?.let { WindowBranch(it, RevertClock(epoch)) }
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
        return CompactionPrivateBinding(protocol.name, config.providerId, config.model.value, settings.cwd, generation, agent, epoch)
    }

    private fun authorizationTarget(invalidThrough: HistoryPosition?): PrivateAuthorizationTarget =
        PrivateAuthorizationTarget(
            protocol.name, config.providerId, config.model.value, settings.cwd, privateBindingGeneration,
            agent, epoch, protocol.policy.nativeCompaction, invalidThrough,
        )

    internal fun pointPrivateTrusted(windowState: CompactionWindowState?, invalidThrough: HistoryPosition? = privateInvalidThrough): Boolean =
        isPrivateContentReusable(authorizationTarget(invalidThrough), windowState?.privateBinding, checkpointPosition)

    internal fun slotPrivateTrusted(slot: ReplaySlot, windowState: CompactionWindowState?, invalidThrough: HistoryPosition? = privateInvalidThrough): Boolean {
        val origin = slot.origin ?: return pointPrivateTrusted(windowState, invalidThrough)
        return isPrivateContentReusable(authorizationTarget(invalidThrough), slot.privateBinding, origin)
    }

    internal fun hasMaskedPrivateContent(evidence: ResponsesEvidence, invalidThrough: HistoryPosition? = privateInvalidThrough): Boolean =
        (evidence.artifact is CompactionPoint.Native && !pointPrivateTrusted(evidence.windowState, invalidThrough)) ||
            evidence.work.any { it.item is StableReasoning && hasNonEmptyEncryptedContent(it.item) && !slotPrivateTrusted(it, evidence.windowState, invalidThrough) }

    internal fun hasTrustedPrivateContent(evidence: ResponsesEvidence, invalidThrough: HistoryPosition? = privateInvalidThrough): Boolean =
        (evidence.artifact is CompactionPoint.Native && evidence.artifact.encryptedContent.isNotBlank() && pointPrivateTrusted(evidence.windowState, invalidThrough)) ||
            evidence.work.any { it.item is StableReasoning && !it.item.item.encryptedContent.isNullOrBlank() && slotPrivateTrusted(it, evidence.windowState, invalidThrough) }

    internal fun sanitizeSlot(slot: ReplaySlot, windowState: CompactionWindowState?, invalidThrough: HistoryPosition? = privateInvalidThrough): ReplaySlot {
        val item = slot.item
        if (item !is StableReasoning || !hasNonEmptyEncryptedContent(item)) return slot
        val encrypted = item.item.encryptedContent
        return if (encrypted.isNullOrBlank() || !slotPrivateTrusted(slot, windowState, invalidThrough)) slot.copy(item = sanitizeReasoning(item)) else slot
    }

    private fun portableArtifact(artifact: CompactionPoint.Artifact?): CompactionPoint.Artifact? = when (artifact) {
        null -> null
        is CompactionPoint.Native -> checkpointPosition?.let { CompactionPoint.Handoff(it.commitIndex, it.partIndex) }
            ?: CompactionPoint.Summary(
                "Your context window has been compacted. The preceding messages are selected excerpts from your conversation history.\n\n" +
                    "Earlier private checkpoint content cannot be replayed on this target.",
            )
        is CompactionPoint.Summary, is CompactionPoint.Handoff -> artifact
    }

    private fun projectArtifact(artifact: CompactionPoint.Artifact): List<ResponseItem.HistoryItem> {
        val state = CompactionWindowState(v = 1)
        if (deepSeekTarget != null) {
            val dsArtifact = when (artifact) {
                is CompactionPoint.Native -> throw ReplayProjectionFailure(0, "DeepSeek cannot read a native checkpoint.")
                is CompactionPoint.Summary -> artifact
                is CompactionPoint.Handoff -> {
                    val id = agent ?: throw ReplayProjectionFailure(-1, "Handoff projection requires current agentId and revertClock.")
                    CompactionPoint.Summary(artifact.render(id, epoch))
                }
            }
            return CompactionPoint(emptyList(), dsArtifact, emptyList(), state).toResponseHistoryItems()
        }
        if (artifact is CompactionPoint.Handoff && agent == null) {
            throw ReplayProjectionFailure(-1, "Handoff projection requires current agentId and revertClock.")
        }
        val shell = CompactionPoint(emptyList(), artifact, emptyList(), state)
        return if (agent == null) shell.toResponseHistoryItems() else shell.toResponseHistoryItems(agent, epoch)
    }

    private fun projectOpenAiWork(commits: List<AgentCommit>): List<ResponseItem.HistoryItem> = buildList {
        for (commit in commits) {
            if (commit.commitType !in (CommitType.IndexCommitTypes + CommitType.WorkCommitTypes) || commit is Resume) continue
            when (commit) {
                is StableReasoning -> if (!commit.item.encryptedContent.isNullOrBlank()) add(commit.item)
                else -> addAll(if (agent == null) commit.toResponseHistoryItems() else commit.toResponseHistoryItems(agent, epoch))
            }
        }
    }

    private fun projectHistoryItem(item: CompactionRetainedItem): List<ResponseItem.HistoryItem> =
        if (deepSeekTarget == null) {
            item.toCompactionRetainedResponseHistoryItems()
        } else {
            when (item) {
                is ToolIntentTitle, is StableSubagentAskEvent, is StableSubagentCompletedEvent,
                -> item.toCompactionRetainedResponseHistoryItems()
                is StableUserMessage, is StableAskUserEvent, is StableScheduleEvent, is IndexEvent.NoSteer.ProgressNote,
                is IndexEvent.NoSteer.SubagentCreated, is AssistantMessage.Commentary, is AssistantMessage.Final,
                -> projectDeepSeekHistory(listOf(item), config.model, retainedProgress = true)
            }
        }

    fun project(evidence: ResponsesEvidence): ResponsesRequestInput = project(evidence, privateInvalidThrough)

    /** Tier 2 pure re-projection after monotonically advancing [privateInvalidThrough]. */
    fun projectRevokingPrivate(evidence: ResponsesEvidence, invalidThrough: HistoryPosition?): ResponsesRequestInput =
        project(evidence, maxHistoryPosition(privateInvalidThrough, invalidThrough))

    /** A new point follows the frozen frontier. Re-expand its outer state, not old suffix credentials. */
    fun projectCandidate(point: CompactionPoint, through: HistoryPosition): ResponsesRequestInput {
        val next = through.commitIndex + 1L
        val candidate = ModelWindow(IndexedAgentCommit(next, point), emptyList()).responsesSlots(branch = branch)
        return ResponsesWindow(
            settings, config, protocol, prefix, tools, agent, epoch,
            HistoryPosition(next, 0), privateInvalidThrough, privateBindingGeneration,
        ).project(candidate)
    }

    /** Builds closed-only RemoteV2 input (stripping structured progress) while keeping active work local. */
    fun prepareRemoteV2(
        evidence: ResponsesEvidence, capacity: Long? = null, reservedOutputTokens: Long = 0L, rejectedCost: Long? = null,
    ): RemoteCompactionPlan? {
        if (!protocol.policy.nativeCompaction || !protocol.policy.supports(runner, tools)) return null
        if (evidence.work.any { it.item is UnknownWork }) return null
        val remotePrivateBinding = currentPrivateBinding() ?: return null
        val split = runCatching { evidence.split(responsesToolRanges(evidence.work, null)) }.getOrNull() ?: return null
        val rawActiveSlots = evidence.work.subList(split.closed.size, evidence.work.size)
        val hasClosedContent = split.closed.isNotEmpty() || evidence.history.isNotEmpty() ||
            evidence.artifact is CompactionPoint.Native || evidence.artifact is CompactionPoint.Summary
        if (!hasClosedContent || rawActiveSlots.any { it.item is UnknownWork || it.item is CompactionPoint }) return null
        val rawPrefix = evidence.prefix(split)
        val remoteEvidence = ResponsesEvidence(
            history = evidence.history.filterNot { it is IndexEvent.NoSteer.ProgressNote },
            artifact = evidence.artifact,
            work = evidence.work.subList(0, split.closed.size).filterNot { it.item is IndexEvent.NoSteer.ProgressNote },
            groups = emptyList(),
            windowState = evidence.windowState,
        )
        val remoteInput = readable(remoteEvidence, privateInvalidThrough)?.input?.takeIf { it.isNotEmpty() } ?: return null
        val originalCost = readable(evidence, privateInvalidThrough)?.cost(protocol) ?: return null
        val ceiling = listOfNotNull(capacity?.let { (it - reservedOutputTokens).coerceAtLeast(0L) }, rejectedCost).minOrNull()
        if (ceiling != null && originalCost > ceiling) return null
        val activeItems = rawActiveSlots.map { sanitizeSlot(it, evidence.windowState, privateInvalidThrough).item }
        return RemoteCompactionPlan(rawPrefix, split, remoteEvidence, remoteInput, activeItems, remotePrivateBinding, originalCost)
    }

    /** Wraps one RemoteV2 [CompactionPoint.Native] artifact into the single flat [CompactionPoint] and proves shrinkage. */
    fun wrapRemoteV2Artifact(
        plan: RemoteCompactionPlan, artifact: CompactionPoint.Native, through: HistoryPosition,
        capacity: Long? = null, reservedOutputTokens: Long = 0L, rejectedCost: Long? = null,
        trailingProgress: List<IndexEvent.NoSteer.ProgressNote> = emptyList(),
    ): CompactionPoint {
        val point = CompactionPoint(
            plan.prefix.retainedItems, artifact, plan.activeItems + trailingProgress,
            CompactionWindowState(v = 1, anchor = plan.prefix.anchor, groups = plan.split.groups, privateBinding = plan.privateBinding),
        )
        val cost = projectCandidate(point, through).cost(protocol)
        val ceiling = listOfNotNull(capacity?.let { (it - reservedOutputTokens).coerceAtLeast(0L) }, rejectedCost).minOrNull()
        if ((ceiling != null && cost >= ceiling) || cost >= plan.originalCost) {
            throw ReplayProjectionFailure(0, "Remote checkpoint does not reduce the full replay cost.")
        }
        return point
    }

    private fun project(evidence: ResponsesEvidence, invalidThrough: HistoryPosition?): ResponsesRequestInput {
        if (!protocol.policy.supports(runner, tools)) throw ReplayProjectionFailure(-1, "Unsupported options or tools.")
        val effectiveArtifact = when (val artifact = evidence.artifact) {
            null -> null
            is CompactionPoint.Native ->
                if (pointPrivateTrusted(evidence.windowState, invalidThrough) && artifact.encryptedContent.isNotBlank()) artifact
                else portableArtifact(artifact)
            is CompactionPoint.Summary, is CompactionPoint.Handoff -> artifact
        }
        val sanitizedWork = evidence.work.mapIndexed { index, slot ->
            when (slot.item) {
                is UnknownWork -> throw ReplayProjectionFailure(index, "Incompatible Responses history.")
                is CompactionPoint -> throw ReplayProjectionFailure(index, "Unexpected checkpoint inside active work.")
                else -> sanitizeSlot(slot, evidence.windowState, invalidThrough)
            }
        }
        val historyItems = evidence.history.flatMap(::projectHistoryItem)
        val artifactItems = effectiveArtifact?.let(::projectArtifact).orEmpty()
        val input = if (deepSeekTarget != null) {
            val segments = WorkSegments(sanitizedWork, deepSeekTarget)
            val workItems = projectDeepSeekHistory(sanitizedWork.map { it.item }, config.model, segments.boundaries, retainedProgress = true)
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
            segments.invalidToolRanges.firstOrNull()?.let { throw ReplayProjectionFailure(it.first, "Incompatible active DeepSeek tool group.") }
            historyItems + artifactItems + workItems
        } else {
            historyItems + artifactItems + projectOpenAiWork(sanitizedWork.map { it.item })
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
        evidence: ResponsesEvidence, pointer: CompactionPoint.Handoff, limit: Long?, cause: HandoffCause,
        capacity: Long?, allowImages: Boolean = true, onRefused: ((HandoffRefusal) -> Unit)? = null,
        reservedOutputTokens: Long = 0L, rejectedCost: Long? = null, allowBareHandoff: Boolean = true,
    ): CompactionPoint? = selectDetailed(evidence, pointer, limit, cause, capacity, allowImages, onRefused, reservedOutputTokens, rejectedCost, allowBareHandoff)?.checkpoint

    fun selectDetailed(
        evidence: ResponsesEvidence, pointer: CompactionPoint.Handoff, limit: Long?, cause: HandoffCause,
        capacity: Long?, allowImages: Boolean = true, onRefused: ((HandoffRefusal) -> Unit)? = null,
        reservedOutputTokens: Long = 0L, rejectedCost: Long? = null, allowBareHandoff: Boolean = true,
    ): ResponsesWindowSelection? {
        require(reservedOutputTokens >= 0L) { "reservedOutputTokens must be non-negative: $reservedOutputTokens" }
        if (!protocol.policy.supports(runner, tools)) throw ReplayProjectionFailure(-1, "Unsupported options or tools.")
        val pointerPosition = HistoryPosition(pointer.throughCommitIndex, pointer.throughPartIndex)
        if (cause == HandoffCause.Cipher && !hasMaskedPrivateContent(evidence, privateInvalidThrough)) {
            onRefused?.invoke(HandoffRefusal("Cannot compact: no masked private content requires cipher recovery."))
            return null
        }

        val usableCapacity = capacity?.let { (it - reservedOutputTokens).coerceAtLeast(0L) }
        val effectiveCapacity = listOfNotNull(usableCapacity, rejectedCost).minOrNull()
        val currentInput = readable(evidence, privateInvalidThrough)
        val currentRequiresImage = currentInput?.containsImageInput() == true || evidence.containsImageInput()
        val currentImageViolation = !allowImages && currentRequiresImage
        val currentCost = currentInput?.cost(protocol)
        val currentOverflow = effectiveCapacity != null && currentCost != null && currentCost >= effectiveCapacity
        val needsRepair = currentInput == null || currentImageViolation || cause == HandoffCause.Cipher
        val hardFailure = currentOverflow || currentInput == null || currentImageViolation
        val bare = CompactionPoint(emptyList(), pointer, emptyList(), CompactionWindowState(v = 1))
        // Never cut a pending generation in half. Only a proved hard failure can
        // substitute the read-back pointer for the entire unrepresentable group.
        fun lastResort(): ResponsesWindowSelection? {
            if (!hardFailure || !allowBareHandoff) return null
            val cost = projectCandidate(bare, pointerPosition).cost(protocol)
            if ((effectiveCapacity != null && cost >= effectiveCapacity) ||
                (cause == HandoffCause.Rejected && currentCost != null && cost >= currentCost)) {
                onRefused?.invoke(HandoffRefusal("The fixed request and history pointer exceed the target budget."))
                return null
            }
            return ResponsesWindowSelection(bare, ResponsesProjectionTier.BareHandoff, cost, requiresImage = false)
        }

        if (!needsRepair && !currentOverflow && cause == HandoffCause.Soft && limit == null) {
            onRefused?.invoke(HandoffRefusal("Cannot compact: soft compaction is not needed without a token limit."))
            return null
        }

        val workSegments = WorkSegments(evidence.work, deepSeekTarget)
        val split = evidence.split(workSegments.tools)
        val cut = split.closed.size
        val activeSlots = evidence.work.subList(cut, evidence.work.size).map { sanitizeSlot(it, evidence.windowState, privateInvalidThrough) }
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
            try {
                projectHistoryItem(item)
            } catch (failure: ReplayProjectionFailure) {
                if (failure.position < 0) throw failure
                unsupported += index
            }
        }
        if (unsupported.isNotEmpty()) prefix = prefix.excluding(unsupported)

        val hasTrustedActivePrivate = activeItems.any { it.containsCommitPrivateContent() }
        val activeTier = if (cause == HandoffCause.Cipher) ResponsesProjectionTier.PrivateOrIdRevoked
            else ResponsesProjectionTier.CompactedActive
        fun buildCandidate(current: CompactionPrefix): CompactionPoint = CompactionPoint(
            current.retainedItems, pointer, activeItems,
            CompactionWindowState(1, current.anchor, split.groups, if (hasTrustedActivePrivate) currentPrivateBinding() else null),
        )

        val allowFallback = needsRepair || currentOverflow || cause == HandoffCause.Rejected || cause == HandoffCause.Manual
        var fallback: ResponsesWindowSelection? = null
        while (true) {
            val candidatePoint = buildCandidate(prefix)
            val input = try {
                projectCandidate(candidatePoint, pointerPosition)
            } catch (failure: ReplayProjectionFailure) {
                if (failure.position < 0) throw failure
                // Retained history was checked individually. The active segment failed.
                return fallback ?: lastResort()
            }
            val inputRequiresImage = input.containsImageInput() || candidatePoint.containsWindowImageInput()
            if (!allowImages && inputRequiresImage) return fallback ?: lastResort()
            val size = input.cost(protocol)
            val overCapacity = effectiveCapacity != null && size >= effectiveCapacity
            val overSoft = cause == HandoffCause.Soft && limit != null && size >= limit
            val noShrink = !needsRepair && currentCost != null && size >= currentCost
            if (!overCapacity && !noShrink) {
                val selection = ResponsesWindowSelection(candidatePoint, activeTier, size, inputRequiresImage)
                if (!overSoft) return selection
                if (allowFallback && fallback == null) fallback = selection
            }
            val tokensToDrop = when {
                overCapacity && effectiveCapacity != null -> (size - effectiveCapacity + 1L).coerceAtLeast(1L)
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
