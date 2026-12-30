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
import io.github.stream29.kodex.provider.llm.SamplingYieldReason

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

internal class ResponsesExitStep(
    private val retries: Int,
    private val primary: Boolean,
    private val writes: Int,
    private val cost: Long,
    private val blocked: Boolean,
    private val traceStart: Int,
) {
    private fun physical(trace: ResponsesRequestTrace, facts: ResponsesExitFacts?): String {
        val attempts = trace.snapshot()
        val count = attempts.size - traceStart
        if (count !in 1..2) return "?"
        val last = attempts.last()
        if (last.outcome == "Fallback") return "?"
        if (facts?.transport != null && last.transport != facts.transport.wireName) return "?"
        if (facts?.mode != null && last.requestMode != null && last.requestMode != facts.mode.wireName) return "?"
        if (count == 1) return last.physical()
        val first = attempts[traceStart]
        if (first.transport != OpenAiResponsesTransport.WebSocketV2.wireName || first.outcome != "Fallback" ||
            last.transport != OpenAiResponsesTransport.HttpSse.wireName || last.startNs < first.startNs
        ) return "?"
        return "${first.physical()}>${last.physical()}"
    }

    fun render(trace: ResponsesRequestTrace, failure: ResponsesAttemptFailure, action: String): String {
        val d = failure.diagnostic
        val facts = failure.exitFacts
        val wire = runCatching { physical(trace, facts) }.getOrDefault("?")
        return "r=$retries,primary=$primary,writes=$writes,cost=$cost,blocked=$blocked,next=$action" +
            ",rejected=${failure.rejected},retry=${failure.retryable},visible=${failure.emittedVisibleOutput}" +
            ",frame=${facts?.terminal?.name ?: "?"},diag=${status(d?.httpStatus)}/${d?.termination?.name ?: "-"}/${d?.reason?.name ?: "-"}" +
            ",code=${errorTag(d?.errorCode)},type=${errorTag(d?.errorType)},inc=${incompleteTag(d?.incompleteReason)},wire=$wire"
    }
}

private fun ResponsesExitStep?.entry(trace: ResponsesRequestTrace, failure: ResponsesAttemptFailure, action: String): String =
    runCatching { this?.render(trace, failure, action) }.getOrNull() ?: "step=?,next=$action"

/** Only compact, closed-vocabulary entries cross a safepoint. A yield is not proof of a further send. */
internal class ResponsesExitEvidence {
    private var recovery = "initial=?,pending=?"
    private val yields = mutableListOf<String>()
    private var omitted = 0
    private var end: String? = null

    fun start(initialRetries: Int, pending: Int) {
        recovery = "initial=$initialRetries,pending=$pending"
    }

    fun yielded(
        step: ResponsesExitStep?,
        trace: ResponsesRequestTrace,
        failure: ResponsesAttemptFailure,
        reason: SamplingYieldReason,
        delay: Long?,
    ) {
        if (yields.size == 7) {
            omitted++
            return
        }
        val action = if (delay == null) reason.name else "${reason.name}:${delay}ms"
        yields += step.entry(trace, failure, action)
    }

    fun ending(
        step: ResponsesExitStep?,
        trace: ResponsesRequestTrace,
        failure: ResponsesAttemptFailure,
        thrown: Throwable,
        slots: ResponsesEvidence,
        request: ResponsesRequestInput,
    ) {
        val d = failure.diagnostic ?: return
        if (d.termination != OpenAiFailureTermination.ResponseFailed &&
            !(d.termination == OpenAiFailureTermination.HttpError && (d.httpStatus == 400 || d.httpStatus == 502))
        ) return
        val action = if (thrown is ResponsesRetriesExhausted) "Exhausted" else "Stop"
        val counts = if (d.isHttp400) runCatching {
            responsesToolCounts(slots.work, request.input, failure.exitFacts)
        }.getOrDefault(";tools=?") else ""
        end = step.entry(trace, failure, action) + counts
    }

    fun attach(thrown: Throwable?, binding: ResponsesBinding?, outcome: String, returned: Boolean) {
        val last = end ?: return
        val failure = when (thrown) {
            is ResponsesAttemptFailure -> thrown
            is ResponsesRetriesExhausted -> thrown.lastResponseFailure
            else -> return
        }
        val observation = when (outcome) {
            "OutcomeUnconfirmed" -> "OutcomeUnconfirmed"
            "Rejected" -> "Rejected"
            "DispatchPending" -> "DispatchPending"
            else -> "?"
        }
        val bucket = runCatching { binding?.target?.observationProviderBucket() }.getOrNull() ?: "?"
        val head = "[responses-exit:v1;$recovery,protocol=${binding?.protocol?.name ?: "?"},provider=$bucket,capacity=${binding?.effectiveWindow ?: "?"}"
        val tail = ";last=$last;obs=$observation,write=${if (returned) "returned" else "unconfirmed"};end]"
        // Every label is ASCII; never trim through a step, the terminal counts, or a boundary.
        for (keep in yields.size downTo 0) {
            val text = buildString {
                append(head)
                repeat(keep) { append(";step=").append(yields[it]) }
                append(";omitted=").append(omitted + yields.size - keep)
                append(tail)
            }
            if (text.length <= 4096) {
                failure.exitSummary = text
                return
            }
        }
    }
}
