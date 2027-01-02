package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.provider.llm.*

internal enum class HandoffCause { Soft, Rejected, Unreadable, Cipher, Manual }

internal data class HandoffRefusal(
    val message: String,
    val cause: Throwable? = null,
) {
    companion object {
        fun unprojectable(summary: String, failure: ReplayProjectionFailure?): HandoffRefusal {
            val detail = failure?.message?.takeIf(String::isNotBlank)
            val text = if (detail != null) "$summary ($detail)." else "$summary."
            return HandoffRefusal(text, failure)
        }
    }
}

/** Computes the frozen handoff pointer, covering atomic interruption settlement Δ when present. */
internal fun handoffPointer(
    through: HistoryPosition,
    interruptedPending: Boolean = false,
    settledCount: Int = 0,
): CompactionPoint.Handoff = if (interruptedPending && settledCount > 0) {
    check(through.commitIndex < Long.MAX_VALUE) { "Agent storage index is exhausted." }
    CompactionPoint.Handoff(through.commitIndex + 1L, settledCount)
} else {
    CompactionPoint.Handoff(through.commitIndex, through.partIndex)
}

internal sealed interface ResponsesHandoffPlan {
    data class Selected(
        val checkpoint: CompactionPoint,
        val tier: ResponsesProjectionTier,
        val projectedCost: Long,
        val requiresImage: Boolean,
        val nextPrivateInvalidThrough: HistoryPosition? = null,
    ) : ResponsesHandoffPlan

    /** Tier 2 revocation without rewriting the checkpoint (ID / private invalidation does not require shrinkage). */
    data class RevokeOnly(
        val tier: ResponsesProjectionTier,
        val dropPreviousResponseId: Boolean,
        val nextPrivateInvalidThrough: HistoryPosition?,
    ) : ResponsesHandoffPlan

    data class Refused(val refusal: HandoffRefusal) : ResponsesHandoffPlan
}

/** Pure single-window handoff planner on top of W1 [ResponsesEvidence] and [ResponsesWindow]. */
internal fun planResponsesHandoff(
    window: ModelWindow,
    through: HistoryPosition?,
    branch: WindowBranch,
    settings: KodexAgentSettings,
    config: LlmConfig.Responses,
    protocol: OpenAiResponsesProtocol,
    prefix: String,
    tools: List<ToolSpec>,
    cause: HandoffCause,
    limit: Long? = null,
    capacity: Long? = null,
    reservedOutputTokens: Long = 0L,
    rejectedCost: Long? = null,
    allowImages: Boolean = true,
    privateInvalidThrough: HistoryPosition? = settings.privateInvalidThrough,
    privateBindingGeneration: String? = null,
    settled: List<AgentCommit.CompletedTool> = emptyList(),
    interruptedPending: Boolean = false,
    writes: Int = 0,
    maxWrites: Int = 2,
    allowBareHandoff: Boolean = true,
    pendingEmptyAtGroup: (Long) -> Boolean = { true },
): ResponsesHandoffPlan {
    if (through == null) return ResponsesHandoffPlan.Refused(HandoffRefusal("Cannot compact empty history."))
    if (writes >= maxWrites) {
        return ResponsesHandoffPlan.Refused(HandoffRefusal("Cannot compact: local handoff write limit reached."))
    }
    val evidence = window.responsesSlots(settled, branch, pendingEmptyAtGroup)
    val pointer = handoffPointer(through, interruptedPending, settled.size)
    val replay = ResponsesWindow(
        settings, config, protocol, prefix, tools, branch.agentId, branch.revertClock.value,
        window.checkpoint?.position, privateInvalidThrough, privateBindingGeneration,
    )
    var refusal: HandoffRefusal? = null
    val selection = try {
        replay.selectDetailed(
            evidence, pointer, limit, cause, capacity, allowImages, { refusal = it },
            reservedOutputTokens, rejectedCost, allowBareHandoff,
        )
    } catch (failure: ReplayProjectionFailure) {
        if (failure.position < 0) throw failure
        return ResponsesHandoffPlan.Refused(
            HandoffRefusal.unprojectable("Cannot compact: failed to project window for target", failure),
        )
    } ?: return ResponsesHandoffPlan.Refused(refusal ?: HandoffRefusal("Compaction did not produce a usable window."))
    return ResponsesHandoffPlan.Selected(
        selection.checkpoint, selection.tier, selection.projectedCost, selection.requiresImage,
        privateInvalidThrough.takeIf { it != settings.privateInvalidThrough },
    )
}

/** Read-only storage convenience wrapper; never writes or opens turns. */
internal suspend fun KodexAgentStorage.planResponsesHandoff(
    head: TimelineHead,
    settings: KodexAgentSettings,
    config: LlmConfig.Responses,
    protocol: OpenAiResponsesProtocol,
    prefix: String,
    tools: List<ToolSpec>,
    cause: HandoffCause,
    limit: Long? = null,
    capacity: Long? = null,
    reservedOutputTokens: Long = 0L,
    rejectedCost: Long? = null,
    allowImages: Boolean = true,
    privateInvalidThrough: HistoryPosition? = settings.privateInvalidThrough,
    privateBindingGeneration: String? = null,
    settled: List<AgentCommit.CompletedTool> = emptyList(),
    interruptedPending: Boolean = false,
    writes: Int = 0,
    maxWrites: Int = 2,
    allowBareHandoff: Boolean = true,
): ResponsesHandoffPlan {
    val agent = requireNotNull(agentId) { "Handoff requires current agent identity." }
    if (head.headIndex <= 0L) return ResponsesHandoffPlan.Refused(HandoffRefusal("Cannot compact empty history."))
    val through = getLastCommitsIn(head.headIndex..head.headIndex, limit = 1, expectedRevertClock = head.revertClock)
        .lastOrNull()?.position
    val modelWindow = modelWindowAt(head, ResponsesWindowTypes)
    val pendingByFinalGroup = resolvePendingEmptyByGroup(modelWindow, head.revertClock)
    return planResponsesHandoff(
        modelWindow, through, WindowBranch(agent, head.revertClock), settings, config, protocol, prefix, tools,
        cause, limit, capacity, reservedOutputTokens, rejectedCost, allowImages, privateInvalidThrough,
        privateBindingGeneration, settled, interruptedPending, writes, maxWrites, allowBareHandoff,
    ) { groupIndex -> pendingByFinalGroup[groupIndex] == true }
}

