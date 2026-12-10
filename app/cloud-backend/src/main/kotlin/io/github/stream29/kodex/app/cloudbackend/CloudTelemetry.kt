package io.github.stream29.kodex.app.cloudbackend

import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.metrics.Meter
import io.opentelemetry.api.metrics.MeterBuilder
import io.opentelemetry.api.metrics.MeterProvider
import io.opentelemetry.api.metrics.LongCounter
import io.opentelemetry.api.metrics.LongCounterBuilder
import io.opentelemetry.api.trace.Tracer
import io.opentelemetry.api.trace.propagation.W3CTraceContextPropagator
import io.opentelemetry.context.propagation.ContextPropagators
import io.opentelemetry.context.Context
import io.opentelemetry.exporter.otlp.http.metrics.OtlpHttpMetricExporter
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.resources.Resource
import io.opentelemetry.sdk.trace.SdkTracerProvider
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor
import io.opentelemetry.sdk.trace.export.SpanExporter
import io.opentelemetry.sdk.trace.data.SpanData
import io.opentelemetry.sdk.trace.samplers.Sampler
import io.opentelemetry.sdk.metrics.SdkMeterProvider
import io.opentelemetry.sdk.metrics.export.PeriodicMetricReader
import java.net.URI
import java.time.Duration
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.nio.file.Path

