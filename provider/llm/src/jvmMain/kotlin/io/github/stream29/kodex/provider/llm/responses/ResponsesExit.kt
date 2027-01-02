package io.github.stream29.kodex.provider.llm.responses

import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.ResponsesAttemptDiagnostics
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.client.OpenAiAttemptStage
import io.github.stream29.kodex.openai.client.OpenAiCallOutcome
import io.github.stream29.kodex.openai.client.ResponsesRequestTrace
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesDispatch
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesRequestMode
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesTransport
import io.github.stream29.kodex.openai.client.contract.OpenAiResponsesWireSelection
import io.github.stream29.kodex.openai.client.observationProviderBucket

internal enum class ExitTerminal { Error, Failed, Completed, None, Unknown }

/** No frame, dispatch, provider strings or input survive the sample. */
internal class ResponsesExitFacts(
    val terminal: ExitTerminal,
    val transport: OpenAiResponsesTransport?,
    val mode: OpenAiResponsesRequestMode?,
    val selected: OpenAiResponsesRequestMode?,
    val deltaSize: Int?,
)

private val OpenAiFailureDiagnostic?.isHttp400: Boolean
    get() = this?.termination == OpenAiFailureTermination.HttpError && httpStatus == 400

internal fun responsesExitFacts(
    evidence: ResponsesAttemptEvidence,
    diagnostic: OpenAiFailureDiagnostic?,
    httpError: Boolean,
    session: Boolean,
    dispatch: OpenAiResponsesDispatch?,
    selection: OpenAiResponsesWireSelection?,
    inputSize: Int,
): ResponsesExitFacts {
    val terminal = if (evidence.conflict) ExitTerminal.Unknown else when (evidence.terminal?.event) {
        is ResponsesStreamEvent.Error -> ExitTerminal.Error
        is ResponsesStreamEvent.Failed -> ExitTerminal.Failed
        is ResponsesStreamEvent.Completed -> ExitTerminal.Completed
        null -> ExitTerminal.None
        else -> ExitTerminal.Unknown
    }
    val transport = if (session) dispatch?.transport else OpenAiResponsesTransport.HttpSse
    val mode = if (session) dispatch?.requestMode else OpenAiResponsesRequestMode.Full
    val full = mode == OpenAiResponsesRequestMode.Full && dispatch?.usedPreviousResponseId != true
    val selected = when {
        !diagnostic.isHttp400 || evidence.conflict -> null
        transport == OpenAiResponsesTransport.HttpSse && full &&
            (httpError || terminal == ExitTerminal.Error) -> OpenAiResponsesRequestMode.Full
        transport != OpenAiResponsesTransport.WebSocketV2 || terminal != ExitTerminal.Error -> null
        full && selection === OpenAiResponsesWireSelection.Full -> OpenAiResponsesRequestMode.Full
        mode == OpenAiResponsesRequestMode.Incremental && dispatch?.usedPreviousResponseId == true &&
            selection is OpenAiResponsesWireSelection.Incremental && selection.deltaInput.size in 1..inputSize ->
            OpenAiResponsesRequestMode.Incremental
        else -> null
    }
    val delta = if (selected == OpenAiResponsesRequestMode.Incremental) {
        (selection as OpenAiResponsesWireSelection.Incremental).deltaInput.size
    } else null
    return ResponsesExitFacts(terminal, transport, mode, selected, delta)
}

private fun status(value: Int?): String = when (value) {
    null -> "-"
    101 -> "101"
    in 200..299 -> "2xx"
    400 -> "400"
    408 -> "408"
    429 -> "429"
    in 400..499 -> "4xx"
    502 -> "502"
    in 500..599 -> "5xx"
    else -> "other"
}

private fun errorTag(value: String?): String = when (value) {
    null -> "-"
    "invalid_request_error" -> "invalid"
    "context_length_exceeded" -> "context"
    "internal_error" -> "internal"
    else -> "other"
}

