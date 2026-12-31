package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.agentstate.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ToolSpec
import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.provider.llm.acp.AcpBranchIdentity
import io.github.stream29.kodex.provider.llm.acp.resolvePendingEmptyByGroup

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

internal suspend fun ModelRequest.replaceResponsesWindow(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    config: LlmConfig.Responses,
    protocol: OpenAiResponsesProtocol,
    prefix: String,
    tools: List<ToolSpec>,
    limit: Long?,
    cause: HandoffCause,
    automatic: Boolean,
    writes: Int,
    capacity: Long?,
    beforeCommit: suspend (Boolean) -> Unit = {},
    allowImages: Boolean = true,
    privateBindingGeneration: String? = null,
    onRefused: ((HandoffRefusal) -> Unit)? = null,
): Long? {
    val revertClock = frontier.revertClock
    val agent = requireNotNull(storage.agentId) { "Handoff requires current agent identity." }
    while (true) {
        requireActiveTurn()
        val head = storage.contentHeadAt(frontier)
        if (head <= 0L) {
            onRefused?.invoke(HandoffRefusal("Cannot compact empty history."))
            return null
        }
        val through = storage.getLastCommitsIn(head..head, limit = 1, expectedRevertClock = revertClock).last().position
        // Manual interruption commits [empty pending snapshot, results..., point]
        // atomically. A hard pointer must also cover those results, not just h.
        val pointer = if (interruptedPending && settledPendingCommits.isNotEmpty()) {
            CompactionPoint.Handoff(head + 1L, settledPendingCommits.size)
        } else {
            CompactionPoint.Handoff(through.commitIndex, through.partIndex)
        }
        if (writes >= 2) {
            onRefused?.invoke(HandoffRefusal("Cannot compact: local handoff write limit reached."))
            return null
        }
        val modelWindow = storage.modelWindowAt(
            TimelineHead(revertClock, head),
            ResponsesWindowTypes,
        )
        val pendingByFinalGroup = storage.resolvePendingEmptyByGroup(modelWindow, revertClock)
        val evidence = modelWindow.responsesSlots(
            settled = settledPendingCommits,
            branch = AcpBranchIdentity(agent, revertClock),
            pendingEmptyAtGroup = { groupIndex -> pendingByFinalGroup[groupIndex] == true },
        )
        val replay = ResponsesWindow(
            settings = settings,
            config = config,
            protocol = protocol,
            prefix = prefix,
            tools = tools,
            agent = agent,
            epoch = revertClock.value,
            checkpointPosition = modelWindow.checkpoint?.position,
            privateBindingGeneration = privateBindingGeneration,
        )
        val selected = try {
            replay.select(
                evidence = evidence,
                pointer = pointer,
                limit = limit,
                cause = cause,
                capacity = capacity,
                allowImages = allowImages,
                onRefused = onRefused,
            )
        } catch (failure: ReplayProjectionFailure) {
            if (failure.position < 0) throw failure
            onRefused?.invoke(
                HandoffRefusal.unprojectable("Cannot compact: failed to project window for target", failure),
            )
            return null
        } ?: return null
        // Revocation was confirmed separately at the sent frontier. A refreeze
        // may append progress but must not widen that authorization boundary.
        val batch = listOf(selected, settings.nextContextWindow())
        val writeRequiresImage = selected.containsImageInput()
        requireActiveTurn()
        beforeCommit(writeRequiresImage)
        try {
            return commit(frontier, batch, replayThrough = head)
        } catch (failure: MainTrackFrontierMismatchException) {
            if (!failure.progressDrift || failure.stopped || failure.actual != frontier || failure.expectedReplayThrough != head ||
                (failure.actualHeadIndex ?: 0) <= head
            ) throw failure
            // Progress-only drift did not write. Rebuild from the new head without filtering the chosen suffix.
        } catch (failure: Exception) {
            // The manual owner reconciles its rewritten batch and command receipt.
            if (!automatic || failure.isNonSwallowableCompactionControlFailure()) throw failure
            val actual = currentFrontier()
            if (actual.revertClock != revertClock) throw RevertClockMismatchException(revertClock, actual.revertClock)
            if (actual.turnClock != frontier.turnClock) throw failure
            val index = actual.mainTrackIndex
            if (index > head) {
                val group = storage.getCommitsIn(index..index, expectedRevertClock = revertClock).map { it.commit }
                if (index == head + 1L && group == batch) return index
                throw MainTrackFrontierMismatchException(frontier.turnClock, frontier.mainTrackIndex, actual)
            }
            throw RecoverableTurnInterruptionException("Handoff write outcome unknown; inspect the timeline.", failure)
        }
    }
}
