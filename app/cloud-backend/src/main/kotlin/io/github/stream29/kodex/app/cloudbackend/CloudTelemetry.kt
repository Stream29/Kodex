package io.github.stream29.kodex.app.cloudbackend

import io.github.oshai.kotlinlogging.KotlinLogging
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.app.backend.persistence.PostgresCapacity
import io.github.stream29.kodex.app.backend.persistence.readCapacity
import io.github.stream29.kodex.auth.isLoopbackHost
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.routing.Route
import io.ktor.util.AttributeKey
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.api.common.AttributeKey as OtelAttributeKey
import io.opentelemetry.api.common.Attributes
import io.opentelemetry.api.metrics.BatchCallback
import io.opentelemetry.api.metrics.DoubleHistogram
import io.opentelemetry.api.metrics.Meter
import io.opentelemetry.api.metrics.MeterBuilder
import io.opentelemetry.api.metrics.MeterProvider
import io.opentelemetry.api.metrics.LongCounter
import io.opentelemetry.api.metrics.LongCounterBuilder
import io.opentelemetry.api.metrics.ObservableDoubleGauge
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.nio.file.Path
import kotlin.time.Duration as KotlinDuration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

private val telemetryLogger = KotlinLogging.logger {}

private val HttpRequestClassKey: OtelAttributeKey<String> = OtelAttributeKey.stringKey("request_class")

/** Low-cardinality classification for `kodex.http.server.completions`. */
internal enum class HttpRequestClass(val wireValue: String) {
    TerminalReport("terminal_report"),
    FileTransfer("file_transfer"),
    Probe("probe"),
    Static("static"),
    Business("business"),
    Other("other");

    val attributes: Attributes = Attributes.of(HttpRequestClassKey, wireValue)
}

private class ActiveAgentsSnapshot(
    val runningCount: Long,
    val observedAtEpochMs: Long,
)

private class CapacitySnapshot(val sizes: PostgresCapacity, val observedAtEpochMs: Long)

private class HttpCallCompletion(private val telemetry: CloudTelemetry) {
    private val requestClass = AtomicReference(HttpRequestClass.Other)
    private val completed = AtomicBoolean(false)

    fun markClass(value: HttpRequestClass) {
        requestClass.set(value)
    }

    fun completeOnce() {
        if (completed.compareAndSet(false, true)) {
            telemetry.recordHttpCompletion(requestClass.get())
        }
    }
}

private val HttpCallCompletionKey = AttributeKey<HttpCallCompletion>("kodex-http-call-completion")

/** Wraps plugins and routing so every call entering Ktor completes once, regardless of outcome. */
internal fun Application.installCloudHttpCompletionTracking() {
    intercept(ApplicationCallPipeline.Setup) {
        val telemetry = CloudTelemetry.active()?.takeIf { it.httpMetricsEnabled } ?: return@intercept proceed()
        val completion = HttpCallCompletion(telemetry)
        call.attributes.put(HttpCallCompletionKey, completion)
        try {
            proceed()
        } finally {
            completion.completeOnce()
        }
    }
}

internal fun ApplicationCall.markHttpRequestClass(requestClass: HttpRequestClass) {
    attributes.getOrNull(HttpCallCompletionKey)?.markClass(requestClass)
}

/** Runs on the matched route before downstream handlers/auth so rejections retain classification. */
internal fun Route.markHttpRequestClass(requestClass: HttpRequestClass) {
    install(createRouteScopedPlugin("MarkHttpRequestClass-${requestClass.name}") {
        onCall { call ->
            call.markHttpRequestClass(requestClass)
        }
    })
}

/** Consumes the call's completion marker once (used on WebSocket upgrade entry). */
internal fun ApplicationCall.completeHttpRequest() {
    attributes.getOrNull(HttpCallCompletionKey)?.completeOnce()
}

