package io.github.stream29.kodex.provider.llm.acp

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.acp.contract.*
import io.github.stream29.kodex.agentstate.contract.AgentStreamEvent
import io.github.stream29.kodex.agentstorage.cleanmodels.AskId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.*
import io.github.stream29.kodex.agentstorage.cleanmodels.unstable.PendingAcpToolCall
import io.github.stream29.kodex.agentstorage.contract.*
import io.github.stream29.kodex.openai.*
import io.github.stream29.kodex.provider.llm.ProviderStreamSink
import io.github.stream29.kodex.tool.requestuserinput.*
import kotlinx.serialization.json.*

private val AcpProjectionLogger = KotlinLogging.logger {}
private val ActiveToolStatuses = setOf("pending", "in_progress", "running")
private val NativeAskStatuses = setOf("pending", "in_progress")

private val AgyWireAlertFrame = Regex("""^\r?\n⚠\uFE0F?[ \t]+\S[^\r\n]*\r?\n$""")
private val AgyKnownAlertText = Regex(
    """^\s*⚠\uFE0F?\s*(?:individual quota (?:reached|exceeded)\b|failed to construct executor:|[^\r\n]*?\b(?:usage|quota|rate)[ -]limit\b|[^\r\n]*?\b(?:ai\s+)?credits?\s+balance\b|there was a network issue connecting to the server\b|[A-Z][A-Z0-9_]+\s*\(code\s+\d{3}\):)[^\r\n]*\s*$""",
    RegexOption.IGNORE_CASE,
)

private fun isAgyWireAlertFrame(text: CharSequence): Boolean = AgyWireAlertFrame.matches(text)
private fun isAgyAlertSegment(text: CharSequence): Boolean = isAgyWireAlertFrame(text) || AgyKnownAlertText.matches(text)

internal sealed interface AcpProjectedTurn {
    data class CompletedFinal(val commits: List<AgentCommit>, val allowInstallCursor: Boolean) : AcpProjectedTurn
    data class HandoverToNativeAsk(val commits: List<AgentCommit>, val pausedThrough: Long) : AcpProjectedTurn
    data class AnsweredAskNeedsDelivery(val askIds: Set<AskId>) : AcpProjectedTurn
    data class Failed(val message: String, val retireAttachment: Boolean) : AcpProjectedTurn
}

