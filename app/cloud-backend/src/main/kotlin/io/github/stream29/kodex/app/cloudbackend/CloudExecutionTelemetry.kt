package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.eventbus.contract.ControlEnqueueObserver
import io.github.stream29.kodex.agentruntime.contract.TurnExecutionObservation
import io.github.stream29.kodex.agentruntime.contract.TurnExecutionObserver
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentturn.contract.ControlAdmission
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.withQueueObservation
import io.github.stream29.kodex.openai.TokenUsage
import io.github.stream29.kodex.openai.client.OpenAiAttemptObservation
import io.github.stream29.kodex.openai.client.OpenAiAttemptResult
import io.github.stream29.kodex.openai.client.OpenAiAttemptStage
import io.github.stream29.kodex.openai.client.OpenAiCallObservation
import io.github.stream29.kodex.openai.client.OpenAiCallOutcome
import io.github.stream29.kodex.openai.client.OpenAiTransportObserver
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.trace.Span
import io.opentelemetry.api.trace.SpanContext
import io.opentelemetry.api.trace.SpanKind
import io.opentelemetry.api.trace.StatusCode
import io.opentelemetry.context.Context
import io.opentelemetry.context.ContextKey
import io.opentelemetry.context.propagation.TextMapGetter
import io.opentelemetry.extension.kotlin.asContextElement
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.time.TimeSource

private val diagnosticLocation = ContextKey.named<DiagnosticLocation>("kodex-local-diagnostic-location")
private val queueCarrier = object : TextMapGetter<String> {
    override fun keys(carrier: String): Iterable<String> = listOf("traceparent")
    override fun get(carrier: String?, key: String): String? = carrier.takeIf { key == "traceparent" }
}

internal fun CloudTelemetry.controlEnqueueObserver() = ControlEnqueueObserver { command, enqueue ->
    val parent = Context.current()
    if (!Span.fromContext(parent).spanContext.isValid) return@ControlEnqueueObserver enqueue(command)
    val span = tracer.spanBuilder("command enqueue").setSpanKind(SpanKind.PRODUCER).setParent(parent).startSpan()
    val context = span.storeInContext(parent)
    var traceparent: String? = null
    openTelemetry.propagators.textMapPropagator.inject(context, Unit) { _, key, value ->
        if (key == "traceparent") traceparent = value
    }
    try {
        withContext(context.asContextElement()) {
            enqueue(command.withQueueObservation(traceparent, System.currentTimeMillis()))
        }.also { admission ->
            span.setAttribute("outcome", when (admission) {
                ControlAdmission.Accepted -> "accepted"
                ControlAdmission.AlreadyAccepted -> "duplicate"
                ControlAdmission.PayloadConflict -> "conflict"
                ControlAdmission.WindowExpired -> "window_expired"
            })
        }
    } catch (failure: Throwable) {
        span.setAttribute("outcome", if (failure is CancellationException) "cancelled" else "failure")
        if (failure !is CancellationException) {
            span.setStatus(StatusCode.ERROR)
            diagnostics.emit(span.spanContext, context.get(diagnosticLocation), "command enqueue", "failure",
                failureMessage = failure.businessDiagnostic(), exceptionType = failure.javaClass.name)
        }
        throw failure
    } finally {
        span.end()
    }
}

internal fun CloudTelemetry.turnExecutionObserver() = TurnExecutionObserver { agent, turn ->
    CloudTurnObservation(this, agent, turn, Context.current())
}

