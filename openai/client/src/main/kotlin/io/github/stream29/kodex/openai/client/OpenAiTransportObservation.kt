package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.FreeformTool
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ResponsesApiNamespace
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.client.contract.OpenAiDiagnosticText
import io.github.stream29.kodex.openai.escapeOpenAiDiagnosticText
import io.ktor.http.Headers
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import java.net.URI
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** JVM client observation with selected provider fields and a credential-safe exception summary. */
public fun interface OpenAiTransportObserver {
    public fun start(request: OpenAiRequestShape): OpenAiCallObservation
}

public enum class OpenAiOperation { Responses, Compaction }

/** Labels local-summary requests that use the ordinary Responses protocol for compaction. */
public class OpenAiOperationContext(public val operation: OpenAiOperation) : AbstractCoroutineContextElement(Key) {
    public companion object Key : CoroutineContext.Key<OpenAiOperationContext>
}
public enum class OpenAiAttemptStage { Send, ResponseHeaders, FirstValidEvent, Termination }
public enum class OpenAiCallOutcome { Success, HttpError, TransportError, StreamError, ResponseError, Cancelled }

public data class OpenAiRequestShape(
    val provider: String,
    val model: String,
    val operation: OpenAiOperation,
    val inputs: Int,
    val tools: Int,
    val functions: Int,
    val namespaces: Int,
    val customTools: Int,
    val sessionState: Boolean,
    val store: Boolean,
    val parallelToolCalls: Boolean,
)

public data class OpenAiAttemptResult(
    val stage: OpenAiAttemptStage,
    val outcome: OpenAiCallOutcome,
    val status: Int?,
    val errorCode: String?,
    val errorType: String?,
    val errorParam: String?,
    val requestId: String?,
    val oaiRequestId: String?,
    val cfRay: String?,
    val usage: TokenUsage?,
    val errorMessage: String? = null,
    val exceptionType: String? = null,
    val exceptionMessage: String? = null,
    val requestRawBytes: Long? = null,
    val requestEncodedBytes: Long? = null,
    val requestEncoding: String? = null,
    val responseEncoding: String? = null,
    val compressionDowngradeReason: String? = null,
) {
    override fun toString(): String =
        "OpenAiAttemptResult(stage=$stage, outcome=$outcome, status=$status, " +
            "errorCode=${errorCode.escaped()}, errorType=${errorType.escaped()}, errorParam=${errorParam.escaped()}, " +
            "requestId=${requestId.escaped()}, oaiRequestId=${oaiRequestId.escaped()}, cfRay=${cfRay.escaped()}, " +
            "usage=$usage, errorMessage=${errorMessage.escaped()}, exceptionType=$exceptionType, " +
            "exceptionMessage=${exceptionMessage.escaped()}, requestRawBytes=$requestRawBytes, " +
            "requestEncodedBytes=$requestEncodedBytes, requestEncoding=$requestEncoding, " +
            "responseEncoding=$responseEncoding, compressionDowngradeReason=$compressionDowngradeReason)"
}

private fun String?.escaped(): String? = this?.let(::escapeOpenAiDiagnosticText)

public interface OpenAiCallObservation {
    public fun startAttempt(number: Int): OpenAiAttemptObservation
    public fun finish(outcome: OpenAiCallOutcome, usage: TokenUsage?)
}

public interface OpenAiAttemptObservation {
    public fun stage(stage: OpenAiAttemptStage)
    public fun finish(result: OpenAiAttemptResult)
}

internal fun OpenAiTransportObserver.begin(
    request: ResponsesApiRequest,
    target: ProviderTarget?,
    operation: OpenAiOperation,
    hasTurnState: Boolean,
): ObservedOpenAiCall {
    val provider = if (target == null) "openai" else when (runCatching { URI(target.baseUrl).host?.lowercase() }.getOrNull()) {
        "api.openai.com", "chatgpt.com" -> "openai"
        "code4ai.top", "api.code4ai.top" -> "code4ai"
        else -> "other"
    }
    val tools = request.tools
    return ObservedOpenAiCall(start(OpenAiRequestShape(
        provider, request.model.value, operation, request.input.size, tools.size,
        tools.count { it is ResponsesApiTool }, tools.count { it is ResponsesApiNamespace },
        tools.count { it is FreeformTool },
        hasTurnState || request.previousResponseId != null || request.clientMetadata != null,
        request.store, request.parallelToolCalls,
    )))
}

internal val ObservedOpenAiCallKey = AttributeKey<ObservedOpenAiCall>("ObservedOpenAiCall")

internal class ObservedOpenAiCall(private val observer: OpenAiCallObservation) {
    private var count = 0
    private var attempt: ObservedAttempt? = null
    private var last: OpenAiCallOutcome? = null
    private var usage: TokenUsage? = null

    fun beginAttempt() {
        endAttempt()
        attempt = ObservedAttempt(observer.startAttempt(++count)).also { it.observer.stage(OpenAiAttemptStage.Send) }
    }

    fun requestCompression(
        rawBytes: Long,
        encodedBytes: Long,
        encoding: String,
        downgradeReason: String?,
    ) {
        attempt?.let {
            it.requestRawBytes = rawBytes
            it.requestEncodedBytes = encodedBytes
            it.requestEncoding = encoding.takeIf(OpenAiHttpEncoding.Known::contains)
            it.compressionDowngradeReason = downgradeReason
        }
    }

    fun compressionDowngrade(reason: String) {
        attempt?.let {
            it.compressionDowngradeReason = reason
        }
    }

