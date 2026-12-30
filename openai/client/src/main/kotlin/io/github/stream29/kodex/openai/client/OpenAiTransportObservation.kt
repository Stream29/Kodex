package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.OpenAiResponsesProtocol

import io.github.stream29.kodex.openai.FreeformTool
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ResponsesAttemptDiagnostics
import io.github.stream29.kodex.openai.ResponsesApiNamespace
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.client.contract.OpenAiDiagnosticText
import io.github.stream29.kodex.openai.client.contract.isResponseTerminal
import io.github.stream29.kodex.openai.escapeOpenAiDiagnosticText
import io.ktor.http.Headers
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import java.net.URI
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.ComparableTimeMark
import kotlin.time.TimeSource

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

internal object OpenAiTransportWireName {
    const val HttpSse: String = "http_sse"
    const val WebSocketV2: String = "ws_v2"
    val Known: Set<String> = setOf(HttpSse, WebSocketV2)
}

internal object OpenAiRequestModeWireName {
    const val Full: String = "full"
    const val Incremental: String = "incremental"
    val Known: Set<String> = setOf(Full, Incremental)
}

internal object OpenAiWebSocketCompression {
    const val PerMessageDeflate: String = "permessage-deflate"
    const val None: String = "none"
    val Known: Set<String> = setOf(PerMessageDeflate, None)
}