private class CloudTurnObservation(
    private val telemetry: CloudTelemetry,
    agentId: AgentId,
    turnId: String,
    private val existingContext: Context,
) : TurnExecutionObservation() {
    private val started = TimeSource.Monotonic.markNow()
    private val startedEpoch = System.currentTimeMillis()
    private val location = DiagnosticLocation(agentId, turnId)
    private var independent = false
    private val received = LinkedHashMap<String, Context?>()
    private val waits = mutableListOf<Long>()
    private var context: Context? = null
    private var previous: SpanContext? = null
    private var nextSegmentStartEpochMs: Long? = null

    override fun command(control: TurnControl, recovered: Boolean) {
        if (recovered) independent = true
        if (received.containsKey(control.commandId)) return
        val now = System.currentTimeMillis()
        val remote = control.traceparent?.takeIf { it.length in 55..256 }?.let {
            telemetry.openTelemetry.propagators.textMapPropagator.extract(Context.root(), it, queueCarrier)
        }?.takeIf { Span.fromContext(it).spanContext.isValid }
        received[control.commandId] = remote
        if (context != null && nextSegmentStartEpochMs == null) {
            nextSegmentStartEpochMs = now
        }
        if (!recovered) {
            control.enqueuedAtEpochMs?.takeIf { it in 1..now }?.let { waits += now - it }
        }
    }

    override fun workContext(): CoroutineContext = ensureSegment().asContextElement()

    private fun ensureSegment(): Context {
        if (context != null && waits.isEmpty() && previousReceived == received.size) return checkNotNull(context)
        val current = context
        val segmentStartEpochMs = if (current == null) {
            startedEpoch
        } else {
            (nextSegmentStartEpochMs ?: System.currentTimeMillis()).also { nextSegmentStartEpochMs = null }
        }
        if (current != null) {
            // Work that began before a later steer retains its original parent. The next segment
            // links that execution and the newly admitted cause, rather than rewriting either.
            val old = Span.fromContext(current)
            previous = old.spanContext
            old.setAttribute("outcome", "continued")
            old.end(segmentStartEpochMs, TimeUnit.MILLISECONDS)
        }
        val localParent = Span.fromContext(existingContext).spanContext.isValid
        val singleRemote = received.values.singleOrNull()
        val canParent = !localParent && !independent && current == null && singleRemote != null
        val builder = telemetry.tracer.spanBuilder("command process").setSpanKind(SpanKind.CONSUMER)
        val parent = when {
            localParent -> existingContext
            canParent -> checkNotNull(singleRemote)
            else -> Context.root()
        }
        builder.setParent(parent)
        if (!canParent) {
            previous?.let { builder.addLink(it) }
            val remoteLinkLimit = if (previous != null) 63 else 64
            received.values.asSequence().drop(previousReceived).filterNotNull().take(remoteLinkLimit).forEach {
                builder.addLink(Span.fromContext(it).spanContext)
            }
        }
        builder.setStartTimestamp(segmentStartEpochMs, TimeUnit.MILLISECONDS)
        val span = builder.startSpan()
        val active = span.storeInContext(parent).with(diagnosticLocation, location)
        context = active
        previousReceived = received.size
        val waitAttributes = Attributes.builder().put("outcome", "claimed").build()
        waits.forEach { telemetry.enqueueWait.record(it / 1000.0, waitAttributes, active) }
        waits.clear()
        return active
    }

    private var previousReceived = 0

    override fun finish(outcome: Outcome, ranTurn: Boolean) {
        if (context == null && received.isEmpty() && !ranTurn && outcome != Outcome.Failure) return
        val active = ensureSegment()
        val span = Span.fromContext(active)
        val label = outcome.name.lowercase()
        val attributes = Attributes.builder().put("outcome", label).build()
        span.setAttribute("outcome", label)
        if (outcome == Outcome.Failure) {
            span.setStatus(StatusCode.ERROR)
        }
        telemetry.executionDuration.record(started.elapsedNow().inWholeNanoseconds / 1e9,
            Attributes.builder().put("stage", "execution").put("outcome", label).build(), active)
        if (ranTurn && outcome != Outcome.Parked && outcome != Outcome.Interrupted) {
            telemetry.turns.add(1, attributes, active)
        }
        span.end()
    }
}

private val wordBoundary = Regex("([a-z])([A-Z])")
private fun Enum<*>.wireName(): String = name.replace(wordBoundary, "$1_$2").lowercase()
private val safeModels = setOf("gpt-5", "gpt-5-mini", "gpt-4.1", "gpt-5.2", "gpt-5.3-codex", "gpt-5.4")

