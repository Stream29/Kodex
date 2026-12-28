package io.github.stream29.kodex.provider.llm.responses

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
import io.github.stream29.kodex.provider.llm.*

internal enum class HandoffCause { Soft, Rejected, Unreadable, Cipher, Manual }

internal data class HandoffRefusal(
    val message: String,
    val cause: Throwable? = null,
) {
    companion object {
        val BlockedBySampling = HandoffRefusal(
            "Cannot compact while unconfirmed dispatches or active retries exist.",
        )

        fun unprojectable(summary: String, failure: ReplayProjectionFailure?): HandoffRefusal {
            val detail = failure?.message?.takeIf(String::isNotBlank)
            val text = if (detail != null) "$summary ($detail)." else "$summary."
            return HandoffRefusal(text, failure)
        }
    }
}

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
    allowSuffixOpaque: Boolean = false,
    privateBindingGeneration: String? = null,
    writeNewFormat: Boolean = false,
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
        val pointer = CompactionPoint.Handoff(through.commitIndex, through.partIndex)
        if (writes >= 2) {
            onRefused?.invoke(HandoffRefusal("Cannot compact: local handoff write limit reached."))
            return null
        }
        val modelWindow = storage.modelWindowAt(
            TimelineHead(revertClock, head),
            ResponsesWindowTypes + samplingEvidenceTypes,
        )
        val evidence = modelWindow.responsesSlots()
        val sampling = modelWindow.samplingEvidence()
        if (sampling.blocksCompaction) {
            onRefused?.invoke(HandoffRefusal.BlockedBySampling)
            return null
        }
        if (cause == HandoffCause.Cipher && !writeNewFormat) {
            onRefused?.invoke(
                HandoffRefusal("Cannot compact: cipher recovery requires new checkpoint format writes, which are disabled."),
            )
            return null
        }
        val effectiveInvalidThrough = if (cause == HandoffCause.Cipher) {
            maxHistoryPosition(settings.privateInvalidThrough, through)
        } else {
            settings.privateInvalidThrough
        }
        val replay = ResponsesWindow(
            settings = settings,
            config = config,
            protocol = protocol,
            prefix = prefix,
            tools = tools,
            agent = agent,
            epoch = revertClock.value,
            checkpointPosition = modelWindow.checkpoint?.position,
            privateInvalidThrough = effectiveInvalidThrough,
            writeNewFormat = writeNewFormat,
            allowSuffixOpaque = allowSuffixOpaque,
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
                blocksCompaction = false,
                onRefused = onRefused,
            )
        } catch (failure: ReplayProjectionFailure) {
            if (failure.position < 0) throw failure
            onRefused?.invoke(
                HandoffRefusal.unprojectable("Cannot compact: failed to project window for target", failure),
            )
            return null
        } ?: return null
        val next = settings.nextContextWindow().let { advanced ->
            if (cause == HandoffCause.Cipher) {
                advanced.copy(privateInvalidThrough = effectiveInvalidThrough)
            } else {
                advanced
            }
        }
        val batch = listOfNotNull(selected, next, Resume().takeIf { automatic })
        val writeRequiresImage = (modelWindow.checkpoint?.commit?.containsImageInput() == true) ||
            modelWindow.suffix.containsImageRowInput() ||
            evidence.containsImageInput() ||
            batch.containsImageCommitInput()
        requireActiveTurn()
        beforeCommit(writeRequiresImage)
        try {
            return commit(frontier, batch, replayThrough = head)
        } catch (failure: MainTrackFrontierMismatchException) {
            if (!failure.progressDrift || failure.actual != frontier || failure.expectedReplayThrough != head ||
                (failure.actualHeadIndex ?: 0) <= head
            ) throw failure
            // Progress-only drift did not write. Rebuild from the new head without filtering the chosen suffix.
        } catch (failure: Exception) {
            if (!automatic || failure.isNonSwallowableCompactionControlFailure()) throw failure
            val actual = currentFrontier()
            if (actual.revertClock != revertClock) throw RevertClockMismatchException(revertClock, actual.revertClock)
            if (actual.turnClock != frontier.turnClock) throw failure
            val index = actual.mainTrackIndex
            if (index > head) {
                val group = storage.getCommitsIn(index..index, expectedRevertClock = revertClock).map { it.commit }
                if (group.windowed(batch.size).any { it == batch }) return index
                throw MainTrackFrontierMismatchException(frontier.turnClock, frontier.mainTrackIndex, actual)
            }
            throw RecoverableTurnInterruptionException("Handoff write outcome unknown; inspect the timeline.", failure)
        }
    }
}
