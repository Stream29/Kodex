package io.github.stream29.kodex.app.cloudbackend

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest
import io.opentelemetry.proto.common.v1.KeyValue
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val BusinessLoggerName: String = "io.github.stream29.kodex.app.cloudbackend.CloudBusinessRoutes"

private inline fun withCapturedBusinessLogs(
    level: Level,
    block: (ListAppender<ILoggingEvent>) -> Unit,
) {
    val context = LoggerFactory.getILoggerFactory() as LoggerContext
    val root = context.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
    val business = context.getLogger(BusinessLoggerName)
    val savedBusinessLevel = business.level
    val savedRootLevel = root.level
    val capture = ListAppender<ILoggingEvent>().apply {
        this.context = context
        start()
    }
    root.addAppender(capture)
    business.level = level
    try {
        block(capture)
    } finally {
        business.level = savedBusinessLevel
        root.level = savedRootLevel
        root.detachAppender(capture)
        capture.stop()
    }
}

private fun businessEvent(
    stage: BusinessStage = BusinessStage.End,
    outcome: BusinessOutcome = BusinessOutcome.Ok,
    elapsedMs: Long = 12L,
    status: Int? = 200,
    code: BusinessErrorCode? = null,
    sseLimit: BusinessSseLimitReason? = null,
    proto: String? = "h2",
    enc: String? = "identity",
    responseBytes: Long? = 2L,
    writeToMs: Long? = 0L,
    respondMs: Long? = 12L,
    writeFailure: String? = "none",
    operation: String = "A68",
    route: String = "/api/agents/{agentId}/history",
    requestId: String = "request-id",
): BusinessObservationEvent = BusinessObservationEvent(
    operation = operation,
    route = route,
    requestId = requestId,
    stage = stage,
    outcome = outcome,
    elapsedMs = elapsedMs,
    status = status,
    code = code,
    sseLimit = sseLimit,
    proto = proto,
    enc = enc,
    responseBytes = responseBytes,
    writeToMs = writeToMs,
    respondMs = respondMs,
    writeFailure = writeFailure,
)

private class InProcessOtlpCollector : AutoCloseable {
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        this.executor = this@InProcessOtlpCollector.executor
    }
    val endpoint: String = "http://127.0.0.1:${server.address.port}"
    val traces: MutableList<ExportTraceServiceRequest> = CopyOnWriteArrayList()
    val metrics: MutableList<ExportMetricsServiceRequest> = CopyOnWriteArrayList()

    init {
        server.createContext("/v1/traces") { exchange ->
            exchange.use {
                val body = it.requestBody.readAllBytes()
                traces += ExportTraceServiceRequest.parseFrom(body)
                it.sendResponseHeaders(200, -1)
            }
        }
        server.createContext("/v1/metrics") { exchange ->
            exchange.use {
                val body = it.requestBody.readAllBytes()
                metrics += ExportMetricsServiceRequest.parseFrom(body)
                it.sendResponseHeaders(200, -1)
            }
        }
        server.start()
    }

    fun requestCountsByStatus(): Map<Long, Long> {
        val counts = mutableMapOf<Long, Long>()
        for (request in metrics) {
            for (resource in request.resourceMetricsList) {
                for (scope in resource.scopeMetricsList) {
                    for (metric in scope.metricsList) {
                        if (metric.name != "kodex.http.server.requests") continue
                        for (point in metric.sum.dataPointsList) {
                            val status = point.attributesList.longAttr("status_code") ?: 0L
                            counts[status] = (counts[status] ?: 0L) + point.asInt
                        }
                    }
                }
            }
        }
        return counts
    }

    fun histogramCount(name: String): Long = metrics.sumOf { request ->
        request.resourceMetricsList.sumOf { resource ->
            resource.scopeMetricsList.sumOf { scope ->
                scope.metricsList.filter { it.name == name }.sumOf { metric ->
                    metric.histogram.dataPointsList.sumOf { it.count }
                }
            }
        }
    }

    fun businessObservationSpanEvents(): List<Pair<String, String>> = traces.flatMap { request ->
        request.resourceSpansList.flatMap { resource ->
            resource.scopeSpansList.flatMap { scope ->
                scope.spansList.flatMap { span ->
                    span.eventsList
                        .filter { it.name == "business.observation" }
                        .map { event ->
                            val stage = event.attributesList.stringAttr("kodex.stage").orEmpty()
                            val outcome = event.attributesList.stringAttr("kodex.outcome").orEmpty()
                            stage to outcome
                        }
                }
            }
        }
    }

    override fun close() {
        server.stop(0)
        executor.close()
    }
}