internal fun CloudTelemetry.modelTransportObserver() = OpenAiTransportObserver { shape ->
    val parent = Context.current()
    val operation = shape.operation.wireName()
    val model = shape.model.takeIf(safeModels::contains) ?: "other"
    val dims = Attributes.builder().put("provider", shape.provider).put("model", model).put("operation", operation).build()
    val span = tracer.spanBuilder("model $operation").setParent(parent).setAllAttributes(dims)
        .setAttribute("kodex.request.input_count", shape.inputs.toLong())
        .setAttribute("kodex.request.tool_count", shape.tools.toLong())
        .setAttribute("request.tools.function", shape.functions.toLong())
        .setAttribute("request.tools.namespace", shape.namespaces.toLong())
        .setAttribute("request.tools.custom", shape.customTools.toLong())
        .setAttribute("kodex.request.has_conversation_state", shape.sessionState)
        .setAttribute("request.store", shape.store)
        .setAttribute("request.parallel_tool_calls", shape.parallelToolCalls)
        .startSpan()
    val active = span.storeInContext(parent)
    object : OpenAiCallObservation {
        override fun finish(outcome: OpenAiCallOutcome, usage: TokenUsage?) {
            val label = outcome.wireName()
            span.setAttribute("outcome", label)
            if (outcome != OpenAiCallOutcome.Success && outcome != OpenAiCallOutcome.Cancelled) span.setStatus(StatusCode.ERROR)
            span.recordUsage(usage)
            val terminal = when (outcome) {
                OpenAiCallOutcome.Success, OpenAiCallOutcome.Cancelled -> label
                else -> "failure"
            }
            modelCalls.add(1, dims.toBuilder().put("outcome", terminal).build(), active)
            span.end()
        }

        override fun startAttempt(number: Int): OpenAiAttemptObservation {
            val start = TimeSource.Monotonic.markNow()
            val attempt = tracer.spanBuilder("provider HTTP attempt").setParent(active).setSpanKind(SpanKind.CLIENT)
                .setAllAttributes(dims).setAttribute("attempt", number.toLong())
                .setAttribute("http.request.method", "POST").startSpan()
            val context = attempt.storeInContext(active)
            return object : OpenAiAttemptObservation {
                override fun stage(stage: OpenAiAttemptStage) {
                    attempt.addEvent(stage.wireName())
                }

                override fun finish(result: OpenAiAttemptResult) {
                    val label = result.outcome.wireName()
                    val attrs = dims.toBuilder().put("outcome", label).put("stage", result.stage.wireName())
                    result.status?.takeIf { it in 100..599 }?.let { attrs.put("http.status_code", it.toLong()) }
                    result.transport?.let { attrs.put("kodex.transport", it) }
                    result.requestMode?.let { attrs.put("kodex.request.mode", it) }
                    result.webSocketFallbackReason?.let { attrs.put("kodex.ws.fallback_reason", it) }
                    result.webSocketCompression?.let { attrs.put("kodex.ws.compression", it) }
                    result.errorCode?.let { attrs.put("error.code", it) }
                    val metricAttrs = attrs.build()
                    attempt.setAllAttributes(metricAttrs)
                    if (result.transport == "ws_v2") {
                        attempt.setAttribute("http.request.method", "GET")
                    }
                    result.errorType?.let { attempt.setAttribute("error.type", it) }
                    result.errorParam?.let { attempt.setAttribute("error.param", it) }
                    (result.oaiRequestId ?: result.requestId)?.let { attempt.setAttribute("upstream.request_id", it) }
                    result.requestId?.let { attempt.setAttribute("upstream.x_request_id", it) }
                    result.oaiRequestId?.let { attempt.setAttribute("upstream.x_oai_request_id", it) }
                    result.cfRay?.let { attempt.setAttribute("upstream.cf_ray", it) }
                    result.requestFullRawBytes?.let { attempt.setAttribute("kodex.request.full_raw_bytes", it) }
                    result.requestRawBytes?.let { rawBytes ->
                        attempt.setAttribute("kodex.request.raw_bytes", rawBytes)
                        if (result.transport != "ws_v2") {
                            attempt.setAttribute("kodex.http.request.raw_bytes", rawBytes)
                        }
                    }
                    result.requestEncodedBytes?.let { attempt.setAttribute("kodex.http.request.encoded_bytes", it) }
                    result.requestEncoding?.let { attempt.setAttribute("kodex.http.request.encoding", it) }
                    result.responseEncoding?.let { attempt.setAttribute("kodex.http.response.encoding", it) }
                    result.compressionDowngradeReason?.let { attempt.setAttribute("kodex.http.compression.downgrade_reason", it) }
                    attempt.recordUsage(result.usage)
                    if (result.outcome != OpenAiCallOutcome.Success && result.outcome != OpenAiCallOutcome.Cancelled) {
                        attempt.setStatus(StatusCode.ERROR)
                        val failureMessage = result.errorMessage ?: result.exceptionMessage ?: buildString {
                            append("${result.stage.wireName()}: $label")
                            result.status?.let { append(" (HTTP $it)") }
                            result.errorCode?.let { append("; code=$it") }
                        }
                        diagnostics.emit(attempt.spanContext, context.get(diagnosticLocation), operation, label,
                            failureMessage, result.exceptionType, result.exceptionMessage)
                    }
                    providerAttemptCount.add(1, metricAttrs, context)
                    providerAttemptDuration.record(start.elapsedNow().inWholeNanoseconds / 1e9, metricAttrs, context)
                    attempt.end()
                }
            }
        }
    }
}

private fun Span.recordUsage(usage: TokenUsage?) {
    usage ?: return
    setAttribute("gen_ai.usage.input_tokens", usage.inputTokens)
    setAttribute("gen_ai.usage.output_tokens", usage.outputTokens)
}
