package io.github.stream29.kodex.provider.llm

import io.github.stream29.kodex.acp.contract.AcpContractJson
import io.github.stream29.kodex.agentstate.contract.*
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.agentstorage.contract.ext.ModelWindow
import io.github.stream29.kodex.agentturn.contract.*
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.provider.llm.acp.*
import io.github.stream29.kodex.provider.llm.responses.ResponsesEvidence
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private const val AcpClosedTranscriptMaxUtf8Bytes: Long = 32_768L

internal fun Throwable.isNonSwallowableCompactionControlFailure(): Boolean =
    this is CancellationException || this is ProviderUnavailableException || this is PositionChanged ||
        this is AgentWriteDenied || this is TurnAgentDeletedException || isProviderWriteOwnershipLost() ||
        this is MainTrackFrontierMismatchException || this is RevertClockMismatchException ||
        this is TurnInvalidException || this is TurnCancellingException ||
        this is TurnStoreException || this is TurnErrorAlreadyCommittedException

internal suspend fun KodexAgentStorage.contentHeadAt(frontier: MainTrackFrontier): Long = currentHead().let {
    if (it.revertClock != frontier.revertClock) throw RevertClockMismatchException(frontier.revertClock, it.revertClock)
    it.headIndex
}

/** Pure local handoff selector shared by non-Responses runners (Gemini, ACP) over [ResponsesEvidence]. */
internal fun selectPortableHandoff(
    ev: ResponsesEvidence, pointer: CompactionPoint.Handoff, cause: LocalCompactionCause,
    effectiveCap: Long?, softLimit: Long?, currentCost: Long?, requireShrink: Boolean,
    allowBareHandoff: Boolean, nextInvalid: HistoryPosition?, costOf: (CompactionPoint) -> Long?,
): LocalCompactionPlan {
    val bare = CompactionPoint(emptyList(), pointer, emptyList(), CompactionWindowState(v = 1))
    val overflow = cause == LocalCompactionCause.HardOverflow || (effectiveCap != null && currentCost != null && currentCost >= effectiveCap)
    val hard = overflow || currentCost == null || cause == LocalCompactionCause.Unreadable
    fun lastResort(): LocalCompactionPlan {
        if (!hard || !allowBareHandoff) return LocalCompactionPlan.Refused("Cannot compact: no replayable handoff fits.", overflow)
        val c = costOf(bare) ?: return LocalCompactionPlan.Refused("Cannot project bare handoff.", true)
        return if ((effectiveCap != null && c >= effectiveCap) || (cause == LocalCompactionCause.HardOverflow && currentCost != null && c >= currentCost))
            LocalCompactionPlan.Refused("The fixed request and history pointer exceed the target budget.", true)
        else LocalCompactionPlan.Selected(bare, c, nextInvalid)
    }
    val split = ev.split()
    val active = split.active.map { if (it is StableReasoning) it.copy(item = it.item.copy(encryptedContent = null)) else it }
    if (active.any { it is UnknownWork || it is CompactionPoint }) return lastResort()
    var prefix = ev.prefix(split); var fallback: LocalCompactionPlan.Selected? = null
    val allowFallback = !requireShrink || overflow || cause == LocalCompactionCause.Manual
    while (true) {
        val cand = CompactionPoint(prefix.retainedItems, pointer, active, CompactionWindowState(1, prefix.anchor, split.groups))
        val size = costOf(cand) ?: return fallback ?: lastResort()
        val overCap = effectiveCap != null && size >= effectiveCap
        val overSoft = cause == LocalCompactionCause.SoftAuto && softLimit != null && size >= softLimit
        val noShrink = requireShrink && currentCost != null && size >= currentCost
        if (!overCap && !noShrink) {
            val sel = LocalCompactionPlan.Selected(cand, size, nextInvalid)
            if (!overSoft) return sel
            if (allowFallback && fallback == null) fallback = sel
        }
        val drop = when {
            overCap && effectiveCap != null -> (size - effectiveCap + 1L).coerceAtLeast(1L)
            overSoft && softLimit != null -> (size - softLimit + 1L).coerceAtLeast(1L)
            noShrink && currentCost != null -> (size - currentCost + 1L).coerceAtLeast(1L)
            else -> 1L
        }
        prefix = prefix.retreat(drop) ?: return fallback ?: when {
            hard -> lastResort()
            cause == LocalCompactionCause.SoftAuto || (cause == LocalCompactionCause.Manual && !overCap) -> LocalCompactionPlan.Unchanged
            else -> LocalCompactionPlan.Refused("Cannot compact: no replayable handoff fits.", overCap)
        }
    }
}