/** Process-local, bounded telemetry assembly. Nothing in this class participates in readiness. */
internal class CloudTelemetry private constructor(
    private val sdk: OpenTelemetrySdk,
    val diagnostics: CloudTelemetryDiagnostics,
    val serviceRole: String,
    resource: Resource,
    profilingEnabled: Boolean,
    otlpToken: String?,
    pgCapacityEnabled: Boolean,
) : AutoCloseable {
    val openTelemetry: OpenTelemetry get() = sdk
    val tracer: Tracer = sdk.getTracer(SCOPE)
    val httpMetricsEnabled: Boolean = serviceRole == ROLE_API || serviceRole == ROLE_ALL
    private val meter = sdk.getMeter(SCOPE)
    private val requests: LongCounter? = if (httpMetricsEnabled) {
        meter.counterBuilder("kodex.http.server.requests").setUnit("{request}").build()
    } else {
        null
    }
    private val httpCompletions: LongCounter? = if (httpMetricsEnabled) {
        meter.counterBuilder("kodex.http.server.completions").setUnit("{request}").build()
    } else {
        null
    }
    private val activeAgentsSnapshot = AtomicReference<ActiveAgentsSnapshot?>(null)
    private val capacitySnapshot = AtomicReference<CapacitySnapshot?>(null)
    private val capacityCallback = if (pgCapacityEnabled && serviceRole == ROLE_WORKER) {
        val database = meter.gaugeBuilder("kodex.capacity.database").ofLongs().setUnit("By").buildObserver()
        val commits = meter.gaugeBuilder("kodex.capacity.agent_commits").ofLongs().setUnit("By").buildObserver()
        val observed = meter.gaugeBuilder("kodex.capacity.observed_at").setUnit("s").buildObserver()
        meter.batchCallback({
            val snapshot = capacitySnapshot.get() ?: return@batchCallback
            database.record(snapshot.sizes.databaseBytes)
            commits.record(snapshot.sizes.agentCommitsBytes)
            observed.record(snapshot.observedAtEpochMs / 1000.0)
        }, database, commits, observed)
    } else null
    private val lastSampleWarnNanos = AtomicLong(System.nanoTime() - SAMPLE_WARN_INTERVAL_NANOS)
    private val agentsRunningGauge = meter.gaugeBuilder("kodex.agents.running")
        .ofLongs()
        .setUnit("{agent}")
        .buildObserver()
    private val agentsObservedAtGauge = meter.gaugeBuilder("kodex.agents.observed_at")
        .setUnit("s")
        .buildObserver()
    private val activeAgentsCallback: BatchCallback = meter.batchCallback(
        {
            // Read the immutable snapshot once so both gauges always describe the same sample.
            val snapshot = activeAgentsSnapshot.get() ?: return@batchCallback
            agentsRunningGauge.record(snapshot.runningCount)
            agentsObservedAtGauge.record(snapshot.observedAtEpochMs / 1000.0)
        },
        agentsRunningGauge,
        agentsObservedAtGauge,
    )
    private val heartbeatGauge: ObservableDoubleGauge = meter.gaugeBuilder("kodex.telemetry.heartbeat")
        .setUnit("s")
        .buildWithCallback { measurement ->
            measurement.record(System.currentTimeMillis() / 1000.0)
        }
    private val sseFirstFrame: DoubleHistogram? = if (httpMetricsEnabled) {
        meter.histogramBuilder("kodex.sse.handshake_to_first_business_frame")
            .setExplicitBucketBoundariesAdvice(listOf(0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0))
            .setUnit("s").build()
    } else {
        null
    }
    private val sseDuration: DoubleHistogram? = if (httpMetricsEnabled) {
        meter.histogramBuilder("kodex.sse.connection.duration")
            .setExplicitBucketBoundariesAdvice(listOf(1.0, 5.0, 15.0, 60.0, 300.0, 900.0, 1800.0, 3600.0, 14400.0))
            .setUnit("s").build()
    } else {
        null
    }
    val providerAttemptCount = meter.counterBuilder("kodex.provider.attempts").setUnit("{attempt}").build()
    val providerAttemptDuration = meter.histogramBuilder("kodex.provider.attempt.duration")
        .setExplicitBucketBoundariesAdvice(listOf(0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0))
        .setUnit("s").build()
    val enqueueWait = meter.histogramBuilder("kodex.turn.enqueue.wait")
        .setExplicitBucketBoundariesAdvice(listOf(0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 5.0, 10.0, 25.0, 30.0, 50.0))
        .setUnit("s").build()
    val executionDuration = meter.histogramBuilder("kodex.turn.execution.duration")
        .setExplicitBucketBoundariesAdvice(listOf(0.1, 0.5, 1.0, 2.5, 5.0, 10.0, 30.0, 60.0, 100.0, 180.0, 600.0, 1800.0, 5000.0))
        .setUnit("s").build()
    val modelCalls = meter.counterBuilder("kodex.model.calls").setUnit("{call}").build()
    val turns = meter.counterBuilder("kodex.turns").setUnit("{turn}").build()
    private val webPushEvents = meter.counterBuilder("kodex.web_push.events").setUnit("{event}").build()
    val controlObserver = controlEnqueueObserver()
    val turnObserver = turnExecutionObserver()
    val transportObserver = modelTransportObserver()

    init {
        if (httpCompletions != null) {
            for (requestClass in HttpRequestClass.entries) {
                httpCompletions.add(0L, requestClass.attributes, Context.root())
            }
        }
    }

    private val profiling = if (!profilingEnabled) null else try {
        CloudJfrProfiling.start(meter, resource, otlpToken)
    } catch (_: Throwable) {
        // Configuration exceptions can contain secrets or full URIs. Keep ordinary telemetry live.
        telemetryLogger.warn { "JFR profiling unavailable; continuing without profiles" }
        null
    }

    fun recordHttpCompletion(requestClass: HttpRequestClass) {
        httpCompletions?.add(1L, requestClass.attributes, Context.root())
    }

    fun recordWebPush(outcome: WebPushOutcome) {
        val attributes = Attributes.of(OtelAttributeKey.stringKey("outcome"), outcome.name.lowercase())
        webPushEvents.add(1L, attributes, Context.root())
    }

    fun startCapacitySampling(scope: CoroutineScope, database: PostgresDatabase) {
        if (capacityCallback == null) return
        scope.launch(CoroutineName("kodex-otel-capacity-sampler")) {
            var lastWarning = TimeSource.Monotonic.markNow() - 300.seconds
            while (isActive) {
                val started = TimeSource.Monotonic.markNow()
                try {
                    val sizes = withTimeoutOrNull(5.seconds) { database.readCapacity() }
                    currentCoroutineContext().ensureActive()
                    // Borrowing or JDBC cleanup can finish after the cooperative deadline.
                    check(sizes != null && started.elapsedNow() < 5.seconds)
                    capacitySnapshot.set(CapacitySnapshot(sizes, System.currentTimeMillis()))
                } catch (failure: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (lastWarning.elapsedNow() >= 300.seconds) {
                        lastWarning = TimeSource.Monotonic.markNow()
                        telemetryLogger.warn { "PG capacity sample failed (${failure.javaClass.simpleName})" }
                    }
                }
                delay(60.seconds)
            }
        }
    }

    /** Samples deduplicated active agents off the request and export callbacks; failures leave the snapshot unchanged. */
    fun startActiveAgentsSampling(
        scope: CoroutineScope,
        interval: KotlinDuration = ACTIVE_AGENTS_SAMPLE_INTERVAL,
        timeout: KotlinDuration = ACTIVE_AGENTS_SAMPLE_TIMEOUT,
        sampleActiveAgents: suspend () -> Int,
    ): Job {
        require(interval > KotlinDuration.ZERO) { "Active agent sampling interval must be positive, got $interval." }
        require(timeout > KotlinDuration.ZERO) { "Active agent sampling timeout must be positive, got $timeout." }
        return scope.launch(CoroutineName("kodex-otel-active-agents-sampler")) {
            while (currentCoroutineContext().isActive) {
                val started = TimeSource.Monotonic.markNow()
                try {
                    val count = withTimeoutOrNull(timeout) { sampleActiveAgents() }
                    if (count != null && count >= 0) {
                        activeAgentsSnapshot.set(ActiveAgentsSnapshot(count.toLong(), System.currentTimeMillis()))
                    } else if (shouldWarnSampleFailure()) {
                        telemetryLogger.warn {
                            if (count == null) "Active agents telemetry sample timed out after $timeout"
                            else "Active agents telemetry sample returned negative count ($count)"
                        }
                    }
                } catch (failure: Exception) {
                    // A cancelled store operation can fail independently of the sampler's owner.
                    currentCoroutineContext().ensureActive()
                    if (shouldWarnSampleFailure()) {
                        telemetryLogger.warn { "Active agents telemetry sample failed (${failure.javaClass.simpleName})" }
                    }
                }
                val remaining = interval - started.elapsedNow()
                if (remaining > KotlinDuration.ZERO) {
                    delay(remaining)
                }
            }
        }
    }

    private fun shouldWarnSampleFailure(): Boolean {
        val now = System.nanoTime()
        while (true) {
            val previous = lastSampleWarnNanos.get()
            if (now - previous < SAMPLE_WARN_INTERVAL_NANOS) return false
            if (lastSampleWarnNanos.compareAndSet(previous, now)) return true
        }
    }

    fun observe(event: BusinessObservationEvent, context: Context, connectionSeconds: Double?) {
        if (!httpMetricsEnabled) return
        if (event.stage == BusinessStage.FirstSse && connectionSeconds != null) {
            sseFirstFrame?.record(connectionSeconds, Attributes.builder().put("route", event.route)
                .put("outcome", "first_frame").build(), context)
        }
        if (event.stage == BusinessStage.End) {
            requests?.add(1, Attributes.builder().put("route", event.route)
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
                    sseFirstFrame?.record(connectionSeconds, Attributes.builder().put("route", event.route)
                        .put("outcome", "terminated_before_first_frame").build(), context)
                }
                sseDuration?.record(connectionSeconds, Attributes.builder().put("route", event.route)
                    .put("first_business_frame", event.firstFrameObserved)
                    .put("termination_reason", when (event.outcome) {
                        BusinessOutcome.Ok, BusinessOutcome.Eof -> "completed"
                        BusinessOutcome.Error -> if (event.isExpectedStaleCursor()) "stale_cursor" else "error"
                        BusinessOutcome.Cancelled -> "cancelled"
                        BusinessOutcome.Revoked -> "revoked"
                        BusinessOutcome.Expired -> "expired"
                        BusinessOutcome.Timeout, BusinessOutcome.SlowWriter -> "timeout"
                    }).build(), context)
            }
        }
    }

    override fun close() {
        runCleanupIsolated { profiling?.close() }
        clear(this)
        // Flush traces and local diagnostics while the meter can still record failures. Never wait indefinitely at shutdown.
        runCleanupIsolated { sdk.sdkTracerProvider.shutdown().join(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        runCleanupIsolated { diagnostics.close() }
        runCleanupIsolated { sdk.sdkMeterProvider.shutdown().join(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS) }
        runCleanupIsolated { profiling?.closeCallback() }
        runCleanupIsolated { activeAgentsCallback.close() }
        runCleanupIsolated { capacityCallback?.close() }
        runCleanupIsolated { heartbeatGauge.close() }
    }

    companion object {
        const val ROLE_API = "api"
        const val ROLE_WORKER = "worker"
        const val ROLE_ALL = "all"
        private val ALLOWED_SERVICE_ROLES = setOf(ROLE_API, ROLE_WORKER, ROLE_ALL)
        private const val SCOPE = "io.github.stream29.kodex.cloud-backend"
        private const val SHUTDOWN_TIMEOUT_SECONDS = 4L
        private val ACTIVE_AGENTS_SAMPLE_INTERVAL: KotlinDuration = 10.seconds
        private val ACTIVE_AGENTS_SAMPLE_TIMEOUT: KotlinDuration = 5.seconds
        private val SAMPLE_WARN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(60)
        private val current = AtomicReference<CloudTelemetry?>(null)
        fun active(): CloudTelemetry? = current.get()

        private fun runCleanupIsolated(block: () -> Unit) {
            try {
                block()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Throwable) {
            }
        }

        private fun runCleanupWithSuppressed(primary: Throwable, cleanup: (() -> Unit)?) {
            if (cleanup == null) return
            try {
                cleanup()
            } catch (cleanupFailure: Throwable) {
                if (cleanupFailure is InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                if (cleanupFailure !== primary) {
                    primary.addSuppressed(cleanupFailure)
                }
            }
        }

        @Synchronized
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
            profilingEnabled: Boolean = false,
            serviceRole: String = ROLE_ALL,
            pgCapacityEnabled: Boolean = false,
        ): CloudTelemetry? {
            if (!enabled) return null
            val normalizedRole = serviceRole.trim().lowercase()
            require(normalizedRole in ALLOWED_SERVICE_ROLES) {
                "Telemetry serviceRole must be one of $ALLOWED_SERVICE_ROLES, got '$serviceRole'."
            }
            require(rootSampleRatio.isFinite() && rootSampleRatio in 0.0..1.0) {
                "KODEX_OTEL_ROOT_SAMPLE_RATIO must be a finite number between 0.0 and 1.0, got $rootSampleRatio."
            }
            require(spanQueueSize > 0) {
                "Telemetry spanQueueSize must be positive, got $spanQueueSize."
            }
            require(metricInterval > Duration.ZERO) {
                "Telemetry metricInterval must be positive, got $metricInterval."
            }
            val trimmedEndpoint = endpoint?.trim().orEmpty()
            require(trimmedEndpoint.isNotEmpty()) {
                "KODEX_OTEL_EXPORTER_OTLP_ENDPOINT is required when telemetry is enabled."
            }
            val uri = URI.create(trimmedEndpoint)
            require(uri.rawQuery == null && uri.rawFragment == null) {
                "OTLP endpoint must not include a query string or fragment."
            }
            val host = uri.host
            require(!host.isNullOrBlank()) {
                "OTLP endpoint must include a host."
            }
            val scheme = uri.scheme?.lowercase()
            require(scheme == "https" || (scheme == "http" && isLoopbackHost(host))) {
                "OTLP endpoint must use HTTPS except for loopback development/test receivers."
            }
            val normalizedEndpoint = "$scheme://${uri.rawAuthority}${uri.rawPath.orEmpty().trimEnd('/')}"
            check(current.get() == null) { "Cloud telemetry is already active in this process." }
            val resource = Resource.getDefault().merge(Resource.create(Attributes.builder()
                .put("service.name", "kodex-cloud-backend")
                .put("service.instance.id", UUID.randomUUID().toString())
                .put("service.version", version)
                .put("service.role", normalizedRole)
                .put("deployment.environment.name", environment)
                .build()))

            var traceCleanup: (() -> Unit)? = null
            var metricCleanup: (() -> Unit)? = null
            var diagnosticsCleanup: (() -> Unit)? = null
            try {
                val spanExporter = OtlpHttpSpanExporter.builder().setEndpoint("$normalizedEndpoint/v1/traces")
                    .setTimeout(Duration.ofSeconds(3)).apply {
                        if (!bearerToken.isNullOrBlank()) addHeader("Authorization", "Bearer $bearerToken")
                    }.build()
                traceCleanup = { spanExporter.shutdown().join(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS) }

                val metricExporter = OtlpHttpMetricExporter.builder().setEndpoint("$normalizedEndpoint/v1/metrics")
                    .setTimeout(Duration.ofSeconds(3)).apply {
                        if (!bearerToken.isNullOrBlank()) addHeader("Authorization", "Bearer $bearerToken")
                    }.build()
                metricCleanup = { metricExporter.shutdown().join(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS) }

                val metricReader = PeriodicMetricReader.builder(metricExporter)
                    .setInterval(metricInterval).build()
                metricCleanup = { metricReader.shutdown().join(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS) }

                val meterProvider = SdkMeterProvider.builder().setResource(resource)
                    .registerMetricReader(metricReader)
                    .build()
                metricCleanup = { meterProvider.shutdown().join(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS) }

                val dropped = meterProvider.get(SCOPE).counterBuilder("kodex.telemetry.dropped").setUnit("{item}").build()
                val failureAttrs = Attributes.builder().put("signal", "traces").put("reason", "export_failure").build()
                val countingExporter = object : SpanExporter by spanExporter {
                    override fun export(spans: Collection<SpanData>) = spanExporter.export(spans).also { receipt ->
                        val count = spans.size.toLong()
                        receipt.whenComplete { if (!receipt.isSuccess) dropped.add(count, failureAttrs, Context.root()) }
                    }
                }
                val spanProcessor = BatchSpanProcessor.builder(countingExporter)
                    .setMeterProvider(queueDropMeter(meterProvider, dropped))
                    .setMaxQueueSize(spanQueueSize).setMaxExportBatchSize(minOf(256, spanQueueSize))
                    .setScheduleDelay(1, TimeUnit.SECONDS)
                    .setExporterTimeout(3, TimeUnit.SECONDS).build()
                traceCleanup = { spanProcessor.shutdown().join(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS) }

                val tracerProvider = SdkTracerProvider.builder()
                    .setResource(resource)
                    .setSampler(Sampler.parentBased(Sampler.traceIdRatioBased(rootSampleRatio)))
                    .addSpanProcessor(spanProcessor)
                    .build()
                traceCleanup = { tracerProvider.shutdown().join(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS) }

                val sdk = OpenTelemetrySdk.builder().setTracerProvider(tracerProvider)
                    .setMeterProvider(meterProvider)
                    .setPropagators(ContextPropagators.create(W3CTraceContextPropagator.getInstance()))
                    .build()
                val diagnostics = CloudTelemetryDiagnostics(diagnosticDirectory, dropped)
                diagnosticsCleanup = { diagnostics.close() }

                val instance = CloudTelemetry(
                    sdk, diagnostics, normalizedRole, resource, profilingEnabled, bearerToken, pgCapacityEnabled,
                )
                current.set(instance)
                return instance
            } catch (failure: Throwable) {
                runCleanupWithSuppressed(failure, traceCleanup)
                runCleanupWithSuppressed(failure, diagnosticsCleanup)
                runCleanupWithSuppressed(failure, metricCleanup)
                throw failure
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
                                    if (attributes[OtelAttributeKey.booleanKey("dropped")] == true) {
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