/** Single-consumer ACP update projector producing preview events, fenced native asks, and final commits. */
internal class AcpOutputProjector(
    private val externalSessionId: String,
    private val fence: AcpNativeAskDispatchFence,
    private val isAgy: Boolean,
    private val nativeAskPort: AcpNativeAskPort,
    private val preview: ProviderStreamSink,
    private val previousContextTokens: Long?,
    private val previousContextWindowTokens: Long?,
    private val verifyAuthority: suspend () -> Unit,
    private val latestConfigOptions: () -> List<AcpConfigOption>,
) {
    private enum class ActivePart { Message, Reasoning }
    private sealed interface PendingAlert {
        class InCurrentMessage(val message: String, val replay: StringBuilder) : PendingAlert
        data class BeforeBoundary(val message: String) : PendingAlert
    }
    private data class TrackedTool(
        val payload: JsonObject, val invalidAskReason: String? = null,
        val previewOutputIndex: Long? = null, val lastPreviewStatus: String? = null, val lastPreviewSummary: String? = null,
    )

    @Volatile private var quarantined: Boolean = false
    var hasAttemptedNativeAsk: Boolean = false; private set
    var handoverConfirmed: Boolean = false; private set
    var latestUsage: AcpContextUsage? = null; private set
    private val commits = mutableListOf<AgentCommit>()
    private val toolCalls = linkedMapOf<String, TrackedTool>()
    private val settledToolCalls = hashSetOf<String>()
    private val observedNativeAskIds = linkedSetOf<AskId>()
    private val text = StringBuilder()
    private val messagePrefix = StringBuilder()
    private var part: ActivePart? = null
    private var pendingAlert: PendingAlert? = null
    private var lastInvalidNativeAskReason: String? = null
    private var nextOutputIndex: Long = 0L
    private var activePartOutputIndex: Long? = null

    fun markQuarantined() { quarantined = true }

    suspend fun applyUpdate(update: AcpV1SessionUpdate) {
        if (update.updateType == "tool_call" || update.updateType == "tool_call_update") {
            if (!quarantined) update.updateObject.stringField("toolCallId")?.let { applyToolUpdate(update.updateType, it, update.updateObject) }
            return
        }
        val obj = update.updateObject.withoutAcpNul()
        when (update.updateType) {
            "agent_thought_chunk" -> addText(ActivePart.Reasoning, (obj["content"] as? JsonObject)?.stringField("text").orEmpty())
            "agent_message_chunk", "assistant_message" ->
                addText(ActivePart.Message, ((obj["content"] as? JsonObject)?.stringField("text") ?: obj.stringField("text")).orEmpty())
            "usage_update" -> {
                val used = (obj["used"] as? JsonPrimitive)?.longOrNull ?: return
                val size = (obj["size"] as? JsonPrimitive)?.longOrNull ?: 0L
                if (used >= 0L && size >= 0L) latestUsage = AcpContextUsage(used, size)
            }
            "plan", "config_option_update" -> Unit
        }
    }

    suspend fun finalize(
        result: AcpV1PromptResult, settings: KodexAgentSettings, baseCursor: AcpSessionCursor,
        cleanCompletion: Boolean, cooperativeCancelled: Boolean,
    ): AcpProjectedTurn {
        val stopReason = result.stopReason.withoutNul()
        var retiredToolCount = 0
        for ((callId, tracked) in toolCalls) {
            val invalidReason = tracked.invalidAskReason
            if (invalidReason != null) { commits += failedNativeAskCommit(callId, invalidReason); lastInvalidNativeAskReason = invalidReason }
            else if (tracked.payload.stringField("name")?.withoutNul() != "ask_question") {
                commits += projectStableAcpToolCall(callId, tracked.payload, "failed", "Tool call did not complete before ACP turn ended (stopReason=$stopReason).")
                retiredToolCount++
            }
            tracked.previewOutputIndex?.let { preview.emit(AgentStreamEvent.ItemEnded(it)) }
        }
        toolCalls.clear()
        if (part == ActivePart.Reasoning) flushActivePart(finalMessage = false)
        val segmentAlert = currentAlertAtBoundary()
            ?: (pendingAlert as? PendingAlert.BeforeBoundary)?.message?.takeIf { part != ActivePart.Message }
        pendingAlert = null
        val hasFinalText = part == ActivePart.Message && text.isNotBlank()
        val obligations = if (!quarantined && cleanCompletion && observedNativeAskIds.isNotEmpty()) {
            nativeAskPort.inspectObligations(expected = null, cursor = baseCursor)
        } else null
        val awaitingHandover = obligations?.unanswered?.any { it in observedNativeAskIds } == true
        val undeliveredFromCall = obligations?.undelivered?.intersect(observedNativeAskIds).orEmpty()
        return when {
            cooperativeCancelled || !cleanCompletion -> AcpProjectedTurn.Failed("ACP prompt did not finish cleanly (stopReason=$stopReason).", true)
            segmentAlert != null -> AcpProjectedTurn.Failed(segmentAlert, true)
            stopReason != "end_turn" -> AcpProjectedTurn.Failed("ACP turn stopped with '$stopReason' instead of 'end_turn'.", true)
            retiredToolCount > 0 -> AcpProjectedTurn.Failed("ACP turn ended with $retiredToolCount unfinished tool call(s).", true)
            lastInvalidNativeAskReason != null && !awaitingHandover ->
                AcpProjectedTurn.Failed("ACP native ask_question failed: $lastInvalidNativeAskReason", true)
            awaitingHandover -> {
                val plannedIndex = (obligations?.through?.commitIndex ?: baseCursor.through.commitIndex) + 1L
                flushActivePart(finalMessage = false)
                promptMetadata(result, latestUsage ?: result.usage, measureAgyResponse = false)?.let { commits += it }
                commits += settingsWithObservedOptions(settings, pausedThrough = plannedIndex)
                handoverConfirmed = true
                AcpProjectedTurn.HandoverToNativeAsk(commits.toList(), pausedThrough = plannedIndex)
            }
            !hasFinalText && undeliveredFromCall.isNotEmpty() -> AcpProjectedTurn.AnsweredAskNeedsDelivery(undeliveredFromCall)
            !hasFinalText -> AcpProjectedTurn.Failed("ACP turn ended with an empty final response.", true)
            else -> {
                flushActivePart(finalMessage = true)
                promptMetadata(result, latestUsage ?: result.usage, measureAgyResponse = isAgy)?.let { commits += it }
                settingsWithObservedOptions(settings, pausedThrough = null).takeIf { it != settings }?.let { commits += it }
                AcpProjectedTurn.CompletedFinal(commits.toList(), allowInstallCursor = obligations == null || obligations.undelivered.isEmpty())
            }
        }
    }

    private suspend fun addText(next: ActivePart, delta: String) {
        if (delta.isEmpty()) return
        val wireAlert = next == ActivePart.Message && isAgy && isAgyWireAlertFrame(delta)
        val pending = pendingAlert as? PendingAlert.InCurrentMessage
        if (next == ActivePart.Message && (pending != null || part != ActivePart.Message) && delta.isBlank()) {
            (pending?.replay ?: messagePrefix).append(delta); return
        }
        if (pending != null) {
            if (next == ActivePart.Message || part == ActivePart.Message) {
                pendingAlert = null; appendText(ActivePart.Message, pending.replay.toString())
            } else pendingAlert = PendingAlert.BeforeBoundary(pending.message)
        }
        if (wireAlert) {
            pendingAlert = PendingAlert.InCurrentMessage(delta.trim(), StringBuilder(messagePrefix).append(delta))
            messagePrefix.clear(); return
        }
        val chunk = if (next == ActivePart.Message && messagePrefix.isNotEmpty()) messagePrefix.append(delta).toString() else delta
        messagePrefix.clear(); appendText(next, chunk)
    }

    private suspend fun appendText(next: ActivePart, delta: String) {
        if (part != next) {
            flushActivePart(finalMessage = false)
            val idx = nextOutputIndex++; part = next; activePartOutputIndex = idx; text.append(delta)
            preview.emit(if (next == ActivePart.Message) AgentStreamEvent.MessageStarted(outputIndex = idx) else AgentStreamEvent.ReasoningStarted(outputIndex = idx))
        } else text.append(delta)
        val idx = activePartOutputIndex
        preview.emit(if (next == ActivePart.Message) AgentStreamEvent.TextDelta(delta = delta, outputIndex = idx) else AgentStreamEvent.ReasoningDelta(delta = delta, outputIndex = idx))
    }

    private fun isAlertMessage(): Boolean = isAgy && part == ActivePart.Message && isAgyAlertSegment(text)

    private suspend fun currentAlertAtBoundary(): String? {
        if (!isAlertMessage()) return (pendingAlert as? PendingAlert.InCurrentMessage)?.message
        val alert = text.toString().trim()
        part = null; text.clear(); activePartOutputIndex?.let { preview.emit(AgentStreamEvent.ItemEnded(it)) }; activePartOutputIndex = null
        return alert
    }

    private suspend fun flushActivePart(finalMessage: Boolean) {
        messagePrefix.clear()
        if (!finalMessage) currentAlertAtBoundary()?.let { pendingAlert = PendingAlert.BeforeBoundary(it) }
        val emitted = when (part) {
            ActivePart.Reasoning -> text.toString().takeIf(String::isNotBlank)?.let {
                StableReasoning(ResponseItem.Reasoning(summary = listOf(ReasoningItemReasoningSummary.SummaryText(text = it))))
            }
            ActivePart.Message -> text.toString().takeIf(String::isNotBlank)?.let {
                val content = listOf(ContentItem.OutputText(text = it))
                if (finalMessage) AssistantMessage.Final(content, phase = MessagePhase.FinalAnswer) else AssistantMessage.Commentary(content)
            }
            null -> null
        }
        val hadPart = part != null
        part = null; text.clear(); activePartOutputIndex = null
        if (emitted != null) commits += emitted
        if (hadPart) preview.emit(AgentStreamEvent.PartEnded)
    }

    private suspend fun applyToolUpdate(updateType: String, callId: String, deltaObj: JsonObject) {
        if (quarantined || callId in settledToolCalls) return
        val existing = toolCalls[callId]
        if (existing == null && deltaObj.keys.all { it == "toolCallId" }) return
        val merged = JsonObject(existing?.payload.orEmpty() + deltaObj)
        val status = merged.stringField("status")?.withoutNul() ?: "pending"
        val isNativeAsk = merged.stringField("name")?.withoutNul() == "ask_question"
        val parsed = if (isNativeAsk) {
            when (val delta = deltaObj.parseNativeAsk()) {
                NativeAskParseResult.Incomplete -> if (existing == null) delta else existing.invalidAskReason?.let(NativeAskParseResult::Invalid) ?: merged.parseNativeAsk()
                else -> delta
            }
        } else null
        val ordinary = updateType == "tool_call_update" && existing != null && existing.invalidAskReason == null &&
            existing.payload.stringField("name")?.withoutNul() != "ask_question" && !isNativeAsk
        if (part == ActivePart.Reasoning || !ordinary || pendingAlert is PendingAlert.InCurrentMessage || isAlertMessage()) flushActivePart(false)
        if (quarantined) return
        if (parsed != null) { handleNativeAskUpdate(callId, merged, existing, status, parsed); return }
        val cleanCallId = callId.withoutNul(); val clean = merged.withoutAcpNul()
        val title = resolveToolTitle(cleanCallId, clean); val kind = clean.stringField("kind")
        val summary = clean.stringField("summary") ?: clean.stringField("inputSummary")
        when (status) {
            in ActiveToolStatuses -> {
                val outIdx = existing?.previewOutputIndex ?: (nextOutputIndex++).also {
                    preview.emit(AgentStreamEvent.ToolCallStarted(cleanCallId, title, kind, summary, status, outputIndex = it))
                }
                if (existing?.previewOutputIndex != null && (status != existing.lastPreviewStatus || summary != existing.lastPreviewSummary)) {
                    preview.emit(AgentStreamEvent.ToolStatusChanged(status = status, summary = summary))
                }
                toolCalls[callId] = TrackedTool(merged, previewOutputIndex = outIdx, lastPreviewStatus = status, lastPreviewSummary = summary)
            }
            "completed", "failed" -> { closeToolEntry(callId, existing); commits += projectStableAcpToolCall(callId, merged, status, null) }
            else -> toolCalls[callId] = (existing ?: TrackedTool(merged)).copy(payload = merged)
        }
    }

    private suspend fun handleNativeAskUpdate(
        callId: String, merged: JsonObject, existing: TrackedTool?, status: String, parsed: NativeAskParseResult,
    ) {
        when (parsed) {
            is NativeAskParseResult.Invalid -> if (status == "completed" || status == "failed") {
                closeToolEntry(callId, existing); commits += failedNativeAskCommit(callId, parsed.reason)
                lastInvalidNativeAskReason = parsed.reason
            } else toolCalls[callId] = (existing ?: TrackedTool(merged)).copy(payload = merged, invalidAskReason = parsed.reason)
            NativeAskParseResult.Incomplete -> if (status in NativeAskStatuses) {
                toolCalls[callId] = (existing ?: TrackedTool(merged)).copy(payload = merged)
            }
            is NativeAskParseResult.Valid -> when (status) {
                in NativeAskStatuses -> {
                    if (quarantined) return
                    verifyAuthority()
                    if (quarantined) return
                    hasAttemptedNativeAsk = true
                    val creation = try {
                        nativeAskPort.createNativeAsk(parsed.args, AskUserSource.AcpNative(externalSessionId, callId), fence)
                    } catch (mismatch: AcpNativeAskFenceMismatchException) {
                        AcpProjectionLogger.warn(mismatch) { "Dropping late ACP native ask after fence invalidation: session=$externalSessionId, callId=$callId" }
                        toolCalls.remove(callId); return
                    }
                    if (quarantined) return
                    if (creation.entry.isPending) observedNativeAskIds += creation.entry.askId
                    lastInvalidNativeAskReason = null; closeToolEntry(callId, existing)
                }
                "completed" -> closeToolEntry(callId, existing)
            }
        }
    }

    private suspend fun closeToolEntry(callId: String, existing: TrackedTool?) {
        existing?.previewOutputIndex?.let { preview.emit(AgentStreamEvent.ItemEnded(it)) }
        toolCalls.remove(callId); settledToolCalls += callId
    }

    private fun settingsWithObservedOptions(settings: KodexAgentSettings, pausedThrough: Long?): KodexAgentSettings {
        val acpRunner = settings.runner as AgentRunnerSettings.Acp
        val observed = latestConfigOptions().takeIf { it.isNotEmpty() } ?: acpRunner.lastKnownConfigOptions
        return settings.copy(runner = acpRunner.copy(lastKnownConfigOptions = observed), pausedThrough = pausedThrough ?: settings.pausedThrough)
    }

    private fun promptMetadata(result: AcpV1PromptResult, usage: AcpContextUsage?, measureAgyResponse: Boolean): LlmRequestMeta? {
        val output = result.outputTokens; val elapsed = result.elapsedNanoseconds
        if (measureAgyResponse && result.stopReason == "end_turn" && output != null && output >= 0L && elapsed != null && elapsed > 0L) {
            val context = usage?.used ?: previousContextTokens
            if (context != null) return LlmRequestMeta.Response(
                totalTokens = context, elapsedNanoseconds = elapsed, outputTokens = output,
                contextWindowTokens = usage?.normalizedContextWindowTokens() ?: previousContextWindowTokens,
                timingScope = LlmRequestMeta.ResponseTimingScope.PromptTurn,
            )
        }
        return usage?.let { LlmRequestMeta.Usage(it.used, it.normalizedContextWindowTokens()) }
    }
}