/**
 * RL33 §6 four-tier downgrade planner for one unexposed [SamplingFailure] in W:
 * - `PreviousIdRejected` / `PrivateDataRejected` (when actually carried, at most once): Tier 2 without requiring shrinkage.
 * - `ContextLengthExceeded`: Tier 3 (smaller active-preserving window) -> Tier 4 (bare Handoff strictly below rejected cost).
 * - Any exposed, ordinary, or already-exhausted failure refuses without mutating the window.
 */
internal fun planResponsesFailureDowngrade(
    failure: SamplingFailure,
    window: ModelWindow,
    sentThrough: HistoryPosition,
    sentCost: Long,
    branch: WindowBranch,
    settings: KodexAgentSettings,
    config: LlmConfig.Responses,
    protocol: OpenAiResponsesProtocol,
    prefix: String,
    tools: List<ToolSpec>,
    capacity: Long? = null,
    reservedOutputTokens: Long = 0L,
    priorRejectedCost: Long? = null,
    allowImages: Boolean = true,
    privateBindingGeneration: String? = null,
    carriedPreviousResponseId: Boolean = false,
    carriedPrivateContent: Boolean = false,
    revokedOnce: Boolean = false,
    usedBareHandoff: Boolean = false,
    writes: Int = 0,
    maxWrites: Int = 2,
    pendingEmptyAtGroup: (Long) -> Boolean = { true },
): ResponsesHandoffPlan {
    if (failure.exposed) {
        return ResponsesHandoffPlan.Refused(HandoffRefusal("Cannot downgrade window after visible output was exposed.", failure))
    }
    return when (failure.kind) {
        SamplingFailure.Kind.PreviousIdRejected -> {
            if (!carriedPreviousResponseId || revokedOnce) {
                ResponsesHandoffPlan.Refused(HandoffRefusal("Previous response ID rejection is not eligible for retry.", failure))
            } else {
                ResponsesHandoffPlan.RevokeOnly(ResponsesProjectionTier.PrivateOrIdRevoked, dropPreviousResponseId = true, nextPrivateInvalidThrough = null)
            }
        }
        SamplingFailure.Kind.PrivateDataRejected -> {
            if (!carriedPrivateContent || revokedOnce) {
                return ResponsesHandoffPlan.Refused(HandoffRefusal("Private data rejection is not eligible for revocation.", failure))
            }
            val nextInvalid = maxHistoryPosition(settings.privateInvalidThrough, sentThrough)
            val evidence = window.responsesSlots(emptyList(), branch, pendingEmptyAtGroup)
            val replay = ResponsesWindow(
                settings, config, protocol, prefix, tools, branch.agentId, branch.revertClock.value,
                window.checkpoint?.position, nextInvalid, privateBindingGeneration,
            )
            val usableCapacity = capacity?.let { (it - reservedOutputTokens).coerceAtLeast(0L) }
            val reprojected = try {
                replay.project(evidence)
            } catch (projectionFailure: ReplayProjectionFailure) {
                if (projectionFailure.position < 0) throw projectionFailure
                null
            }
            val imageOk = reprojected != null && (allowImages || (!reprojected.containsImageInput() && !evidence.containsImageInput()))
            val fits = reprojected != null && (usableCapacity == null || reprojected.cost(protocol) < usableCapacity)
            val revokedEffective = nextInvalid != settings.privateInvalidThrough || carriedPreviousResponseId
            if (revokedEffective && imageOk && fits) {
                ResponsesHandoffPlan.RevokeOnly(ResponsesProjectionTier.PrivateOrIdRevoked, dropPreviousResponseId = true, nextPrivateInvalidThrough = nextInvalid)
            } else {
                planResponsesHandoff(
                    window, sentThrough, branch, settings, config, protocol, prefix, tools, HandoffCause.Cipher,
                    limit = null, capacity, reservedOutputTokens, rejectedCost = null, allowImages, nextInvalid,
                    privateBindingGeneration, writes = writes, maxWrites = maxWrites, allowBareHandoff = !usedBareHandoff,
                    pendingEmptyAtGroup = pendingEmptyAtGroup,
                )
            }
        }
        SamplingFailure.Kind.ContextLengthExceeded -> {
            val effectiveRejected = listOfNotNull(priorRejectedCost, sentCost.takeIf { it > 0L }).minOrNull()
            planResponsesHandoff(
                window, sentThrough, branch, settings, config, protocol, prefix, tools, HandoffCause.Rejected,
                limit = null, capacity, reservedOutputTokens, effectiveRejected, allowImages, settings.privateInvalidThrough,
                privateBindingGeneration, writes = writes, maxWrites = maxWrites, allowBareHandoff = !usedBareHandoff,
                pendingEmptyAtGroup = pendingEmptyAtGroup,
            )
        }
        SamplingFailure.Kind.Transient, SamplingFailure.Kind.Rejected ->
            ResponsesHandoffPlan.Refused(HandoffRefusal("Failure kind ${failure.kind} does not authorize window downgrade.", failure))
    }
}
