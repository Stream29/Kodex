package io.github.stream29.kodex.app.cloudbackend

import com.github.ajalt.clikt.core.main as cliktMain
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCommitType
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentCwd
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentProviderConfig
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.AgentRunnerSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.KodexAgentSettings
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableAssistantMessage
import io.github.stream29.kodex.agentstorage.cleanmodels.stable.StableUserMessage
import io.github.stream29.kodex.agentstorage.contract.ext.initialize
import io.github.stream29.kodex.agentstorage.contract.getCommitsIn
import io.github.stream29.kodex.agentstorage.postgres.AgentsTable
import io.github.stream29.kodex.agentstorage.postgres.PostgresAgentStorage
import io.github.stream29.kodex.agentstorage.postgres.PostgresConfig
import io.github.stream29.kodex.agentstorage.postgres.PostgresCredentials
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.agentstorage.postgres.PostgresSslMode
import io.github.stream29.kodex.agentstorage.postgres.SessionsTable
import io.github.stream29.kodex.agentturn.contract.TurnControl
import io.github.stream29.kodex.agentturn.contract.StopResult
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.agentturn.contract.TurnStore
import io.github.stream29.kodex.agentturn.redis.RedisTurnStore
import io.github.stream29.kodex.app.settings.contract.UpsertCodexApiProviderRequest
import io.github.stream29.kodex.app.settings.contract.ProviderCompactionStrategy
import io.github.stream29.kodex.backend.http.BusinessCommandNonceHeader
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.cli.auth.ProviderMutationResult
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.MessagePhase
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.Response
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesStreamEvent
import io.github.stream29.kodex.rpc.models.AgentControlStopRequest
import io.github.stream29.kodex.rpc.models.TurnControlRequests
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.lettuce.core.ScanArgs
import io.lettuce.core.ScanCursor
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest
import io.opentelemetry.proto.collector.trace.v1.ExportTraceServiceRequest
import io.opentelemetry.proto.common.v1.KeyValue
import io.opentelemetry.proto.metrics.v1.Metric
import io.opentelemetry.proto.trace.v1.Span
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.utils.io.readLine
import io.ktor.utils.io.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.jdbc.insert
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.ceil
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

private const val promptDecoy = "sk-proj-DECOY-prompt-otel-fixture"
private const val headerDecoy = "sk-proj-DECOY-header-otel-fixture"
private const val bodyDecoy = "sk-proj-DECOY-body-otel-fixture"
private const val exceptionDecoy = "sk-proj-DECOY-exception-otel-fixture"
private const val forged = "00-1234567890abcdef1234567890abcdef-1234567890abcdef-01"

/** Uses the real CLI, server, Redis worker, persistence, Ktor transport and OTLP exporters. */
internal object CloudTelemetryTestProcess {
    @JvmStatic fun main(args: Array<String>) {
        val worker = args.first() == "worker"
        buildCloudBackendCli(ServeCommand(
            enableTurnWakeupWorker = worker,
            enableTurnWatchdog = worker,
            telemetryQueueSize = 128,
            telemetryMetricInterval = Duration.ofMillis(350),
        )).cliktMain(args.drop(1).toTypedArray())
    }
}

val cloudTelemetryProcessTest by testSuite(
    compartment = { TestCompartment.RealTime },
) {
    test("dual OS processes export causal attempts, survive exporter failures, and keep private inputs local") {
        withTimeout(150.seconds) { withTelemetryStack { fixture -> fixture.verify() } }
    }
}