private fun incompleteTag(value: String?): String = when (value) {
    null -> "-"
    "max_output_tokens" -> "output"
    "content_filter" -> "filter"
    "context_length_exceeded" -> "context"
    else -> "other"
}

private fun ResponsesAttemptDiagnostics.physical(): String {
    val wire = OpenAiResponsesTransport.entries.firstOrNull { it.wireName == transport }?.wireName ?: "?"
    val phase = if (stage == "Prepare") "Prepare" else OpenAiAttemptStage.entries.firstOrNull { it.name == stage }?.name ?: "?"
    val result = when (outcome) {
        "Failure" -> "Failure"
        "Fallback" -> "Fallback"
        else -> OpenAiCallOutcome.entries.firstOrNull { it.name == outcome }?.name ?: "?"
    }
    val mode = OpenAiResponsesRequestMode.entries.firstOrNull { it.wireName == requestMode }?.wireName ?: "?"
    return "$wire/$phase/$result/$mode/${status(httpStatus)}@${startNs / 1_000_000}+${durationNs / 1_000_000}ms"
}

private fun singleAttemptPhysical(trace: ResponsesRequestTrace, facts: ResponsesExitFacts?): String {
    val attempts = trace.snapshot()
    if (attempts.size != 1) return "?"
    val attempt = attempts.single()
    if (facts?.transport != null && attempt.transport != facts.transport.wireName) return "?"
    if (facts?.mode != null && attempt.requestMode != null && attempt.requestMode != facts.mode.wireName) return "?"
    return attempt.physical()
}

/** Bounded closed-vocabulary diagnostic for one failed Responses attempt (safe reasons and metering only). */
internal fun formatResponsesExitSummary(
    binding: ResponsesBinding,
    cost: Long,
    trace: ResponsesRequestTrace,
    failure: ResponsesAttemptFailure,
    slots: ResponsesEvidence,
    request: ResponsesRequestInput,
): String? {
    val d = failure.diagnostic ?: return null
    if (d.termination != OpenAiFailureTermination.ResponseFailed &&
        !(d.termination == OpenAiFailureTermination.HttpError && (d.httpStatus == 400 || d.httpStatus == 502))
    ) return null
    val facts = failure.exitFacts
    val bucket = runCatching { binding.target.observationProviderBucket() }.getOrNull() ?: "?"
    val wire = runCatching { singleAttemptPhysical(trace, facts) }.getOrDefault("?")
    val counts = if (d.isHttp400) {
        runCatching { responsesToolCounts(slots.work, request.input, facts) }.getOrDefault(";tools=?")
    } else ""
    val head = "[responses-exit:v2;protocol=${binding.protocol.name},provider=$bucket" +
        ",capacity=${binding.effectiveWindow ?: "?"},cost=$cost" +
        ",rejected=${failure.rejected},retry=${failure.retryable},visible=${failure.emittedVisibleOutput}" +
        ",frame=${facts?.terminal?.name ?: "?"}" +
        ",diag=${status(d.httpStatus)}/${d.termination.name}/${d.reason?.name ?: "-"}" +
        ",code=${errorTag(d.errorCode)},type=${errorTag(d.errorType)},inc=${incompleteTag(d.incompleteReason)}" +
        ",wire=$wire"
    val full = "$head$counts;end]"
    if (full.length <= 4096) return full
    val withoutCounts = "$head;tools=truncated;end]"
    return withoutCounts.takeIf { it.length <= 4096 }
}

internal fun ResponsesAttemptFailure.attachExitSummary(
    binding: ResponsesBinding,
    cost: Long,
    trace: ResponsesRequestTrace,
    slots: ResponsesEvidence,
    request: ResponsesRequestInput,
): ResponsesAttemptFailure = apply {
    exitSummary = formatResponsesExitSummary(binding, cost, trace, this, slots, request)
}