private fun List<KeyValue>.stringAttr(key: String): String? =
    firstOrNull { it.key == key }?.value?.stringValue

private fun List<KeyValue>.longAttr(key: String): Long? =
    firstOrNull { it.key == key }?.value?.intValue

val businessObservationLoggingTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("severity matrix covers all stages, outcomes, 999/1000/null thresholds, slow cancels and SSE limits") {
        withCapturedBusinessLogs(Level.DEBUG) { capture ->
            // Non-terminal intermediate stages are always DEBUG regardless of outcome or elapsed time.
            val intermediateStages = listOf(
                BusinessStage.Auth,
                BusinessStage.Admission,
                BusinessStage.Handler,
                BusinessStage.Daemon,
                BusinessStage.FirstSse,
            )
            for (stage in intermediateStages) {
                for (outcome in BusinessOutcome.entries) {
                    logBusinessObservation(
                        businessEvent(
                            stage = stage,
                            outcome = outcome,
                            elapsedMs = 2_500L,
                            respondMs = 2_500L,
                            proto = null,
                        ),
                    )
                    val record = capture.list.removeLast()
                    assertEquals(Level.DEBUG, record.level, "stage=$stage outcome=$outcome")
                    assertTrue("stage=$stage outcome=$outcome" in record.formattedMessage)
                    assertFalse(" proto=" in record.formattedMessage)
                }
            }

            // SseTerminalWrite rate/backpressure limits are WARN (SlowWriter and Busy reasons).
            val limitedEvents = listOf(
                businessEvent(
                    stage = BusinessStage.SseTerminalWrite,
                    outcome = BusinessOutcome.SlowWriter,
                    elapsedMs = 10L,
                    code = BusinessErrorCode.DEADLINE_EXCEEDED,
                    sseLimit = BusinessSseLimitReason.SlowWriter,
                    proto = null,
                ),
                businessEvent(
                    stage = BusinessStage.SseTerminalWrite,
                    outcome = BusinessOutcome.Error,
                    elapsedMs = 10L,
                    code = BusinessErrorCode.BUSY,
                    sseLimit = BusinessSseLimitReason.FrameBudget,
                    proto = null,
                ),
                businessEvent(
                    stage = BusinessStage.SseTerminalWrite,
                    outcome = BusinessOutcome.Error,
                    elapsedMs = 10L,
                    code = BusinessErrorCode.BUSY,
                    sseLimit = BusinessSseLimitReason.CredentialFull,
                    proto = null,
                ),
                businessEvent(
                    stage = BusinessStage.SseTerminalWrite,
                    outcome = BusinessOutcome.Error,
                    elapsedMs = 10L,
                    code = BusinessErrorCode.BUSY,
                    sseLimit = BusinessSseLimitReason.InstanceFull,
                    proto = null,
                ),
            )
            for (event in limitedEvents) {
                logBusinessObservation(event)
                val record = capture.list.removeLast()
                assertEquals(Level.WARN, record.level, "sseLimit=${event.sseLimit}")
                assertTrue("sseLimit=${event.sseLimit}" in record.formattedMessage)
            }

            // End with non-(Ok, Eof, Cancelled) outcomes is always WARN even when fast.
            val warnOutcomes = listOf(
                BusinessOutcome.Error,
                BusinessOutcome.Timeout,
                BusinessOutcome.Revoked,
                BusinessOutcome.Expired,
                BusinessOutcome.SlowWriter,
            )
            for (outcome in warnOutcomes) {
                logBusinessObservation(
                    businessEvent(
                        stage = BusinessStage.End,
                        outcome = outcome,
                        elapsedMs = 5L,
                        status = 500,
                        code = BusinessErrorCode.INTERNAL,
                        respondMs = null,
                    ),
                )
                val record = capture.list.removeLast()
                assertEquals(Level.WARN, record.level, "End outcome=$outcome")
            }

            // End with Ok, Eof, Cancelled: 999 vs 1000 vs null threshold boundaries for both elapsedMs and respondMs.
            val thresholdCases = listOf(
                Triple(999L, null, Level.DEBUG),
                Triple(999L, 999L, Level.DEBUG),
                Triple(1_000L, null, Level.INFO),
                Triple(1_000L, 999L, Level.INFO),
                Triple(999L, 1_000L, Level.INFO),
                Triple(0L, 1_000L, Level.INFO),
            )
            for (outcome in listOf(BusinessOutcome.Ok, BusinessOutcome.Eof, BusinessOutcome.Cancelled)) {
                for ((elapsedMs, respondMs, expectedLevel) in thresholdCases) {
                    logBusinessObservation(
                        businessEvent(
                            stage = BusinessStage.End,
                            outcome = outcome,
                            elapsedMs = elapsedMs,
                            respondMs = respondMs,
                            status = 200,
                            code = null,
                        ),
                    )
                    val record = capture.list.removeLast()
                    assertEquals(
                        expectedLevel,
                        record.level,
                        "End outcome=$outcome elapsedMs=$elapsedMs respondMs=$respondMs",
                    )
                }
            }
        }
    }

    test("End logs keep fast Ok concise, include all six diagnostic fields with defaults when slow or non-Ok, and hide secrets") {
        withCapturedBusinessLogs(Level.DEBUG) { capture ->
            // Fast Ok with proto present remains concise.
            logBusinessObservation(
                businessEvent(
                    stage = BusinessStage.End,
                    outcome = BusinessOutcome.Ok,
                    elapsedMs = 999L,
                    respondMs = 999L,
                    proto = "h2",
                    enc = "gzip",
                    responseBytes = 1024L,
                    writeToMs = 4L,
                    writeFailure = "none",
                ),
            )
            val fast = capture.list.removeLast()
            assertEquals(Level.DEBUG, fast.level)
            assertTrue(fast.formattedMessage.endsWith("stage=End outcome=Ok elapsedMs=999 status=200 code=null"))
            assertFalse(" proto=" in fast.formattedMessage)

            // Slow Ok via elapsedMs=1000 with null diagnostic fields preserves defaults.
            logBusinessObservation(
                businessEvent(
                    stage = BusinessStage.End,
                    outcome = BusinessOutcome.Ok,
                    elapsedMs = 1_000L,
                    proto = "h2",
                    enc = null,
                    responseBytes = null,
                    writeToMs = null,
                    respondMs = null,
                    writeFailure = null,
                ),
            )
            val slowDefaults = capture.list.removeLast()
            assertEquals(Level.INFO, slowDefaults.level)
            assertTrue(
                slowDefaults.formattedMessage.endsWith(
                    " proto=h2 enc=identity responseBytes=0 writeToMs=0 respondMs=0 writeFailure=none",
                ),
                slowDefaults.formattedMessage,
            )

            // Slow Ok via respondMs=1000 and non-Ok outcomes include all six fields.
            data class DiagnosticCase(
                val outcome: BusinessOutcome,
                val elapsedMs: Long,
                val respondMs: Long?,
                val expectedLevel: Level,
            )
            for (case in listOf(
                DiagnosticCase(BusinessOutcome.Ok, 12L, 1_000L, Level.INFO),
                DiagnosticCase(BusinessOutcome.Cancelled, 1_000L, null, Level.INFO),
                DiagnosticCase(BusinessOutcome.Error, 12L, null, Level.WARN),
            )) {
                logBusinessObservation(
                    businessEvent(
                        stage = BusinessStage.End,
                        outcome = case.outcome,
                        elapsedMs = case.elapsedMs,
                        status = if (case.outcome == BusinessOutcome.Error) 500 else 200,
                        code = if (case.outcome == BusinessOutcome.Error) BusinessErrorCode.INTERNAL else null,
                        proto = "h2",
                        enc = "gzip",
                        responseBytes = 524_288L,
                        writeToMs = 9L,
                        respondMs = case.respondMs,
                        writeFailure = if (case.outcome == BusinessOutcome.Ok) "none" else "EofException",
                    ),
                )
                val record = capture.list.removeLast()
                assertEquals(case.expectedLevel, record.level)
                val msg = record.formattedMessage
                assertTrue(" proto=h2" in msg)
                assertTrue(" enc=gzip" in msg)
                assertTrue(" responseBytes=524288" in msg)
                assertTrue(" writeToMs=9" in msg)
                val failure = if (case.outcome == BusinessOutcome.Ok) "none" else "EofException"
                assertTrue(msg.endsWith(" respondMs=${case.respondMs ?: 0} writeFailure=$failure"), msg)
            }

            // Sensitive sentinels passed into observation write/internal failure diagnostics must be redacted.
            val secretToken = "sk-proj-SECRETTOKEN1234567890ABCDEF"
            val passwordSentinel = "super-secret-password-sentinel"
            val observation = BusinessObservation(
                operation = "A68",
                pathTemplate = "/api/agents/{agentId}/history",
                requestId = "req-redact",
                method = "POST",
                sse = false,
                requiresCommandNonce = false,
                observe = ::logBusinessObservation,
            )
            observation.beginUnary("h2")
            observation.observeWriteFailure(
                IOException("Authorization: Bearer $secretToken password=$passwordSentinel"),
            )
            observation.error(IllegalStateException("Authorization: Bearer $secretToken password=$passwordSentinel"))
            val capturedMessages = capture.list.map { it.formattedMessage }.joinToString("\n")
            assertTrue("req-redact" in capturedMessages)
            assertFalse(secretToken in capturedMessages)
            assertFalse(passwordSentinel in capturedMessages)
        }
    }

    test("INFO suppresses fast business text logs while DEBUG emits them, and OTel metrics and span events match at both levels") {
        data class LevelRun(
            val textEvents: List<Pair<Level, String>>,
            val requestsByStatus: Map<Long, Long>,
            val sseFirstFrameCount: Long,
            val sseDurationCount: Long,
            val spanEvents: List<Pair<String, String>>,
        )

        suspend fun runObservationSample(level: Level): LevelRun {
            val diagDir = Files.createTempDirectory("kodex-otel-log-level-test-")
            val collector = InProcessOtlpCollector()
            val telemetry = assertNotNull(
                CloudTelemetry.create(
                    enabled = true,
                    endpoint = collector.endpoint,
                    bearerToken = null,
                    version = "test",
                    environment = "test",
                    diagnosticDirectory = diagDir,
                    metricInterval = Duration.ofSeconds(60),
                ),
            )
            val recordedTexts = mutableListOf<Pair<Level, String>>()
            try {
                withCapturedBusinessLogs(level) { capture ->
                    // 1. Fast unary Ok
                    val unary = BusinessObservation(
                        operation = "G106",
                        pathTemplate = "/api/agents/{id}/subagents",
                        requestId = "req-fast-ok",
                        method = "POST",
                        sse = false,
                        requiresCommandNonce = false,
                        observe = ::logBusinessObservation,
                    )
                    unary.beginUnary("h2")
                    unary.inContext {
                        unary.measure(BusinessStage.Auth) { Unit }
                        unary.measure(BusinessStage.Handler) { Unit }
                        unary.finish(BusinessOutcome.Ok, 200)
                    }

                    // 2. Fast SSE with firstFrame and clean EOF
                    val sse = BusinessObservation(
                        operation = "A50",
                        pathTemplate = "/api/agents/{id}/history/head/changes",
                        requestId = "req-fast-sse",
                        method = "GET",
                        sse = true,
                        requiresCommandNonce = false,
                        observe = ::logBusinessObservation,
                    )
                    sse.inContext {
                        sse.sseHandshake()
                        sse.firstFrame()
                        sse.finish(BusinessOutcome.Eof, 200)
                    }

                    // 3. Error End
                    val failed = BusinessObservation(
                        operation = "A67",
                        pathTemplate = "/api/agents/{agentId}/snapshot",
                        requestId = "req-err",
                        method = "POST",
                        sse = false,
                        requiresCommandNonce = false,
                        observe = ::logBusinessObservation,
                    )
                    failed.beginUnary("h2")
                    failed.inContext {
                        failed.finish(BusinessOutcome.Error, 500, BusinessErrorCode.INTERNAL)
                    }

                    for (ev in capture.list) {
                        if (ev.loggerName == BusinessLoggerName) {
                            recordedTexts += ev.level to ev.formattedMessage
                        }
                    }
                }
            } finally {
                telemetry.close()
                collector.close()
                diagDir.toFile().deleteRecursively()
            }

            return LevelRun(
                textEvents = recordedTexts,
                requestsByStatus = collector.requestCountsByStatus(),
                sseFirstFrameCount = collector.histogramCount("kodex.sse.handshake_to_first_business_frame"),
                sseDurationCount = collector.histogramCount("kodex.sse.connection.duration"),
                spanEvents = collector.businessObservationSpanEvents(),
            )
        }

        val infoRun = runObservationSample(Level.INFO)
        val debugRun = runObservationSample(Level.DEBUG)

        // Under INFO: fast Ok and fast SSE produce zero text logs; only the Error End emits WARN.
        assertEquals(1, infoRun.textEvents.size, "Unexpected INFO events: ${infoRun.textEvents}")
        assertEquals(Level.WARN, infoRun.textEvents.single().first)
        assertTrue("req-err" in infoRun.textEvents.single().second)
        assertTrue(infoRun.textEvents.none { "req-fast-ok" in it.second || "req-fast-sse" in it.second })

        // Under DEBUG: fast Ok, intermediate stages, SSE firstFrame/Eof, and Error are all visible.
        assertTrue(debugRun.textEvents.any { it.first == Level.DEBUG && "req-fast-ok" in it.second && "stage=Auth" in it.second })
        assertTrue(debugRun.textEvents.any { it.first == Level.DEBUG && "req-fast-ok" in it.second && "stage=End" in it.second })
        assertTrue(debugRun.textEvents.any { it.first == Level.DEBUG && "req-fast-sse" in it.second && "stage=FirstSse" in it.second })
        assertTrue(debugRun.textEvents.any { it.first == Level.DEBUG && "req-fast-sse" in it.second && "stage=End" in it.second })
        assertTrue(debugRun.textEvents.any { it.first == Level.WARN && "req-err" in it.second })

        // OTel metrics and span events must be identical regardless of text log level.
        assertEquals(mapOf(200L to 2L, 500L to 1L), infoRun.requestsByStatus)
        assertEquals(infoRun.requestsByStatus, debugRun.requestsByStatus)
        assertEquals(1L, infoRun.sseFirstFrameCount)
        assertEquals(infoRun.sseFirstFrameCount, debugRun.sseFirstFrameCount)
        assertEquals(1L, infoRun.sseDurationCount)
        assertEquals(infoRun.sseDurationCount, debugRun.sseDurationCount)
        assertEquals(
            listOf(
                "auth" to "ok",
                "handler" to "ok",
                "end" to "ok",
                "firstsse" to "ok",
                "end" to "eof",
                "end" to "error",
            ),
            infoRun.spanEvents,
        )
        assertEquals(infoRun.spanEvents, debugRun.spanEvents)
    }
}