internal fun estimateAcpPointBytes(prefixText: String, agentId: AgentId, revertClock: Long, point: CompactionPoint, includeActive: Boolean = true): Long {
    var total = saturatingByteAdd(if (prefixText.isBlank()) 0L else acpTextBytes(prefixText), 1_536L)
    for (item in point.retainedItems) total = saturatingByteAdd(total, acpRetainedBytes(item))
    total = saturatingByteAdd(total, when (val a = point.artifact) {
        is CompactionPoint.Summary -> if (a.summary.isBlank()) 0L else acpTextBytes(a.summary) + 128L
        is CompactionPoint.Handoff -> acpTextBytes(a.render(agentId, revertClock)) + 64L
        is CompactionPoint.Native, null -> 0L
    })
    if (includeActive) for (c in point.active) total = saturatingByteAdd(total, acpCommitBytes(c))
    return total
}

internal fun estimateAcpDirectBytes(prefixText: String, agentId: AgentId, revertClock: Long, window: ModelWindow, settled: List<AgentCommit.CompletedTool>): Long {
    val lastClosed = window.suffix.indexOfLast { row ->
        val commit = row.commit
        commit is Completed || (commit is AssistantMessage.Final && commit.alertKind == null)
    }
    val cp = window.checkpoint?.commit as? CompactionPoint
    var total = cp?.let { estimateAcpPointBytes(prefixText, agentId, revertClock, it, lastClosed < 0) }
        ?: saturatingByteAdd(if (prefixText.isBlank()) 0L else acpTextBytes(prefixText), 1_536L)
    if (lastClosed >= 0) {
        var closed = 0L
        if (cp != null) for (c in cp.active) closed = saturatingByteAdd(closed, acpCommitBytes(c))
        for (i in 0..lastClosed) closed = saturatingByteAdd(closed, acpCommitBytes(window.suffix[i].commit))
        if (closed > 0L) total = saturatingByteAdd(total, minOf(closed, AcpClosedTranscriptMaxUtf8Bytes) + 128L)
    }
    for (i in (lastClosed + 1) until window.suffix.size) total = saturatingByteAdd(total, acpCommitBytes(window.suffix[i].commit))
    for (tool in settled) total = saturatingByteAdd(total, acpCommitBytes(tool))
    return total
}

private fun acpRetainedBytes(item: CompactionRetainedItem): Long = when (item) {
    is ToolIntentTitle -> acpTextBytes("[Tool intent] ${item.title}")
    is StableSubagentAskEvent -> acpTextBytes("[Subagent #${item.childAgentId} asked a question.]")
    is StableUserMessage -> formatSteerAsPromptParts(listOf(item)).sumOf(::acpPartBytes)
    is StableAskUserEvent -> formatSteerAsPromptParts(listOf(item)).sumOf(::acpPartBytes)
    is StableScheduleEvent -> formatSteerAsPromptParts(listOf(item)).sumOf(::acpPartBytes)
    is StableSubagentCompletedEvent -> formatSteerAsPromptParts(listOf(item)).sumOf(::acpPartBytes)
    is IndexEvent.NoSteer.ProgressNote -> item.formatRetainedProgressNote()?.let(::acpTextBytes) ?: 0L
    is IndexEvent.NoSteer.SubagentCreated -> acpTextBytes(item.notice)
    is AssistantMessage -> acpTextBytes("Assistant commentary: ${item.content.acpPlaintext()}")
}

private fun acpCommitBytes(commit: AgentCommit): Long = when (commit) {
    is AgentCommit.Steerable -> formatSteerAsPromptParts(listOf(commit)).sumOf(::acpPartBytes) + 128L
    is AssistantMessage -> acpTextBytes("Assistant commentary: ${commit.content.acpPlaintext()}")
    is IndexEvent.NoSteer.LegacyDeveloperMessage -> acpTextBytes("Developer: ${commit.content.acpPlaintext()}")
    is IndexEvent.NoSteer.ProgressNote -> commit.formatRetainedProgressNote()?.let(::acpTextBytes) ?: 0L
    is IndexEvent.NoSteer.SubagentCreated -> acpTextBytes(commit.notice)
    is StableAcpToolCall -> acpTextBytes("Remote tool [${commit.status}]: ${commit.title}")
    is AgentCommit.CompletedTool, is UnknownWork -> 128L
    else -> 0L
}

private fun List<ContentItem>.acpPlaintext(): String = mapNotNull { when (it) { is ContentItem.InputText -> it.text; is ContentItem.OutputText -> it.text; is ContentItem.InputImage -> null } }.joinToString("\n")
private fun acpTextBytes(text: String): Long = acpPartBytes(AcpPromptPart.Text(text))
private fun acpPartBytes(part: AcpPromptPart): Long = AcpContractJson.encodeToString(JsonObject.serializer(), buildJsonObject {
    when (part) {
        is AcpPromptPart.Text -> { put("type", "text"); put("text", part.text) }
        is AcpPromptPart.Image -> { put("type", "image"); put("data", part.dataBase64); put("mimeType", part.mimeType) }
    }
}).encodeToByteArray().size.toLong() + 1L
private fun saturatingByteAdd(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
