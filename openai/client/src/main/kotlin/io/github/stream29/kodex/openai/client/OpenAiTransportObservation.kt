package io.github.stream29.kodex.openai.client

import io.github.stream29.kodex.openai.FreeformTool
import io.github.stream29.kodex.openai.OpenAiErrorParam
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureDiagnosticCarrier
import io.github.stream29.kodex.openai.ProviderTarget
import io.github.stream29.kodex.openai.ResponsesApiNamespace
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.openai.TokenUsage
import io.ktor.http.Headers
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import java.net.URI
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** JVM client observation. Neither callbacks nor their arguments carry payloads or exception text. */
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
)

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

    fun headers(status: Int, headers: Headers) {
        attempt?.let {
            it.status = status
            it.requestId = approvedRequestId(headers["x-request-id"])
            it.oaiRequestId = approvedRequestId(headers["x-oai-request-id"])
            it.cfRay = headers["cf-ray"]?.takeIf(rayPattern::matches)
            it.stage = OpenAiAttemptStage.ResponseHeaders
            it.observer.stage(it.stage)
        }
    }

    fun event(event: ResponsesStreamEvent) {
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
                current.diagnostic = event.toFailureDiagnostic()
            }
            else -> Unit
        }
    }

    fun diagnostic(value: OpenAiFailureDiagnostic?) {
        attempt?.diagnostic = value
    }

    fun endAttempt(failure: Throwable? = null) {
        val current = attempt ?: return
        attempt = null
        val diagnostic = current.diagnostic ?: (failure as? OpenAiFailureDiagnosticCarrier)?.failureDiagnostic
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
            diagnostic?.errorCode?.takeIf(safeErrors::contains),
            diagnostic?.errorType?.takeIf(safeErrors::contains),
            OpenAiErrorParam.allowlisted(diagnostic?.errorParam),
            current.requestId, current.oaiRequestId, current.cfRay, usage,
        ))
    }

    fun finish(failure: Throwable?) {
        endAttempt(failure)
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
}

private val requestIdPattern = Regex("""(?:req(?:uest|_oai)?_[a-zA-Z0-9_-]{1,96}|[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12})""")
private val rayPattern = Regex("""[0-9a-fA-F]{16}(?:-[A-Z]{3})?""")
private fun approvedRequestId(value: String?): String? = value?.takeIf {
    requestIdPattern.matches(it) && !it.contains("sk-", ignoreCase = true)
}
private val safeErrors = setOf(
    "invalid_request_error", "rate_limit_exceeded", "server_error", "authentication_error",
    "insufficient_quota", "context_length_exceeded", "content_policy_violation", "model_not_found",
    "invalid_value", "unsupported_value", "missing_required_parameter", "invalid_type",
)