/** Process-local, bounded telemetry assembly. Nothing in this class participates in readiness. */
internal class CloudTelemetry private constructor(
    private val sdk: OpenTelemetrySdk,
    val diagnostics: CloudTelemetryDiagnostics,
) : AutoCloseable {
    val openTelemetry: OpenTelemetry get() = sdk
    val tracer: Tracer = sdk.getTracer(SCOPE)
    private val meter = sdk.getMeter(SCOPE)
    private val requests = meter.counterBuilder("kodex.http.server.requests").setUnit("{request}").build()
    private val sseFirstFrame = meter.histogramBuilder("kodex.sse.handshake_to_first_business_frame").setUnit("s").build()
    private val sseDuration = meter.histogramBuilder("kodex.sse.connection.duration").setUnit("s").build()
    val providerAttemptCount = meter.counterBuilder("kodex.provider.attempts").setUnit("{attempt}").build()
    val providerAttemptDuration = meter.histogramBuilder("kodex.provider.attempt.duration")
        .setExplicitBucketBoundariesAdvice(listOf(0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0))
        .setUnit("s").build()
    val enqueueWait = meter.histogramBuilder("kodex.turn.enqueue.wait").setUnit("s").build()
    val executionDuration = meter.histogramBuilder("kodex.turn.execution.duration").setUnit("s").build()
    val modelCalls = meter.counterBuilder("kodex.model.calls").setUnit("{call}").build()
    val turns = meter.counterBuilder("kodex.turns").setUnit("{turn}").build()
    val controlObserver = controlEnqueueObserver()
    val turnObserver = turnExecutionObserver()
    val transportObserver = modelTransportObserver()

    fun observe(event: BusinessObservationEvent, context: Context, connectionSeconds: Double?) {
        if (event.stage == BusinessStage.FirstSse && connectionSeconds != null) {
            sseFirstFrame.record(connectionSeconds, Attributes.builder().put("route", event.route)
                .put("outcome", "first_frame").build(), context)
        }
        if (event.stage == BusinessStage.End) {
            requests.add(1, Attributes.builder().put("route", event.route)
                .put("method", event.method)
                .put("outcome", when {
                    event.outcome == BusinessOutcome.Cancelled -> "cancelled"
                    event.status in 400..499 -> "client_error"
                    event.outcome == BusinessOutcome.Ok || event.outcome == BusinessOutcome.Eof -> "success"
                    else -> "server_error"
                })
                .put("status_code", (event.status ?: 0).toLong())
                .build(), context)
            if (event.sse && connectionSeconds != null) {
                if (!event.firstFrameObserved) {
                    sseFirstFrame.record(connectionSeconds, Attributes.builder().put("route", event.route)
                        .put("outcome", "terminated_before_first_frame").build(), context)
                }
                sseDuration.record(connectionSeconds, Attributes.builder().put("route", event.route)
                    .put("first_business_frame", event.firstFrameObserved)
                    .put("termination_reason", when (event.outcome) {
                        BusinessOutcome.Ok, BusinessOutcome.Eof -> "completed"
                        BusinessOutcome.Error -> "error"
                        BusinessOutcome.Cancelled -> "cancelled"
                        BusinessOutcome.Revoked -> "revoked"
                        BusinessOutcome.Expired -> "expired"
                        BusinessOutcome.Timeout, BusinessOutcome.SlowWriter -> "timeout"
                    }).build(), context)
            }
        }
    }

    override fun close() {
        clear(this)
        // Flush traces while the meter can still record failures. Never wait indefinitely at shutdown.
        runCatching { sdk.sdkTracerProvider.shutdown().join(4, TimeUnit.SECONDS) }
        runCatching { sdk.sdkMeterProvider.shutdown().join(4, TimeUnit.SECONDS) }
        runCatching { diagnostics.close() }
    }

    companion object {
        private const val SCOPE = "io.github.stream29.kodex.cloud-backend"
        private val current = AtomicReference<CloudTelemetry?>(null)
        fun active(): CloudTelemetry? = current.get()

        fun create(
            enabled: Boolean,
            endpoint: String?,
            bearerToken: String?,
            version: String,
            environment: String,
            diagnosticDirectory: Path = Path.of(System.getProperty("user.home"), ".kodex", "otel-diagnostics"),
            rootSampleRatio: Double = 1.0,
            spanQueueSize: Int = 2048,
            metricInterval: Duration = Duration.ofSeconds(10),
        ): CloudTelemetry? {
            if (!enabled) return null
            require(!endpoint.isNullOrBlank()) { "KODEX_OTEL_EXPORTER_OTLP_ENDPOINT is required when telemetry is enabled." }
            val uri = URI(endpoint)
            val isLoopback = uri.host in setOf("127.0.0.1", "localhost", "[::1]")
            require(uri.scheme == "https" || (uri.scheme == "http" && isLoopback)) {
                "OTLP endpoint must use HTTPS except for loopback development/test receivers."
            }
            val resource = Resource.getDefault().merge(Resource.create(Attributes.builder()
                .put("service.name", "kodex-cloud-backend")
                .put("service.instance.id", UUID.randomUUID().toString())
                .put("service.version", version)
                .put("deployment.environment.name", environment)
                .build()))
            val normalizedEndpoint = endpoint.trimEnd('/')
            val spanExporter = OtlpHttpSpanExporter.builder().setEndpoint("$normalizedEndpoint/v1/traces")
                .setTimeout(Duration.ofSeconds(3)).apply {
                    if (!bearerToken.isNullOrBlank()) addHeader("Authorization", "Bearer $bearerToken")
                }.build()
            val metricExporter = OtlpHttpMetricExporter.builder().setEndpoint("$normalizedEndpoint/v1/metrics")
                .setTimeout(Duration.ofSeconds(3)).apply {
                    if (!bearerToken.isNullOrBlank()) addHeader("Authorization", "Bearer $bearerToken")
                }.build()
            val meterProvider = SdkMeterProvider.builder().setResource(resource)
                .registerMetricReader(PeriodicMetricReader.builder(metricExporter)
                    .setInterval(metricInterval).build())
                .build()
            val dropped = meterProvider.get(SCOPE).counterBuilder("kodex.telemetry.dropped").setUnit("{item}").build()
            val failureAttrs = Attributes.builder().put("signal", "traces").put("reason", "export_failure").build()
            val countingExporter = object : SpanExporter by spanExporter {
                override fun export(spans: Collection<SpanData>) = spanExporter.export(spans).also { receipt ->
                    val count = spans.size.toLong()
                    receipt.whenComplete { if (!receipt.isSuccess) dropped.add(count, failureAttrs, Context.root()) }
                }
            }
            val tracerProvider = SdkTracerProvider.builder()
                .setResource(resource)
                .setSampler(Sampler.parentBased(Sampler.traceIdRatioBased(rootSampleRatio)))
                .addSpanProcessor(BatchSpanProcessor.builder(countingExporter)
                    .setMeterProvider(queueDropMeter(meterProvider, dropped))
                    .setMaxQueueSize(spanQueueSize).setMaxExportBatchSize(minOf(256, spanQueueSize))
                    .setScheduleDelay(1, TimeUnit.SECONDS)
                    .setExporterTimeout(3, TimeUnit.SECONDS).build())
                .build()
            val sdk = OpenTelemetrySdk.builder().setTracerProvider(tracerProvider)
                .setMeterProvider(meterProvider)
                .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
                .build()
            return CloudTelemetry(sdk, CloudTelemetryDiagnostics(diagnosticDirectory)).also {
                check(current.compareAndSet(null, it)) { "Cloud telemetry is already active in this process." }
            }
        }

        fun clear(instance: CloudTelemetry) { current.compareAndSet(instance, null) }
    }
}

/** OTel 1.49 BatchSpanProcessor signals bounded queue rejection via processedSpans{dropped=true}. */
private fun queueDropMeter(provider: MeterProvider, dropped: LongCounter): MeterProvider = MeterProvider { name ->
    val builder = provider.meterBuilder(name)
    val queueAttrs = Attributes.builder().put("signal", "traces").put("reason", "queue_full").build()
    object : MeterBuilder by builder {
        override fun build(): Meter {
            val meter = builder.build()
            return object : Meter by meter {
                override fun counterBuilder(name: String): LongCounterBuilder {
                    val counterBuilder = meter.counterBuilder(name)
                    if (name != "processedSpans") return counterBuilder
                    return object : LongCounterBuilder by counterBuilder {
                        override fun setUnit(unit: String) = apply { counterBuilder.setUnit(unit) }
                        override fun setDescription(description: String) = apply { counterBuilder.setDescription(description) }
                        override fun build(): LongCounter {
                            val original = counterBuilder.build()
                            return object : LongCounter by original {
                                override fun add(value: Long, attributes: Attributes) {
                                    original.add(value, attributes, Context.root())
                                    if (attributes[AttributeKey.booleanKey("dropped")] == true) {
                                        dropped.add(value, queueAttrs, Context.root())
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
