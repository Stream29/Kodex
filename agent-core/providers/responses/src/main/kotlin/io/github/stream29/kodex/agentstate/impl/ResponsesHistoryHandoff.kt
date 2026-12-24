package io.github.stream29.kodex.agentstate.impl

import io.github.stream29.kodex.agentstate.contract.ProviderHost
import io.github.stream29.kodex.agentstate.contract.RecoverableTurnInterruptionException
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.boundedHistoryPrefix
import io.github.stream29.kodex.agentstorage.contract.ext.buildCompactionRetainedItems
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

private suspend fun KodexAgentStorage.lastDelivered(
    checkpoint: HistoryPosition?,
    through: HistoryPosition,
    epoch: RevertClock,
): HistoryPosition? {
    val lower = checkpoint?.commitIndex ?: 1L
    var end = through.commitIndex
    while (end >= lower) {
        val page = getLastCommitsIn(lower..end, ResponsesReceiptTypes, 32, epoch)
        if (page.isEmpty()) break
        for (row in page.asReversed()) {
            if (checkpoint != null && row.position <= checkpoint) return null
            if (row.position <= through && row.commit.responsesReceipt()?.responses?.outcome == "Success") return row.position
        }
        end = page.first().commitIndex - 1
    }
    return null
}

private fun AgentCommit.currentRecord(): Boolean = this is AgentCommit.Steerable || this is AgentCommit.CompletedTool

// An image or opaque checkpoint can exhaust the server window without adding visible text tokens.
private fun ResponsesRequestInput.unmeteredParts(): Int = input.sumOf { item ->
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

private fun candidates(
    history: List<AgentCommit>,
    pointer: CompactionPoint.Handoff,
    current: List<AgentCommit>,
    last: Int,
): Sequence<List<AgentCommit>> = sequence {
    if (history.isNotEmpty()) yield(history + pointer + current)
    yield(listOf(pointer) + current)
    val protected = current.filterIndexed { i, item -> i == last || item is AgentCommit.CompletedTool }
    if (protected.size < current.size) yield(listOf(pointer) + protected)
    // Even results preceding the newest input get a chance to reach the model first.
    if (last > 0 && current.take(last).any { it is AgentCommit.CompletedTool }) {
        yield(listOf(pointer) + current[last] + current.drop(last + 1).filterIsInstance<AgentCommit.CompletedTool>())
    }
}

internal suspend fun ProviderHost.replaceResponsesWindow(
    frontier: MainTrackFrontier,
    settings: KodexAgentSettings,
    protocol: OpenAiResponsesProtocol,
    prefix: String,
    tools: List<ToolSpec>,
    limit: Long?,
    cause: HandoffCause,
    automatic: Boolean,
    writes: Int,
): Long? {
    val epoch = frontier.revertClock
    val agent = requireNotNull(storage.agentId) { "Handoff requires current agent identity." }
    val next = settings.nextContextWindow()
    suspend fun project(window: List<AgentCommit>): ResponsesRequestInput? = try {
        projectResponsesRequestInput(settings, { window }, prefix, tools, protocol, agent, epoch.value)
    } catch (failure: ReplayProjectionFailure) {
        if (failure.position < 0) throw failure
        null
    }
    while (true) {
        requireActiveTurn()
        val head = storage.contentHeadAt(frontier)
        val through = storage.getLastCommitsIn(head..head, limit = 1, expectedRevertClock = epoch).last().position
        val pointer = CompactionPoint.Handoff(through.commitIndex, through.partIndex)
        fun unavailable(): Nothing = error(
            "No smaller replayable Handoff fits. Input or tool results may be missing. " +
                "Reduce workspace instructions or tools, or switch targets. ${pointer.render(agent, epoch.value)}",
        )
        if (writes >= 2) unavailable()
        val rows = storage.modelWindowAt(head, epoch)
        val first = rows.firstOrNull()?.takeIf { it.commit is CompactionPoint }
        val checkpoint = first?.commit as? CompactionPoint
        val success = storage.lastDelivered(first?.position, through, epoch)
        val prior = (checkpoint as? CompactionPoint.Pruned)?.items.orEmpty()
        val split = prior.indexOfFirst { it is CompactionPoint.Handoff }
        val restoring = success == null && split >= 0 &&
            prior.take(split).all { it is CompactionRetainedItem } &&
            prior.drop(split + 1).all { it.currentRecord() } &&
            (prior[split] as CompactionPoint.Handoff).retainedItems.isEmpty()
        val history = when {
            success != null -> storage.buildCompactionRetainedItems(success.commitIndex - 1, epoch)
            restoring -> prior.take(split)
            else -> checkpoint?.boundedHistoryPrefix().orEmpty()
        }
        val fresh = rows.filter { success == null || it.position > success }.map { it.commit }.filter { it.currentRecord() }
        val current = if (restoring) prior.drop(split + 1) + fresh else fresh
        val original = project(rows.map { it.commit })
        val cost = original?.cost(protocol) ?: Long.MAX_VALUE
        val frozen = restoring && fresh.none { it is AgentCommit.Steerable }
        val last = current.indexOfLast {
            it is StableUserMessage || it is StableAskUserEvent || it is IndexEvent.Steer.TurnAborted
        }
        val protectedSize = 1 + current.count { it is AgentCommit.CompletedTool } + if (last >= 0) 1 else 0
        var selected: CompactionPoint.Pruned? = null
        for (items in candidates(history, pointer, current, last)) {
            val candidate = CompactionPoint.Pruned(items)
            val input = project(listOf(candidate)) ?: continue
            val size = input.cost(protocol)
            if (limit != null && size >= limit) continue
            val unchanged = frozen && items.size == prior.size + fresh.size
            val reduced = original == null || cause == HandoffCause.Cipher || size < cost ||
                (cause == HandoffCause.Rejected && input.unmeteredParts() < original.unmeteredParts())
            if (unchanged || !reduced) {
                // A newer pointer is not progress. If the protected input plus all results
                // already fits, only rejection of that very window permits dropping earlier pairs.
                if (items.size == protectedSize && !(unchanged && cause == HandoffCause.Rejected)) break
                continue
            }
            selected = candidate
            break
        }
        if (selected == null) {
            if (cause == HandoffCause.Soft && original != null) return null
            unavailable()
        }
        val batch = listOfNotNull(selected, next, Resume().takeIf { automatic })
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