private fun resolveToolTitle(cleanCallId: String, clean: JsonObject): String =
    clean.stringField("title")?.takeIf { it.isNotBlank() && it != cleanCallId }
        ?: clean.stringField("name")?.takeIf(String::isNotBlank) ?: clean.stringField("kind")?.takeIf(String::isNotBlank) ?: "tool"

private fun projectStableAcpToolCall(callId: String, merged: JsonObject, status: String, fallbackSummary: String?): StableAcpToolCall {
    val cleanCallId = callId.withoutNul(); val clean = merged.withoutAcpNul()
    val base = clean.stringField("summary") ?: clean.stringField("inputSummary")
    val summary = when { fallbackSummary == null -> base; base.isNullOrBlank() -> fallbackSummary; else -> "$base ($fallbackSummary)" }
    return StableAcpToolCall(
        cleanCallId, resolveToolTitle(cleanCallId, clean), clean.stringField("kind"), status, summary,
        clean["rawInput"]?.takeUnless { it == JsonNull } ?: clean["args"],
        (clean["rawOutput"]?.takeUnless { it == JsonNull } ?: clean["result"])?.takeUnless { it is JsonObject && it.isEmpty() },
        (clean["content"] as? JsonArray)?.toList(), (clean["locations"] as? JsonArray)?.toList(),
    )
}