private suspend fun withTelemetryStack(block: suspend (TelemetryFixture) -> Unit) {
    val stack = ManagedTwoPieceStack.fromEnvironment()
    val schema = "otel_${UUID.randomUUID().toString().replace("-", "")}"
    val prefix = "kodex:test:$schema"
    val scratch = Files.createTempDirectory(schema).toFile()
    val config = PostgresConfig(stack.pgHost, stack.pgPort, stack.pgDb, sslMode = PostgresSslMode.Disable)
    val credentials = PostgresCredentials(stack.pgUser, stack.pgPassword)
    try {
        PostgresDatabase.open(config, credentials).use { admin ->
            admin.transaction { exec("""CREATE SCHEMA "$schema"""") }
            try {
                PostgresDatabase.open(config.copy(schema = schema), credentials).use { database ->
                    ensureKodexCloudPostgresSchema(database)
                    SharedRedisClient.open(RedisConnectionConfig(stack.redisUri)).use { redis ->
                        try {
                            RedisTurnStore(redis, keyPrefix = prefix, wakeupStreamKey = "$prefix:wakeups", leaseTtlMs = 6_000L).use { turns ->
                                TelemetryLoopback().use { receiver ->
                                    HttpClient(CIO).use { client ->
                                        block(TelemetryFixture(stack, schema, prefix, scratch, database, turns, receiver, client))
                                    }
                                }
                            }
                        } finally {
                            withContext(NonCancellable + Dispatchers.IO) {
                                redis.connectStrings().use { connection ->
                                    val command = connection.sync()
                                    var cursor: ScanCursor = ScanCursor.INITIAL
                                    do {
                                        val page = command.scan(cursor, ScanArgs.Builder.matches("$prefix:*"))
                                        if (page.keys.isNotEmpty()) command.del(*page.keys.toTypedArray())
                                        cursor = page
                                    } while (!cursor.isFinished)
                                }
                            }
                        }
                    }
                }
            } finally {
                withContext(NonCancellable) { admin.transaction { exec("""DROP SCHEMA "$schema" CASCADE""") } }
            }
        }
    } catch (failure: Throwable) {
        val logs = scratch.listFiles { f -> f.extension == "log" }.orEmpty()
            .joinToString("\n") { "${it.name}:\n${it.readText().takeLast(8000)}" }
        throw AssertionError("Telemetry integration failed:\n$logs", failure)
    } finally {
        scratch.deleteRecursively()
    }
}

private class TelemetryFixture(
    private val stack: ManagedTwoPieceStack,
    private val schema: String,
    private val prefix: String,
    private val scratch: File,
    private val database: PostgresDatabase,
    private val turns: TurnStore,
    private val wire: TelemetryLoopback,
    private val http: HttpClient,
) {
    private val seq = AtomicInteger(10_000)
    private lateinit var token: String
    private lateinit var config: AgentProviderConfig.Responses

    suspend fun verify() {
        token = PostgresDeviceTokenStore(database).createToken("isolated telemetry operator", TokenRole.FrontendClient).plaintextToken
        val provider = assertIs<ProviderMutationResult.Success>(PostgresProviderRepository(database).upsertCodexApi(
            UpsertCodexApiProviderRequest(label = "Mock provider", baseUrl = wire.url, apiKey = headerDecoy,
                compactionStrategy = ProviderCompactionStrategy.RemoteV2),
            Clock.System.now(),
        )).record
        config = AgentProviderConfig.Responses(provider.id, OpenAiModelId("gpt-5"))
        val first = seed()
        val generic = seed()
        val batch = seed()
        val invalid = seed()
        val legacy = seed()
        val midstream = seed()
        val retry = seed()
        val cancel = seed()
        val recovery = seed()
        val compact = seed()
        val malformed = seed()
        start("ingress").use { a ->
            val ingress = ready(a)
            assertEquals(HttpStatusCode.BadRequest, submit(ingress, first, """{"content":42,"decoy":"$bodyDecoy"}""").status)
            val firstParent = message(ingress, first, "rich-$promptDecoy")
            val richControl = assertIs<TurnControl.Steer>(turns.listControlsWithVersion(first).commands.single())
            assertNotEquals(forged, richControl.traceparent)
            message(ingress, first, "rich-$promptDecoy", commandId = richControl.commandId)
            assertEquals(richControl, turns.listControlsWithVersion(first).commands.single())
            val batchParents = listOf(
                message(ingress, batch, "batch-first"), message(ingress, batch, "batch-second"),
            )
            val genericParent = message(ingress, generic, "generic")
            assertNotEquals(forged, genericParent)
            turns.enqueueControl(invalid, control("invalid", "00-invalid"))
            turns.enqueueControl(legacy, control("legacy"))
            val midParent = message(ingress, midstream, "midstream")
            val retryParent = message(ingress, retry, "retry")
            val cancelParent = message(ingress, cancel, "cancel")
            val malformedParent = message(ingress, malformed, "malformed")
            val compactHistory = PostgresAgentStorage.open(database, compact)
            compactHistory.seedCommits(StableUserMessage(listOf(ContentItem.InputText("compact-fixture"))))
            compactHistory.seedCommits(StableAssistantMessage(listOf(ContentItem.OutputText("before compaction"))))
            val compactCommand = TurnControlRequests.AtEpoch(UUID.randomUUID().toString(), null)
            assertEquals(HttpStatusCode.Accepted, submit(ingress, compact, BusinessJson.encode(
                TurnControlRequests.AtEpoch.serializer(), compactCommand,
            ), "turn/compact").status)
            val compactParent = assertNotNull(turns.listControlsWithVersion(compact).commands.single().traceparent)
            assertEquals(0, wire.providerCalls.values.sumOf { it.get() }, "A must only enqueue")

            start("worker").use { b ->
                assertNotEquals(a.pid, b.pid)
                val worker = ready(b)
                // Simulate the previous process dying after its committed input and before the model terminal.
                PostgresAgentStorage.open(database, recovery).seedCommits(
                    StableUserMessage(listOf(ContentItem.InputText("historical interrupted input"))),
                )
                turns.startTurn(recovery, TurnLeaseId(UUID.randomUUID().toString()))
                val recoveryParent = message(ingress, recovery, "recovered")
                waitFor { wire.count("cancel") == 1 && turns.getTurnState(cancel) is TurnState.Active }
                val cancelLease = assertIs<TurnState.Active>(turns.getTurnState(cancel)).leaseId
                val stopped = submit(ingress, cancel, BusinessJson.encode(
                    AgentControlStopRequest.serializer(), AgentControlStopRequest(cancelLease),
                ), "controls/stop")
                assertEquals(HttpStatusCode.OK, stopped.status)
                assertEquals(StopResult.Requested, BusinessJson.decode(StopResult.serializer(), stopped.bodyAsText()))
                listOf(first, generic, batch, invalid, legacy, midstream, retry, cancel, recovery, compact, malformed)
                    .forEach { waitIdle(it) }
                val (_, firstTraceId, firstSpanId) = firstParent.split('-')
                val (_, recoveryTraceId, recoverySpanId) = recoveryParent.split('-')
                val batchSpanIds = batchParents.map { it.split('-')[2] }.toSet()
                val requiredTraceSpans = mapOf(
                    firstTraceId to setOf("command process", "model responses", "provider HTTP attempt"),
                    genericParent.split('-')[1] to setOf("provider HTTP attempt"),
                    midParent.split('-')[1] to setOf("provider HTTP attempt"),
                    malformedParent.split('-')[1] to setOf("provider HTTP attempt"),
                    compactParent.split('-')[1] to setOf("model compaction", "provider HTTP attempt"),
                    retryParent.split('-')[1] to setOf("command process", "model responses", "provider HTTP attempt"),
                    cancelParent.split('-')[1] to setOf("provider HTTP attempt"),
                )
                fun Span.isBatchConsumer() = name == "command process" &&
                    linksList.map { it.spanId.hex() }.toSet() == batchSpanIds
                fun Span.isUnlinkedConsumer() = name == "command process" && parentSpanId.isEmpty && linksCount == 0
                fun Span.isRecoveryConsumer() = name == "command process" && (
                    (traceId.hex() == recoveryTraceId && parentSpanId.hex() == recoverySpanId) ||
                        linksList.any { it.traceId.hex() == recoveryTraceId && it.spanId.hex() == recoverySpanId }
                    )
                fun missingSpans(spans: List<ExportedSpan>): List<String> {
                    val exported = spans.map { it.span }
                    val byTrace = exported.groupBy { it.traceId.hex() }
                    return buildList {
                        for ((trace, names) in requiredTraceSpans) {
                            val actual = byTrace[trace].orEmpty().map { it.name }.toSet()
                            for (name in names - actual) add("$trace/$name")
                        }
                        if (exported.none { it.name == "command enqueue" && it.spanId.hex() == firstSpanId }) add("rich producer")
                        if (byTrace[firstTraceId].orEmpty().none { it.kind == Span.SpanKind.SPAN_KIND_SERVER }) add("rich server")
                        if (exported.none { it.kind == Span.SpanKind.SPAN_KIND_SERVER && it.attrs()["http.response.status_code"] == "400" }) {
                            add("bad request server")
                        }
                        if (exported.none { it.isBatchConsumer() }) add("batch consumer")
                        if (exported.count { it.isUnlinkedConsumer() } < 2) add("unlinked consumers")
                        val recoveryConsumers = exported.filter { it.isRecoveryConsumer() }
                        if (recoveryConsumers.none { consumer ->
                                byTrace[consumer.traceId.hex()].orEmpty().any { it.name == "model responses" }
                            }) add("recovery consumer/model")
                        if (byTrace[retryParent.split('-')[1]].orEmpty().count { it.name == "provider HTTP attempt" } < 2) {
                            add("retry attempts")
                        }
                        if (exported.count { it.name == "provider HTTP attempt" } < 13) add("provider attempts")
                    }
                }

                var spans = emptyList<ExportedSpan>()
                try {
                    waitFor {
                        spans = wire.spans()
                        missingSpans(spans).isEmpty() &&
                            wire.metricTotal("kodex.turns") >= 10L &&
                            wire.metricTotal("kodex.provider.attempts") >= 13L &&
                            wire.metricTotal("kodex.model.calls") >= 12L &&
                            wire.histogramCount("kodex.turn.enqueue.wait") >= 8L &&
                            wire.histogramCount("kodex.turn.execution.duration") >= 9L
                    }
                } catch (failure: kotlinx.coroutines.TimeoutCancellationException) {
                    throw AssertionError("Missing OTLP receipts: spans=${missingSpans(spans)}, " +
                        "turns=${wire.metricTotal("kodex.turns")}, provider calls=${wire.providerCalls.mapValues { it.value.get() }}", failure)
                }
                assertEquals(1L, wire.metricTotal("kodex.turns", "outcome", "cancelled"))
                val producers = spans.filter { it.span.name == "command enqueue" }
                val richProducer = producers.single { it.span.spanId.hex() == firstSpanId }
                val richTrace = spans.filter { it.span.traceId == richProducer.span.traceId }
                val richConsumer = richTrace.single { it.span.name == "command process" }
                val richModel = richTrace.single { it.span.name == "model responses" }
                val richHttp = richTrace.single { it.span.name == "provider HTTP attempt" }
                val richServer = richTrace.single { it.span.kind == Span.SpanKind.SPAN_KIND_SERVER }
                assertEquals(richServer.span.spanId, richProducer.span.parentSpanId)
                assertEquals(richProducer.span.spanId, richConsumer.span.parentSpanId)
                assertEquals(richConsumer.span.spanId, richModel.span.parentSpanId)
                assertEquals(richModel.span.spanId, richHttp.span.parentSpanId)
                assertEquals(richServer.instance, richProducer.instance)
                assertNotEquals(richProducer.instance, richConsumer.instance)
                assertEquals(richConsumer.instance, richHttp.instance)
                assertEquals("400", richHttp.span.attrs()["http.status_code"])
                assertEquals("model", richHttp.span.attrs()["error.param"])
                assertEquals("req_rich_400", richHttp.span.attrs()["upstream.x_request_id"])
                assertEquals("req_oai_rich_400", richHttp.span.attrs()["upstream.x_oai_request_id"])
                assertEquals("abcd1234abcd1234-SJC", richHttp.span.attrs()["upstream.cf_ray"])
                assertEquals(1, wire.count("rich"))
                assertEquals(1, commits(first, AgentCommitType.UserMessage))
                assertTrue(spans.any { it.span.attrs()["http.response.status_code"] == "400" && it.span.kind == Span.SpanKind.SPAN_KIND_SERVER })
                assertFalse(spans.any { it.span.traceId.hex() == forged.split('-')[1] })
                val genericAttempt = spans.single { it.span.traceId.hex() == genericParent.split('-')[1] && it.span.name == "provider HTTP attempt" }
                assertEquals("400", genericAttempt.span.attrs()["http.status_code"])
                assertFalse(genericAttempt.span.attrs().keys.any { it == "error.param" || it == "error.code" || it.startsWith("upstream.") })
                val batchConsumer = spans.single { it.span.isBatchConsumer() }
                assertTrue(batchConsumer.span.parentSpanId.isEmpty)
                assertEquals(2, commits(batch, AgentCommitType.UserMessage))
                assertEquals(1, wire.count("batch"))
                assertEquals(2, spans.count { it.span.isUnlinkedConsumer() })
                assertEquals(1, wire.count("legacy"))
                assertEquals(1, wire.count("invalid"))
                // The queued submit may make progress before the watchdog's Resume is consumed.
                // Preserve the producer edge whether the worker observes recovery before or after inference starts.
                val recovered = spans.single { it.span.isRecoveryConsumer() }.span
                assertTrue(spans.any { it.span.name == "model responses" &&
                    it.span.traceId == recovered.traceId && it.span.parentSpanId == recovered.spanId })
                assertEquals(1, wire.count("recovered"))
                val midAttempts = spans.filter { it.span.name == "provider HTTP attempt" && it.span.traceId.hex() == midParent.split('-')[1] }
                assertTrue(midAttempts.any {
                    it.span.attrs()["http.status_code"] == "200" && it.span.attrs()["outcome"] == "stream_error" &&
                        it.span.attrs()["stage"] == "first_valid_event"
                }, midAttempts.map { it.span.attrs() }.toString())
                assertTrue(spans.any { it.span.traceId.hex() == malformedParent.split('-')[1] &&
                    it.span.name == "provider HTTP attempt" && it.span.attrs()["outcome"] == "stream_error" })
                val compactTrace = spans.filter { it.span.traceId.hex() == compactParent.split('-')[1] }
                val compactModel = compactTrace.single { it.span.name == "model compaction" }
                val compactHttp = compactTrace.single { it.span.name == "provider HTTP attempt" }
                assertEquals(compactModel.span.spanId, compactHttp.span.parentSpanId)
                assertEquals("compaction", compactHttp.span.attrs()["operation"])
                assertEquals("success", compactHttp.span.attrs()["outcome"])
                assertEquals(1, commits(compact, AgentCommitType.CompactionReplay))
                val retryTrace = spans.filter { it.span.traceId.hex() == retryParent.split('-')[1] }
                val retryModel = retryTrace.single { it.span.name == "model responses" }
                val attempts = retryTrace.filter { it.span.name == "provider HTTP attempt" }
                assertEquals(setOf("503", "200"), attempts.map { it.span.attrs()["http.status_code"] }.toSet())
                assertEquals(2, attempts.size)
                assertTrue(attempts.all { it.span.parentSpanId == retryModel.span.spanId })
                assertEquals("success", retryTrace.single { it.span.name == "command process" }.span.attrs()["outcome"])
                assertEquals(1, commits(retry, AgentCommitType.AssistantMessageFinal))
                assertTrue(spans.any { it.span.traceId.hex() == cancelParent.split('-')[1] &&
                    it.span.name == "provider HTTP attempt" && it.span.attrs()["outcome"] == "cancelled" })
                assertEquals(13, wire.providerCalls.values.sumOf { it.get() })
                assertEquals(13L, wire.metricTotal("kodex.provider.attempts"))
                assertEquals(12L, wire.metricTotal("kodex.model.calls"))
                assertEquals(10L, wire.metricTotal("kodex.turns"))
                waitFor { wire.hasExemplar(richHttp.span) }
                assertTrue(wire.histogramCount("kodex.turn.enqueue.wait") >= 8L)
                assertTrue(wire.histogramCount("kodex.turn.execution.duration") >= 9L)
                val diag = assertNotNull(richHttp.span.attrs()["kodex.diagnostic.id"])
                waitFor { diagnosticText().contains(diag) }
                assertTrue(diagnosticText().lineSequence().any {
                    diag in it && richHttp.span.traceId.hex() in it && richHttp.span.spanId.hex() in it &&
                        "\"agent_id\":${first.value}" in it && "\"turn_id\"" in it
                })
                assertFalse(wire.forwardedTrace)
                verifyOutages(ingress, worker)
            }
        }
        for (mode in listOf("off", "on")) {
            start("worker-$mode", enabled = mode == "on").use {
                benchmark(ready(it), it, mode)
            }
        }
        val allExports = wire.payloads.joinToString("\n") { it.decodeToString() }
        val local = diagnosticText()
        for (decoy in listOf(promptDecoy, headerDecoy, bodyDecoy, exceptionDecoy)) {
            assertFalse(decoy in allExports || decoy in local, "Unexpected secret in telemetry")
        }
        assertFalse("agent_id" in allExports || "turn_id" in allExports)
        println("OTEL E2E: isolated two-PID propagation, causality, outcomes, exemplars, privacy, and overload verified")
    }

    private suspend fun verifyOutages(ingress: String, worker: String) {
        wire.mode = "disconnect"
        val a = seed()
        message(ingress, a, "offline-success")
        waitIdle(a)
        assertEquals(1, commits(a, AgentCommitType.AssistantMessageFinal))
        snapshot(ingress, a)
        assertEquals(HttpStatusCode.OK, http.get("$worker/readyz").status)
        waitFor { wire.failedExports.get() > 0 }

        wire.mode = "slow"
        val beforeSaturation = wire.slowExports.get()
        val a2 = seed()
        message(ingress, a2, "saturated-success")
        waitIdle(a2)
        waitFor { wire.slowExports.get() > beforeSaturation }
        coroutineScope {
            (1..12).map {
                async { repeat(24) { assertEquals(HttpStatusCode.BadRequest, submit(ingress, a2, """{"content":42}""").status) } }
            }.awaitAll()
        }
        snapshot(ingress, a2)
        assertEquals(HttpStatusCode.OK, http.get("$worker/readyz").status)
        assertEquals(1, commits(a2, AgentCommitType.AssistantMessageFinal))
        wire.mode = "quota"
        wire.releaseSlow.countDown()
        val a3 = seed()
        message(ingress, a3, "quota-success")
        waitIdle(a3)
        waitFor { wire.quotaExports.get() > 0 }
        assertEquals(1, commits(a3, AgentCommitType.AssistantMessageFinal))
        assertEquals(HttpStatusCode.OK, http.get("$worker/readyz").status)
        wire.mode = "up"
        waitFor { wire.metricTotal("kodex.telemetry.dropped", "reason", "queue_full") > 0L &&
            wire.metricTotal("kodex.telemetry.dropped", "reason", "export_failure") > 0L &&
            wire.histogramCount("kodex.sse.handshake_to_first_business_frame") >= 2L &&
            wire.histogramCount("kodex.sse.connection.duration") >= 2L }
    }

    private suspend fun snapshot(ingress: String, agent: AgentId) {
        http.prepareGet("$ingress/api/agents/${agent.value}/controls/changes") { bearerAuth(token) }.execute { response ->
            assertEquals(HttpStatusCode.OK, response.status)
            val body = response.bodyAsChannel()
            waitFor { body.readLine()?.startsWith("data:") == true }
            body.cancel()
        }
    }

    private suspend fun benchmark(url: String, process: BackendChild, mode: String) {
        suspend fun runTurn(agent: AgentId, prompt: String) {
            message(url, agent, prompt, requireTrace = false)
            waitIdle(agent)
            assertEquals(1, commits(agent, AgentCommitType.AssistantMessageFinal))
        }
        repeat(6) { runTurn(seed(), "bench-$mode-warm-$it") }
        val agents = List(36) { seed() }
        val cpu = process.cpuMillis()
        val start = TimeSource.Monotonic.markNow()
        val elapsed = coroutineScope {
            agents.chunked(6).flatMap { batch ->
                batch.map { agent ->
                    async {
                        val timer = TimeSource.Monotonic.markNow()
                        runTurn(agent, "bench-$mode-${agent.value}")
                        timer.elapsedNow().inWholeMilliseconds
                    }
                }.awaitAll()
            }
        }.sorted()
        val seconds = start.elapsedNow().inWholeNanoseconds / 1e9
        val p95 = elapsed[ceil(elapsed.size * .95).toInt() - 1]
        println("OTEL BENCH $mode: n=${elapsed.size} concurrency=6 P95=${p95}ms CPU=${process.cpuMillis() - cpu}ms " +
            "RSS=${process.rssKiB()}KiB throughput=${elapsed.size / seconds} turn/s")
    }

    private suspend fun seed(): AgentId = withContext(Dispatchers.IO) {
        val id = AgentId(seq.incrementAndGet())
        val cwd = AgentCwd("otel-test-environment", "/isolated-test")
        database.transaction {
            AgentsTable.insert {
                it[agentId] = id.value
                it[rootAgentId] = id.value
                it[cwdEnvironment] = cwd.environmentId
                it[cwdPath] = cwd.path
                it[providerConfig] = config
            }
            SessionsTable.insert {
                it[rootAgentId] = id.value
                it[cwdEnvironment] = cwd.environmentId
                it[cwdPath] = cwd.path
            }
        }
        PostgresAgentStorage.open(database, id).initialize(KodexAgentSettings(cwd = cwd, runner = AgentRunnerSettings.Responses(config)))
        id
    }

    private suspend fun commits(agent: AgentId, type: AgentCommitType): Int {
        val storage = PostgresAgentStorage.open(database, agent)
        return storage.getCommitsIn(0..storage.latestIndex(), setOf(type)).size
    }

    private suspend fun waitIdle(agent: AgentId) {
        waitFor { turns.listControlsWithVersion(agent).commands.isEmpty() && turns.getTurnState(agent) == TurnState.NotActive }
    }

    private suspend fun message(
        url: String, agent: AgentId, prompt: String, requireTrace: Boolean = true,
        commandId: String = UUID.randomUUID().toString(),
    ): String {
        val body = BusinessJson.encode(TurnControlRequests.Submit.serializer(), TurnControlRequests.Submit(
            commandId, listOf(ContentItem.InputText(prompt)),
        ))
        val response = submit(url, agent, body)
        assertEquals(HttpStatusCode.Accepted, response.status, response.bodyAsText())
        return if (requireTrace) assertNotNull(turns.listControlsWithVersion(agent).commands.single { it.commandId == commandId }.traceparent) else ""
    }

    private suspend fun submit(url: String, agent: AgentId, body: String?, path: String = "messages") =
        http.post("$url/api/agents/${agent.value}/$path") {
            bearerAuth(token)
            header("traceparent", forged)
            header("x-otel-decoy", headerDecoy)
            header(BusinessCommandNonceHeader, "${System.currentTimeMillis()}.${UUID.randomUUID()}")
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }

    private fun start(role: String, enabled: Boolean = true) = BackendChild(stack, schema, prefix, scratch, wire.url, role, enabled)

    private suspend fun ready(child: BackendChild): String {
        var url: String? = null
        waitFor {
            check(child.alive) { "Backend child exited: ${child.output.name}" }
            url = listening.find(child.output.readText())?.groupValues?.get(1)
            url?.let { runCatching { http.get("$it/readyz").status == HttpStatusCode.OK }.getOrDefault(false) } == true
        }
        return checkNotNull(url)
    }

    private fun diagnosticText(): String = File(scratch, "diagnostics").listFiles().orEmpty()
        .joinToString("") { it.readText() }
}

private val listening = Regex("""kodex-cloud-backend listening on (http://127\.0\.0\.1:\d+)""")

private fun control(text: String, traceparent: String? = null) = TurnControl.Steer(
    UUID.randomUUID().toString(), events = listOf(StableUserMessage(listOf(ContentItem.InputText(text)))), traceparent = traceparent,
)

private suspend fun waitFor(predicate: suspend () -> Boolean) = withTimeout(20.seconds) {
    while (!predicate()) delay(20)
}

private class BackendChild(
    stack: ManagedTwoPieceStack, schema: String, prefix: String, root: File, receiverUrl: String,
    role: String, enabled: Boolean,
) : AutoCloseable {
    val output = File(root, "$role.log")
    private val process = ProcessBuilder(
        File(System.getProperty("java.home"), "bin/java").absolutePath,
        "-XX:ActiveProcessorCount=2", "-Xmx300m", "-Duser.home=${File(root, "home-$role").apply { mkdirs() }}",
        "-cp", checkNotNull(System.getProperty("kodex.test.backend-classpath")),
        CloudTelemetryTestProcess::class.java.name, if (role == "ingress") "ingress" else "worker",
        "serve", "--insecure-http", "--host", "127.0.0.1", "--port", "0",
        "--pg-host", stack.pgHost, "--pg-port", "${stack.pgPort}", "--pg-database", stack.pgDb,
        "--pg-user", stack.pgUser, "--pg-schema", schema,
        "--redis-uri", stack.redisUri, "--turn-key-prefix", prefix, "--command-admission-namespace", schema,
        "--turn-lease-ttl-ms", "6000", "--turn-watchdog-interval-ms", "125",
    ).apply {
        directory(root)
        environment().keys.removeIf { it.startsWith("KODEX_") }
        environment()["KODEX_PG_PASSWORD"] = stack.pgPassword
        environment()["KODEX_OTEL_ENABLED"] = "$enabled"
        environment()["KODEX_OTEL_EXPORTER_OTLP_ENDPOINT"] = receiverUrl
        environment()["KODEX_OTEL_DIAGNOSTIC_DIR"] = File(root, "diagnostics").absolutePath
        environment()["KODEX_DEPLOYMENT_ENVIRONMENT"] = "isolated"
        redirectErrorStream(true)
        redirectOutput(output)
    }.start()
    val pid: Long get() = process.pid()
    val alive: Boolean get() = process.isAlive
    fun cpuMillis(): Long = ps("time").split(':').fold(0.0) { total, part -> total * 60 + part.toDouble() }
        .times(1000).toLong()
    fun rssKiB(): Long = ps("rss").toLong()
    private fun ps(field: String): String = ProcessBuilder("ps", "-o", "$field=", "-p", "$pid").start().let {
        it.inputStream.bufferedReader().use { reader -> reader.readText().trim() }.also { _ -> check(it.waitFor() == 0) }
    }
    override fun close() {
        if (!process.isAlive) return
        process.destroy()
        if (!process.waitFor(12, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            check(process.waitFor(5, TimeUnit.SECONDS)) { "Could not reap backend child" }
        }
    }
}

private data class ExportedSpan(val instance: String, val span: Span)

private class TelemetryLoopback : AutoCloseable {
    private val executor = Executors.newVirtualThreadPerTaskExecutor()
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply { this.executor = this@TelemetryLoopback.executor }
    val url = "http://127.0.0.1:${server.address.port}"
    val providerCalls = ConcurrentHashMap<String, AtomicInteger>()
    val failedExports = AtomicInteger()
    val slowExports = AtomicInteger()
    val quotaExports = AtomicInteger()
    val releaseSlow = CountDownLatch(1)
    val payloads = CopyOnWriteArrayList<ByteArray>()
    private val traces = CopyOnWriteArrayList<ExportTraceServiceRequest>()
    private val metrics = CopyOnWriteArrayList<ExportMetricsServiceRequest>()
    @Volatile var mode = "up"
    @Volatile var forwardedTrace = false

    init {
        server.createContext("/v1/traces") { exchange -> export(exchange, true) }
        server.createContext("/v1/metrics") { exchange -> export(exchange, false) }
        server.createContext("/responses") { exchange -> provider(exchange) }
        server.start()
    }

    private fun export(exchange: HttpExchange, trace: Boolean): Unit = exchange.use {
        val body = exchange.requestBody.readAllBytes()
        payloads.add(body)
        when (mode) {
            "disconnect" -> { failedExports.incrementAndGet(); return }
            "slow" -> { slowExports.incrementAndGet(); releaseSlow.await(6, TimeUnit.SECONDS) }
            "quota" -> { quotaExports.incrementAndGet(); exchange.reply(507, "text/plain", "isolated quota"); return }
        }
        if (trace) traces += ExportTraceServiceRequest.parseFrom(body)
        else metrics += ExportMetricsServiceRequest.parseFrom(body)
        exchange.reply(200, "application/x-protobuf", "")
    }

    private fun provider(exchange: HttpExchange): Unit = exchange.use {
        val body = exchange.requestBody.readAllBytes().decodeToString()
        if (exchange.requestHeaders.keys.any { it.equals("traceparent", true) || it.equals("tracestate", true) || it.equals("baggage", true) }) {
            forwardedTrace = true
        }
        val key = when {
            promptDecoy in body -> "rich"
            "batch-first" in body -> "batch"
            else -> Regex("""(?:generic|invalid|legacy|midstream|retry|cancel|recovered|malformed|compact-fixture|offline-success|saturated-success|quota-success|bench-(?:on|off)-[\w-]+)""")
                .findAll(body).lastOrNull()?.value ?: "unclassified"
        }
        val call = providerCalls.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
        when {
            key == "rich" -> {
                exchange.responseHeaders.set("x-request-id", "req_rich_400")
                exchange.responseHeaders.set("x-oai-request-id", "req_oai_rich_400")
                exchange.responseHeaders.set("cf-ray", "abcd1234abcd1234-SJC")
                exchange.reply(400, "application/json",
                    """{"error":{"message":"$exceptionDecoy","code":"invalid_request_error","param":"model"},"raw":"$bodyDecoy"}""")
            }
            key == "generic" -> {
                exchange.reply(400, "text/plain", "Bad request $bodyDecoy")
            }
            key == "retry" && call == 1 -> exchange.reply(503, "application/json", """{"error":{"type":"server_error"}}""")
            key == "compact-fixture" -> exchange.reply(200, "text/event-stream",
                frame("response.output_item.done", ResponsesStreamEvent.OutputItemDone(0, ResponseItem.Compaction(
                    encryptedContent = bodyDecoy,
                ))) + frame("response.completed", ResponsesStreamEvent.Completed(Response("compacted"))))
            key == "malformed" -> {
                exchange.responseHeaders.set("x-request-id", headerDecoy)
                exchange.reply(200, "text/event-stream",
                    frame("response.created", ResponsesStreamEvent.Created(Response("malformed"))) + "data: {\"$exceptionDecoy\":\n\n")
            }
            key == "midstream" && call == 1 -> {
                val incomplete = (frame("response.created", ResponsesStreamEvent.Created(Response("partial"))) +
                    ": $exceptionDecoy\n\n").encodeToByteArray()
                exchange.responseHeaders.set("Content-Type", "text/event-stream")
                // Write a valid event, then end the transport without response.completed.
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.write(incomplete)
                exchange.responseBody.flush() // Close with fewer bytes than advertised.
            }
            key == "cancel" -> {
                exchange.responseHeaders.set("Content-Type", "text/event-stream")
                exchange.sendResponseHeaders(200, 0)
                val line = frame("response.created", ResponsesStreamEvent.Created(Response("cancellation"))).encodeToByteArray()
                exchange.responseBody.write(line)
                exchange.responseBody.flush()
                repeat(80) {
                    Thread.sleep(100)
                    if (runCatching { exchange.responseBody.write(": keepalive\n\n".encodeToByteArray()); exchange.responseBody.flush() }.isFailure) return
                }
            }
            else -> {
                val item = ResponseItem.Message(id = ResponseItemId("message"), role = MessageRole.Assistant,
                    content = listOf(ContentItem.OutputText("fixture final")), phase = MessagePhase.FinalAnswer)
                exchange.reply(200, "text/event-stream",
                    frame("response.output_item.done", ResponsesStreamEvent.OutputItemDone(0, item)) +
                        frame("response.completed", ResponsesStreamEvent.Completed(Response("fixture-response", endTurn = true))))
            }
        }
    }

    fun count(key: String): Int = providerCalls[key]?.get() ?: 0

    fun spans(): List<ExportedSpan> = traces.flatMap { request ->
        request.resourceSpansList.flatMap { resource ->
            val instance = checkNotNull(resource.resource.attributesList.asMap()["service.instance.id"])
            resource.scopeSpansList.flatMap { it.spansList }.map { ExportedSpan(instance, it) }
        }
    }.distinctBy { it.span.traceId to it.span.spanId }

    private fun latestMetrics(name: String): List<Metric> = metrics.flatMap { request ->
        request.resourceMetricsList.map { resource ->
            checkNotNull(resource.resource.attributesList.asMap()["service.instance.id"]) to
                resource.scopeMetricsList.flatMap { it.metricsList }.singleOrNull { it.name == name }
        }
    }.filter { it.second != null }.associate { it.first to checkNotNull(it.second) }.values.toList()

    fun metricTotal(name: String, key: String? = null, value: String? = null): Long = latestMetrics(name).sumOf { metric ->
        metric.sum.dataPointsList.filter { key == null || it.attributesList.asMap()[key] == value }.sumOf { it.asInt }
    }

    fun histogramCount(name: String): Long = latestMetrics(name).sumOf { metric ->
        metric.histogram.dataPointsList.sumOf { it.count }
    }

    fun hasExemplar(span: Span) = metrics.any { request ->
        request.resourceMetricsList.any { resource -> resource.scopeMetricsList.any { scope ->
            scope.metricsList.any { metric -> metric.name == "kodex.provider.attempt.duration" &&
                metric.histogram.dataPointsList.any { point -> point.exemplarsList.any {
                    it.traceId == span.traceId && it.spanId == span.spanId
                } }
            }
        } }
    }

    override fun close() {
        releaseSlow.countDown()
        server.stop(0)
        executor.shutdownNow()
        executor.awaitTermination(3, TimeUnit.SECONDS)
    }
}

private fun frame(name: String, value: ResponsesStreamEvent) = "event: $name\ndata: ${Json.encodeToString(value)}\n\n"

private fun HttpExchange.reply(status: Int, type: String, body: String) {
    val payload = body.encodeToByteArray()
    responseHeaders.set("Content-Type", type)
    sendResponseHeaders(status, if (payload.isEmpty()) -1 else payload.size.toLong())
    if (payload.isNotEmpty()) responseBody.write(payload)
}

private fun com.google.protobuf.ByteString.hex() = HexFormat.of().formatHex(toByteArray())
private fun Span.attrs() = attributesList.asMap()
private fun List<KeyValue>.asMap(): Map<String, String> = associate {
    it.key to when (it.value.valueCase.name) {
        "INT_VALUE" -> it.value.intValue.toString()
        "BOOL_VALUE" -> it.value.boolValue.toString()
        else -> it.value.stringValue
    }
}