    fun headers(
        status: Int,
        headers: Headers,
        text: OpenAiDiagnosticText,
        readResponseEncoding: Boolean = false,
    ) {
        attempt?.let {
            it.status = status
            it.requestId = headers["x-request-id"]?.takeIf(String::isNotEmpty)?.let(text::clean)
            it.oaiRequestId = headers["x-oai-request-id"]?.takeIf(String::isNotEmpty)?.let(text::clean)
            it.cfRay = headers["cf-ray"]?.takeIf(String::isNotEmpty)?.let(text::clean)
            it.responseEncoding = if (readResponseEncoding) {
                headers[InternalResponseEncodingMarkerHeader]
                    ?.takeIf(OpenAiHttpEncoding.Known::contains)
            } else {
                null
            }
            it.stage = OpenAiAttemptStage.ResponseHeaders
            it.observer.stage(it.stage)
        }
    }

    fun responseEncodingFailure(failure: OpenAiResponseEncodingException, text: OpenAiDiagnosticText) {
        attempt?.let {
            it.status = failure.httpStatus
            it.requestId = failure.requestId?.takeIf(String::isNotEmpty)?.let(text::clean)
            it.oaiRequestId = failure.oaiRequestId?.takeIf(String::isNotEmpty)?.let(text::clean)
            it.cfRay = failure.cfRay?.takeIf(String::isNotEmpty)?.let(text::clean)
            it.responseEncoding = failure.responseEncoding?.takeIf(OpenAiHttpEncoding.Known::contains)
            it.stage = OpenAiAttemptStage.ResponseHeaders
            it.observer.stage(it.stage)
        }
    }

    fun event(event: ResponsesStreamEvent, text: OpenAiDiagnosticText) {
        val current = attempt ?: return
        if (event is ResponsesStreamEvent.Other) return
        if (current.stage == OpenAiAttemptStage.ResponseHeaders) {
            current.stage = OpenAiAttemptStage.FirstValidEvent
            current.observer.stage(current.stage)
        }
        when (event) {
            is ResponsesStreamEvent.Completed -> {
                current.terminal = OpenAiCallOutcome.Success
                current.usage = event.response.usage
            }
            is ResponsesStreamEvent.Failed, is ResponsesStreamEvent.Incomplete -> {
                current.terminal = OpenAiCallOutcome.ResponseError
                current.diagnostic = event.toFailureDiagnostic()?.cleanWith(text)
            }
            else -> Unit
        }
    }

    fun endAttempt(failure: Throwable? = null, text: OpenAiDiagnosticText = OpenAiDiagnosticText()) {
        val current = attempt ?: return
        attempt = null
        val diagnostic = (failure as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic ?: current.diagnostic
        val exception = if (failure is OpenAiFailureDiagnosticCarrier) failure.cause ?: failure else failure
        val status = current.status ?: diagnostic?.httpStatus
        val outcome = when {
            failure is CancellationException -> OpenAiCallOutcome.Cancelled
            status != null && status !in 200..299 -> OpenAiCallOutcome.HttpError
            current.terminal == OpenAiCallOutcome.ResponseError -> OpenAiCallOutcome.ResponseError
            failure == null && current.terminal == OpenAiCallOutcome.Success -> OpenAiCallOutcome.Success
            status == null -> OpenAiCallOutcome.TransportError
            else -> OpenAiCallOutcome.StreamError
        }
        last = outcome
        usage = current.usage.takeIf { outcome == OpenAiCallOutcome.Success }
        current.observer.stage(OpenAiAttemptStage.Termination)
        current.observer.finish(OpenAiAttemptResult(
            if (outcome == OpenAiCallOutcome.Success || outcome == OpenAiCallOutcome.ResponseError) {
                OpenAiAttemptStage.Termination
            } else current.stage,
            outcome, status,
            diagnostic?.errorCode,
            diagnostic?.errorType,
            diagnostic?.errorParam,
            current.requestId, current.oaiRequestId, current.cfRay, usage,
            errorMessage = diagnostic?.errorMessage,
            exceptionType = exception?.let(text::exceptionType),
            exceptionMessage = exception?.let(text::exceptionMessage),
            requestRawBytes = current.requestRawBytes,
            requestEncodedBytes = current.requestEncodedBytes,
            requestEncoding = current.requestEncoding,
            responseEncoding = current.responseEncoding,
            compressionDowngradeReason = current.compressionDowngradeReason,
        ))
    }

    fun finish(failure: Throwable?, text: OpenAiDiagnosticText = OpenAiDiagnosticText()) {
        endAttempt(failure, text)
        val outcome = when {
            failure is CancellationException -> OpenAiCallOutcome.Cancelled
            else -> last ?: OpenAiCallOutcome.TransportError
        }
        observer.finish(outcome, usage.takeIf { outcome == OpenAiCallOutcome.Success })
    }
}

private class ObservedAttempt(val observer: OpenAiAttemptObservation) {
    var stage = OpenAiAttemptStage.Send
    var status: Int? = null
    var diagnostic: OpenAiFailureDiagnostic? = null
    var requestId: String? = null
    var oaiRequestId: String? = null
    var cfRay: String? = null
    var terminal: OpenAiCallOutcome? = null
    var usage: TokenUsage? = null
    var requestRawBytes: Long? = null
    var requestEncodedBytes: Long? = null
    var requestEncoding: String? = null
    var responseEncoding: String? = null
    var compressionDowngradeReason: String? = null
}