private fun failedNativeAskCommit(callId: String, reason: String): StableAcpToolCall =
    PendingAcpToolCall(callId.withoutNul(), "ask_question").toFailedStableToolCall(reason)

private sealed interface NativeAskParseResult {
    data object Incomplete : NativeAskParseResult
    data class Valid(val args: RequestUserInputArgs) : NativeAskParseResult
    data class Invalid(val reason: String) : NativeAskParseResult
}

private fun JsonObject.boolField(name: String): Boolean = (get(name) as? JsonPrimitive)?.booleanOrNull == true

private fun JsonObject.parseNativeAsk(): NativeAskParseResult {
    var firstInvalid: NativeAskParseResult.Invalid? = null
    for (key in listOf("args", "rawInput")) {
        val questions = (get(key) as? JsonObject)?.get("questions")?.takeUnless { it == JsonNull } ?: continue
        when (val result = parseNativeQuestions(questions)) {
            is NativeAskParseResult.Valid -> return result
            is NativeAskParseResult.Invalid -> if (firstInvalid == null) firstInvalid = result
            NativeAskParseResult.Incomplete -> continue
        }
    }
    return firstInvalid ?: NativeAskParseResult.Incomplete
}

private fun parseNativeQuestions(questions: JsonElement): NativeAskParseResult {
    if (questions !is JsonArray) return NativeAskParseResult.Invalid("questions must be an array.")
    val normalized = questions.mapIndexed { index, item ->
        val path = "questions[$index]"
        val obj = item as? JsonObject ?: return NativeAskParseResult.Invalid("$path must be an object.")
        val question = obj.stringField("question") ?: return NativeAskParseResult.Invalid("$path.question must be a string.")
        val options = when (val choices = obj["options"]) {
            null, JsonNull -> null
            is JsonArray -> choices.mapIndexed { optIdx, choice ->
                val optPath = "$path.options[$optIdx]"
                when {
                    choice is JsonPrimitive && choice.isString -> RequestUserInputQuestionOption(choice.content, "")
                    choice is JsonObject -> RequestUserInputQuestionOption(
                        choice.stringField("label") ?: return NativeAskParseResult.Invalid("$optPath.label must be a string."),
                        if (choice["description"] == null || choice["description"] == JsonNull) ""
                        else choice.stringField("description") ?: return NativeAskParseResult.Invalid("$optPath.description must be a string."),
                    )
                    else -> return NativeAskParseResult.Invalid("$optPath must be a string or an option object.")
                }
            }.takeIf { it.isNotEmpty() }
            else -> return NativeAskParseResult.Invalid("$path.options must be an array or null.")
        }
        RequestUserInputQuestion(
            id = obj.stringField("id")?.takeIf(String::isNotBlank) ?: "question-${index + 1}",
            header = obj.stringField("header").orEmpty(),
            question = question,
            isSecret = obj.boolField("isSecret") || obj.boolField("is_secret"),
            isMultiSelect = obj.boolField("isMultiSelect") || obj.boolField("is_multi_select"),
            options = options,
        )
    }
    return try { RequestUserInputArgs(normalized).also(::requireValidRequestUserInputArgs).let(NativeAskParseResult::Valid) }
    catch (failure: InvalidAskUserException) { NativeAskParseResult.Invalid(failure.message ?: "Invalid AskUser payload.") }
}