internal object OpenAiWebSocketFallbackReason {
    const val Http400: String = "http_400"
    const val Http404: String = "http_404"
    const val Http405: String = "http_405"
    const val Http426: String = "http_426"
    const val Http501: String = "http_501"
    const val Http5xx: String = "http_5xx"
    const val HandshakeTimeout: String = "handshake_timeout"
    const val HandshakeTransportError: String = "handshake_transport_error"
    const val InvalidMaxMessageBytes: String = "invalid_max_message_bytes"
    const val MessageTooLarge: String = "message_too_large"
    const val SendRejected: String = "send_rejected"
}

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
    val transport: String? = null,
    val requestMode: String? = null,
    val webSocketFallbackReason: String? = null,
    val webSocketCompression: String? = null,
    val requestFullRawBytes: Long? = null,
) {
    override fun toString(): String =
        "OpenAiAttemptResult(stage=$stage, outcome=$outcome, status=$status, " +
            "errorCode=${errorCode.escaped()}, errorType=${errorType.escaped()}, errorParam=${errorParam.escaped()}, " +
            "requestId=${requestId.escaped()}, oaiRequestId=${oaiRequestId.escaped()}, cfRay=${cfRay.escaped()}, " +
            "usage=$usage, errorMessage=${errorMessage.escaped()}, exceptionType=$exceptionType, " +
            "exceptionMessage=${exceptionMessage.escaped()}, requestRawBytes=$requestRawBytes, " +
            "requestEncodedBytes=$requestEncodedBytes, requestEncoding=$requestEncoding, " +
            "responseEncoding=$responseEncoding, compressionDowngradeReason=$compressionDowngradeReason, " +
            "transport=$transport, requestMode=$requestMode, webSocketFallbackReason=$webSocketFallbackReason, " +
            "webSocketCompression=$webSocketCompression, requestFullRawBytes=$requestFullRawBytes)"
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

public fun ProviderTarget.observationProviderBucket(): String =
    if (protocol == OpenAiResponsesProtocol.DeepSeekResponses) "deepseek"
    else when (runCatching { URI(baseUrl).host?.lowercase() }.getOrNull()) {
        "api.openai.com", "chatgpt.com" -> "openai"
        "code4ai.top", "api.code4ai.top" -> "code4ai"
        else -> "other"
    }

internal fun OpenAiTransportObserver?.begin(
    request: ResponsesApiRequest,
    target: ProviderTarget,
    operation: OpenAiOperation,
    hasTurnState: Boolean,
    trace: ResponsesRequestTrace? = null,
    clock: TimeSource.WithComparableMarks = TimeSource.Monotonic,
): ObservedOpenAiCall {
    val provider = target.observationProviderBucket()
    val tools = request.tools
    val observer = runCatching { this?.start(OpenAiRequestShape(
        provider, request.model.value, operation, request.input.size, tools.size,
        tools.count { it is ResponsesApiTool }, tools.count { it is ResponsesApiNamespace },
        tools.count { it is FreeformTool },
        hasTurnState || request.previousResponseId != null || request.clientMetadata != null,
        request.store, request.parallelToolCalls,
    )) }.getOrNull()
    return ObservedOpenAiCall(observer, target.protocol, trace, clock)
}

internal val ObservedOpenAiCallKey = AttributeKey<ObservedOpenAiCall>("ObservedOpenAiCall")

internal class ObservedOpenAiCall(
    private val observer: OpenAiCallObservation?,
    private val protocol: OpenAiResponsesProtocol = OpenAiResponsesProtocol.Unknown,
    private val trace: ResponsesRequestTrace? = null,
    private val clock: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) {
    private var count = 0
    private var attempt: ObservedAttempt? = null
    private var last: OpenAiCallOutcome? = null
    private var usage: TokenUsage? = null
    private var preparedAt: ComparableTimeMark? = trace?.attemptStart(clock)

    fun prepareSse() {
        if (trace != null && preparedAt == null) preparedAt = clock.markNow()
    }

    fun connection(generation: Long, reused: Boolean) {
        attempt?.timing?.apply {
            connectionGeneration = generation
            connectionReused = reused
            if (!reused) handshakeStart = clock.markNow()
        }
    }

    fun handshakeFinished() {
        attempt?.timing?.apply { handshakeNs = handshakeStart?.elapsedNow()?.inWholeNanoseconds }
    }

    fun submitting(at: ComparableTimeMark) {
        attempt?.timing?.apply {
            submitNs = offset(at)
            sampleConcurrency()
        }
    }

    fun enqueued() {
        attempt?.timing?.apply { enqueueNs = offset(clock.markNow()) }
    }

    fun inbound(at: ComparableTimeMark) {
        attempt?.timing?.apply { if (firstInboundNs == null) firstInboundNs = offset(at) }
    }

    fun consumed(at: ComparableTimeMark) {
        attempt?.timing?.apply {
            val lag = (clock.markNow() - at).inWholeNanoseconds
            if (lag >= 0) {
                consumeCount++
                consumeMaxNs = maxOf(consumeMaxNs, lag)
                consumeTotalNs += lag
            }
        }
    }

    fun beginAttempt(
        transport: String? = null,
        requestMode: String? = null,
    ) {
        if (attempt != null) endAttempt()
        val timing = trace?.let { AttemptTiming(it, preparedAt ?: clock.markNow()) }
        preparedAt = null
        attempt = ObservedAttempt(runCatching { observer?.startAttempt(++count) }.getOrNull(), timing).also {
            it.transport = transport?.takeIf(OpenAiTransportWireName.Known::contains)
            it.requestMode = requestMode?.takeIf(OpenAiRequestModeWireName.Known::contains)
            it.notifyStage()
        }
    }

    fun requestCompression(
        rawBytes: Long,
        encodedBytes: Long,
        encoding: String,
        downgradeReason: String?,
        requestMode: String? = OpenAiRequestModeWireName.Full,
        fullRawBytes: Long? = rawBytes.takeIf { requestMode == OpenAiRequestModeWireName.Full },
    ) {
        attempt?.let {
            it.transport = OpenAiTransportWireName.HttpSse
            it.requestMode = requestMode?.takeIf(OpenAiRequestModeWireName.Known::contains)
            it.requestRawBytes = rawBytes
            it.requestEncodedBytes = encodedBytes
            it.requestFullRawBytes = fullRawBytes
            it.requestEncoding = encoding.takeIf(OpenAiHttpEncoding.Known::contains)
            it.compressionDowngradeReason = downgradeReason
        }
    }

    fun compressionDowngrade(reason: String) {
        attempt?.let {
            it.compressionDowngradeReason = reason
        }
    }

    fun webSocketHandshake(
        status: Int,
        requestId: String?,
        oaiRequestId: String?,
        cfRay: String?,
        compression: String?,
        text: OpenAiDiagnosticText,
    ) {
        attempt?.let {
            it.transport = OpenAiTransportWireName.WebSocketV2
            it.status = status
            it.requestId = requestId?.takeIf(String::isNotEmpty)?.let(text::clean)
            it.oaiRequestId = oaiRequestId?.takeIf(String::isNotEmpty)?.let(text::clean)
            it.cfRay = cfRay?.takeIf(String::isNotEmpty)?.let(text::clean)
            it.webSocketCompression = compression?.takeIf(OpenAiWebSocketCompression.Known::contains)
            it.stage = OpenAiAttemptStage.ResponseHeaders
            it.notifyStage()
        }
    }

    fun webSocketRequestSent(
        requestMode: String,
        fullRawBytes: Long,
        sentRawBytes: Long,
    ) {
        attempt?.let {
            it.transport = OpenAiTransportWireName.WebSocketV2
            it.requestMode = requestMode.takeIf(OpenAiRequestModeWireName.Known::contains)
            it.requestFullRawBytes = fullRawBytes
            it.requestRawBytes = sentRawBytes
            it.requestEncodedBytes = null
        }
    }

    fun webSocketFallback(
        reason: String,
        requestMode: String? = null,
        fullRawBytes: Long? = null,
    ) {
        attempt?.let {
            it.transport = OpenAiTransportWireName.WebSocketV2
            it.webSocketFallbackReason = reason
            if (requestMode != null) {
                it.requestMode = requestMode.takeIf(OpenAiRequestModeWireName.Known::contains)
            }
            if (fullRawBytes != null) {
                it.requestFullRawBytes = fullRawBytes
            }
            // Unsent payloads must never be counted as uploaded bytes.
            it.requestRawBytes = null
            it.requestEncodedBytes = null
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
            val deepSeek = protocol == OpenAiResponsesProtocol.DeepSeekResponses
            it.requestId = (if (deepSeek) headers.providerRequestId(protocol) else headers.firstNonBlank("x-request-id"))
                ?.let(text::clean)
            it.oaiRequestId = if (deepSeek) null else headers.firstNonBlank("x-oai-request-id")?.let(text::clean)
            it.cfRay = headers.firstNonBlank("cf-ray")?.let(text::clean)
            it.responseEncoding = if (readResponseEncoding) {
                headers[InternalResponseEncodingMarkerHeader]
                    ?.takeIf(OpenAiHttpEncoding.Known::contains)
            } else {
                null
            }
            it.stage = OpenAiAttemptStage.ResponseHeaders
            it.notifyStage()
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
            it.notifyStage()
        }
    }

    fun event(event: ResponsesStreamEvent, text: OpenAiDiagnosticText, receivedAt: ComparableTimeMark? = null) {
        val current = attempt ?: return
        if (!event.advancesResponse()) return
        if (receivedAt != null) current.timing?.apply {
            if (firstProgressNs == null) firstProgressNs = offset(receivedAt)
            if (event.isResponseTerminal()) responseEndNs = offset(receivedAt)
        }
        if (current.stage == OpenAiAttemptStage.ResponseHeaders) {
            current.stage = OpenAiAttemptStage.FirstValidEvent
            current.notifyStage()
        }
        when (event) {
            is ResponsesStreamEvent.Completed -> {
                val failure = event.toFailureDiagnostic()
                if (failure == null) {
                    current.terminal = OpenAiCallOutcome.Success
                    current.usage = event.response.usage
                } else {
                    current.terminal = OpenAiCallOutcome.ResponseError
                    current.diagnostic = failure.cleanWith(text)
                }
            }
            is ResponsesStreamEvent.Failed, is ResponsesStreamEvent.Incomplete -> {
                current.terminal = OpenAiCallOutcome.ResponseError
                current.diagnostic = event.toFailureDiagnostic()?.cleanWith(text)
            }
            is ResponsesStreamEvent.Error -> {
                if (current.terminal == null) {
                    current.terminal = OpenAiCallOutcome.ResponseError
                    current.diagnostic = event.toFailureDiagnostic()?.cleanWith(text)
                }
            }
            else -> Unit
        }
    }

    fun endAttempt(failure: Throwable? = null, text: OpenAiDiagnosticText = OpenAiDiagnosticText()) {
        val current = attempt
        if (current == null) {
            // Preparation can fail before HTTP Send or a WS handshake. Do not invent a dispatch.
            val start = preparedAt
            preparedAt = null
            val requestTrace = trace
            if (failure != null && start != null && requestTrace != null) runCatching {
                val elapsed = start.elapsedNow().inWholeNanoseconds
                requestTrace.record(ResponsesAttemptDiagnostics(
                    startNs = requestTrace.offset(start), transport = null, stage = "Prepare",
                    outcome = if (failure is CancellationException) "Cancelled" else "Failure",
                    reason = failure.javaClass.simpleName, prepareNs = elapsed, durationNs = elapsed,
                ))
            }
            return
        }
        attempt = null
        val diagnostic = (failure as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic ?: current.diagnostic
        val exception = if (failure is OpenAiFailureDiagnosticCarrier) failure.cause ?: failure else failure
        val status = current.status ?: diagnostic?.httpStatus
        val isAcceptedStatus = status != null && (
            status in 200..299 ||
                (current.transport == OpenAiTransportWireName.WebSocketV2 && status == 101)
            )
        val outcome = when {
            failure is CancellationException -> OpenAiCallOutcome.Cancelled
            status != null && !isAcceptedStatus -> OpenAiCallOutcome.HttpError
            current.terminal == OpenAiCallOutcome.ResponseError -> OpenAiCallOutcome.ResponseError
            failure == null && current.webSocketFallbackReason == null && current.terminal == OpenAiCallOutcome.Success ->
                OpenAiCallOutcome.Success
            status == null -> OpenAiCallOutcome.TransportError
            else -> OpenAiCallOutcome.StreamError
        }
        last = outcome
        usage = current.usage.takeIf { outcome == OpenAiCallOutcome.Success }
        current.timing?.let { timing -> runCatching { timing.finish(current, outcome, status, diagnostic, failure) } }
        current.notifyStage(OpenAiAttemptStage.Termination)
        runCatching { current.observer?.finish(OpenAiAttemptResult(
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
            transport = current.transport,
            requestMode = current.requestMode,
            webSocketFallbackReason = current.webSocketFallbackReason,
            webSocketCompression = current.webSocketCompression,
            requestFullRawBytes = current.requestFullRawBytes,
        )) }
    }

    fun finish(failure: Throwable?, text: OpenAiDiagnosticText = OpenAiDiagnosticText()) {
        endAttempt(failure, text)
        val outcome = when {
            failure is CancellationException -> OpenAiCallOutcome.Cancelled
            else -> last ?: OpenAiCallOutcome.TransportError
        }
        runCatching { observer?.finish(outcome, usage.takeIf { outcome == OpenAiCallOutcome.Success }) }
    }
}

private class ObservedAttempt(val observer: OpenAiAttemptObservation?, val timing: AttemptTiming?) {
    fun notifyStage(value: OpenAiAttemptStage = stage) {
        runCatching { observer?.stage(value) }
    }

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
    var transport: String? = null
    var requestMode: String? = null
    var webSocketFallbackReason: String? = null
    var webSocketCompression: String? = null
    var requestFullRawBytes: Long? = null
}

/** Scoped to one sampling request, across client retries, provider retries and WS fallback. */
public class ResponsesRequestTrace(
    private val providerId: String,
    private val clock: TimeSource.WithComparableMarks = TimeSource.Monotonic,
) : AbstractCoroutineContextElement(Key) {
    public companion object Key : CoroutineContext.Key<ResponsesRequestTrace> {
        private val inFlight = mutableMapOf<String, Int>()
    }

    private val start = clock.markNow()
    private var preparing: ComparableTimeMark? = start
    private val attempts = mutableListOf<ResponsesAttemptDiagnostics>()

    public fun preparingRequest() {
        preparing = clock.markNow()
    }

    internal fun attemptStart(source: TimeSource.WithComparableMarks): ComparableTimeMark =
        preparing?.takeIf { source === clock }.also { preparing = null } ?: source.markNow()

    internal fun offset(mark: ComparableTimeMark): Long =
        runCatching { (mark - start).inWholeNanoseconds }.getOrElse { durationNs() }

    public fun durationNs(): Long = start.elapsedNow().inWholeNanoseconds
    public fun snapshot(): List<ResponsesAttemptDiagnostics> = attempts.toList()

    internal fun record(attempt: ResponsesAttemptDiagnostics) {
        attempts.add(attempt)
    }

    internal fun enter(): Int = synchronized(inFlight) {
        ((inFlight[providerId] ?: 0) + 1).also { inFlight[providerId] = it }
    }

    internal fun current(): Int? = synchronized(inFlight) { inFlight[providerId] }

    internal fun leave() {
        synchronized(inFlight) {
            val n = inFlight[providerId] ?: return
            if (n == 1) inFlight.remove(providerId) else inFlight[providerId] = n - 1
        }
    }
}

private class AttemptTiming(private val trace: ResponsesRequestTrace, private val start: ComparableTimeMark) {
    private val startNs = trace.offset(start)
    private var inFlight = trace.enter()
    var connectionGeneration: Long? = null
    var connectionReused: Boolean? = null
    var handshakeStart: ComparableTimeMark? = null
    var handshakeNs: Long? = null
    var submitNs: Long? = null
    var enqueueNs: Long? = null
    var firstInboundNs: Long? = null
    var firstProgressNs: Long? = null
    var responseEndNs: Long? = null
    var consumeCount = 0L
    var consumeMaxNs = 0L
    var consumeTotalNs = 0L

    fun offset(at: ComparableTimeMark): Long = (at - start).inWholeNanoseconds
    fun sampleConcurrency() {
        // A long handshake can change the set of overlapping requests before the actual WS send.
        trace.current()?.let { inFlight = it }
    }

    fun finish(
        current: ObservedAttempt, outcome: OpenAiCallOutcome, status: Int?,
        diagnostic: OpenAiFailureDiagnostic?, failure: Throwable?,
    ) {
        trace.leave()
        val handshake = handshakeNs ?: handshakeStart?.elapsedNow()?.inWholeNanoseconds
        val elapsed = start.elapsedNow().inWholeNanoseconds
        val reason = current.webSocketFallbackReason
            ?: (failure as? OpenAiWebSocketUnknownOutcomeException)?.reason
            ?: diagnostic?.reason?.name ?: diagnostic?.termination?.name
            ?: failure?.javaClass?.simpleName
            ?: if (current.terminal == null) "MissingTerminal" else null
        trace.record(ResponsesAttemptDiagnostics(
            startNs = startNs, transport = current.transport,
            stage = if (current.terminal == null) current.stage.name else OpenAiAttemptStage.Termination.name,
            outcome = if (current.webSocketFallbackReason != null) "Fallback" else outcome.name,
            reason = reason, httpStatus = status, connectionGeneration = connectionGeneration,
            connectionReused = connectionReused, handshakeNs = handshake, requestMode = current.requestMode,
            requestRawBytes = current.requestRawBytes, requestFullRawBytes = current.requestFullRawBytes,
            requestEncodedBytes = current.requestEncodedBytes,
            requestEncoding = current.requestEncoding ?: current.webSocketCompression,
            providerInFlight = inFlight, prepareNs = (submitNs ?: elapsed) - (handshake ?: 0),
            submitNs = submitNs, enqueueNs = enqueueNs, firstInboundNs = firstInboundNs,
            firstProgressNs = firstProgressNs, responseEndNs = responseEndNs,
            durationNs = elapsed, consumeCount = consumeCount,
            consumeMaxNs = consumeMaxNs.takeIf { consumeCount > 0 },
            consumeTotalNs = consumeTotalNs.takeIf { consumeCount > 0 },
        ))
    }
}
