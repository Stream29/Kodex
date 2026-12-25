package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.provider.llm.*
import io.github.stream29.kodex.agentstate.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.modelWindowAt
import io.github.stream29.kodex.openai.AgentMessageInputContent
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputBody
import io.github.stream29.kodex.openai.FunctionCallOutputContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputPayload
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ToolSpec

internal enum class HandoffCause { Soft, Rejected, Unreadable, Cipher, Manual }

// An image or opaque checkpoint can exhaust the server window without adding visible text tokens.
internal fun ResponsesRequestInput.unmeteredParts(): Int = input.sumOf { item ->
    when (item) {
        is ResponseItem.Message -> item.content.count { it is ContentItem.InputImage }
        is ResponseItem.ImageGenerationCall -> if (item.result.isEmpty()) 0 else 1
        is ResponseItem.AgentMessage -> item.content.count { it is AgentMessageInputContent.EncryptedContent }
        is ResponseItem.Compaction -> 1
        is ResponseItem.Reasoning -> if (item.encryptedContent.isNullOrBlank()) 0 else 1
        is ResponseItem.FunctionCallOutput -> item.output.unmeteredParts()
        is ResponseItem.CustomToolCallOutput -> item.output.unmeteredParts()
        else -> 0
    }
}

private fun FunctionCallOutputPayload.unmeteredParts(): Int =
    (body as? FunctionCallOutputBody.ContentItems)?.items?.count { it !is FunctionCallOutputContentItem.InputText } ?: 0

internal suspend fun ModelRequest.replaceResponsesWindow(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    protocol: OpenAiResponsesProtocol,
    prefix: String,
    tools: List<ToolSpec>,
    limit: Long?,
    cause: HandoffCause,
    automatic: Boolean,
    writes: Int,
    capacity: Long?,
    beforeCommit: suspend (Boolean) -> Unit = {},
): Long? {
    val epoch = frontier.revertClock
    val agent = requireNotNull(storage.agentId) { "Handoff requires current agent identity." }
    val next = settings.nextContextWindow()
    val replay = ResponsesWindow(settings, protocol, prefix, tools, agent, epoch.value)
    while (true) {
        requireActiveTurn()
        val head = storage.contentHeadAt(frontier)
        val through = storage.getLastCommitsIn(head..head, limit = 1, expectedRevertClock = epoch).last().position
        val pointer = CompactionPoint.Handoff(through.commitIndex, through.partIndex)
        fun unavailable(failure: ReplayProjectionFailure? = null): Nothing = throw IllegalStateException(
            "No smaller replayable Handoff fits. Input or tool results may be missing. " +
                "Reduce workspace instructions or tools, or switch targets. ${pointer.render(agent, epoch.value)}",
            failure,
        )
        if (writes >= 2) unavailable()
        val rows = storage.modelWindowAt(head, epoch)
        val slots = storage.responsesSlots(rows, epoch, through, emptyList(), !protocol.policy.nativeCompaction, true)
        val selected = try {
            replay.select(slots, pointer, limit, cause, capacity)
        } catch (failure: ReplayProjectionFailure) {
            if (failure.position < 0) throw failure
            unavailable(failure)
        }
        if (selected == null) {
            if (cause == HandoffCause.Soft && (capacity == null || replay.project(slots).cost(protocol) <= capacity)) return null
            unavailable()
        }
        val batch = listOfNotNull(selected, next, Resume().takeIf { automatic })
        val writeRequiresImage = rows.containsImageRowInput() ||
            slots.containsImageSlotInput() ||
            batch.containsImageCommitInput()
        requireActiveTurn()
        beforeCommit(writeRequiresImage)
        try {
            return commit(frontier, batch, replayThrough = head)
        } catch (failure: MainTrackFrontierMismatchException) {
            if (!failure.progressDrift || failure.actual != frontier || failure.expectedReplayThrough != head ||
                (failure.actualHeadIndex ?: 0) <= head) throw failure
            // Progress-only drift did not write. Rebuild from the new head without filtering the chosen suffix.
        } catch (failure: Exception) {
            if (!automatic || failure.isNonSwallowableCompactionControlFailure()) throw failure
            val actual = currentFrontier()
            if (actual.revertClock != epoch) throw RevertClockMismatchException(epoch, actual.revertClock)
            if (actual.turnClock != frontier.turnClock) throw failure
            val index = actual.mainTrackIndex
            if (index > head) {
                val group = storage.getCommitsIn(index..index, expectedRevertClock = epoch).map { it.commit }
                if (group.windowed(batch.size).any { it == batch }) return index
                throw MainTrackFrontierMismatchException(frontier.turnClock, frontier.mainTrackIndex, actual)
            }
            throw RecoverableTurnInterruptionException("Handoff write outcome unknown; inspect the timeline.", failure)
        }
    }
}
