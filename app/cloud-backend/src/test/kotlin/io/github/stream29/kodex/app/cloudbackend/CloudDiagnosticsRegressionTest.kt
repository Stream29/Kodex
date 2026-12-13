package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionItem
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionTarget
import io.github.stream29.kodex.rpc.models.OpenSubscriptionStreamRequest
import io.github.stream29.kodex.rpc.models.SubscriptionStreamFrame
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.request.receive
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readLine
import io.opentelemetry.api.trace.SpanContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class CloudDiagnosticsRegressionTest {
    @Test
    fun statusPagesRetainCauseWithoutEchoingCredentialBody() = testApplication {
        val root = IOException("storage volume ran out of space")
        val failure = IllegalStateException("could not load settings", root)
        assertSame(failure, failure.forDiagnosticLog())
        application {
            installCloudJsonAndStatusPages()
            routing {
                get("/api/v1/diagnostic-test") { throw failure }
                post("/api/v1/diagnostic-test") { call.receive<LoginRequest>() }
            }
        }
        val failed = client.get("/api/v1/diagnostic-test")
        assertEquals(HttpStatusCode.InternalServerError, failed.status)
        val diagnostic = failed.bodyAsText()
        assertTrue(diagnostic.contains("IllegalStateException"))
        assertTrue(diagnostic.contains("storage volume ran out of space"))

        val malformed = client.post("/api/v1/diagnostic-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"token":["do-not-echo-this-credential"]}""")
        }
        assertEquals(HttpStatusCode.BadRequest, malformed.status)
        val body = malformed.bodyAsText()
        assertTrue("offset" in body || "token" in body)
        assertFalse("do-not-echo-this-credential" in body)
    }

    @Test
    fun businessHttpAndStreamsKeepRootCauseAndRequestId() = runBlocking {
        val owner = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val subscriptions = CloudBusinessSubscriptions(owner, CloudBackendServerConfig())
        val mux = CloudSubscriptionMultiplexer()
        val identity = CloudBusinessIdentity(BusinessCaller.OperatorBearer,
            BusinessCredential(BusinessCredentialKey.Device("fixture"), "fixture", null) { true })
        val unary = GlobalBusinessRoutes.getSettings
        val stream = GlobalBusinessRoutes.getProvidersFlow
        val open = GlobalBusinessRoutes.openSubscriptionStream
        fun failure() = IOException("upstream stream stopped", IOException("storage link reset; token=never-print-this"))
        val server = embeddedServer(Jetty, host = "127.0.0.1", port = 0) {
            installCloudJsonAndStatusPages()
            routing {
                installCloudBusinessRoutes(
                    authentication = { identity }, subscriptions = subscriptions,
                    commandAdmission = { }, access = { error("No access operations expected") }, observe = {},
                ) {
                    unary(unary) { _, _ ->
                        throw BusinessRejected(BusinessErrorCode.INVALID_SETTINGS, BusinessEffect.NotApplied,
                            message = "Cannot load settings", cause = failure())
                    }
                    stream(stream) { _, _ ->
                        flow {
                            emit(emptyList())
                            throw failure()
                        }
                    }
                    registerSubscriptionMultiplexer(mux)
                }
            }
        }
        try {
            server.start(wait = false)
            val base = "http://127.0.0.1:${server.engine.resolvedConnectors().single().port}$BusinessHttpPrefix"
            HttpClient(CIO).use { client ->
                val http = client.get(base + unary.relativePath)
                assertEquals(HttpStatusCode.UnprocessableEntity, http.status)
                val httpError = BusinessJson.decode(BusinessError.serializer(), http.bodyAsText())
                assertEquals(BusinessEffect.NotApplied, httpError.effect)
                httpError.assertDiagnostic()

                val sse = client.get(base + stream.relativePath)
                assertEquals(HttpStatusCode.OK, sse.status)
                val sseText = sse.bodyAsText()
                assertTrue("event: error" in sseText, sseText)
                BusinessJson.decode(BusinessError.serializer(), sseText.lineSequence().filter { it.startsWith("data:") }
                    .last().substringAfter("data:").trim()).assertDiagnostic()

                val item = BusinessSubscriptionItem(1L, "mux-request", BusinessSubscriptionTarget(stream.id))
                client.preparePost(base + open.relativePath) {
                    contentType(ContentType.Application.Json)
                    setBody(BusinessJson.encode(OpenSubscriptionStreamRequest.serializer(), OpenSubscriptionStreamRequest(listOf(item))))
                }.execute { response ->
                    assertEquals(HttpStatusCode.OK, response.status)
                    withTimeout(5.seconds) {
                        val channel = response.bodyAsChannel()
                        var reported: BusinessError? = null
                        while (reported == null) {
                            val line = assertNotNull(channel.readLine())
                            if (!line.startsWith("data:")) continue
                            val frame = BusinessJson.decode(SubscriptionStreamFrame.serializer(), line.substringAfter("data:").trim())
                            if (frame is SubscriptionStreamFrame.SubError) reported = frame.error
                        }
                        assertEquals(item.requestId, reported.requestId)
                        reported.assertDiagnostic()
                    }
                }
            }
        } finally {
            server.stop(100, 1_000)
            subscriptions.stop()
            mux.close()
            owner.cancel()
        }
    }

    @Test
    fun terminalErrorsKeepDaemonCodeAndGeneration() {
        val failed = mapShellFailure(RemoteCallState.FailedToolError("PTY allocation failed: no space", "PTY_EXHAUSTED"))
        assertTrue("PTY_EXHAUSTED" in failed.message.orEmpty())
        assertTrue("no space" in failed.message.orEmpty())
        val disconnected = mapShellFailure(RemoteCallState.FailedDisconnectedUnknownOutcome(
            ConnectionGeneration(37), DisconnectReason.SocketClosed, "WS close 1011: daemon restarting",
        ))
        assertTrue("generation 37" in disconnected.message.orEmpty())
        assertTrue("daemon restarting" in disconnected.message.orEmpty())
        val interrupted = mapShellFailure(
            RemoteCallState.FailedToolError("partial bytes may have been written", "SHELL_STDIN_INTERRUPTED"),
            defaultError = BusinessErrorCode.SHELL_STDIN_CLOSED,
        )
        assertEquals(BusinessErrorCode.UNAVAILABLE, interrupted.code)
        assertTrue("SHELL_STDIN_INTERRUPTED" in interrupted.message.orEmpty())
    }

    @Test
    fun readinessDistinguishesFailureTimeoutAndHealthyProbe() = runBlocking {
        val failures = mutableMapOf<String, String>()
        val result = runReadinessChecks(
            timeout = 50.milliseconds,
            checkPostgres = { throw IllegalStateException("Postgres handshake failed", IOException("TLS peer closed")) },
            checkRedis = { awaitCancellation() },
            checkTurnWakeupWorker = { true },
            onFailure = { component, reason -> failures[component] = reason },
        )
        assertEquals(Triple(false, false, true), result)
        assertTrue("TLS peer closed" in failures.getValue("postgres"))
        assertTrue("50ms" in failures.getValue("redis"))
        assertFalse("turn_wakeup_worker" in failures)
    }

    @Test
    fun invalidCronDoesNotBecomeAnAbsentTrigger() {
        val failure = assertFailsWith<IllegalArgumentException> {
            CronExpression("*/bad * * * *")
        }
        val error = classifyBusinessException(BusinessRejected(BusinessErrorCode.INVALID_SCHEDULE, cause = failure), "cron")
        assertEquals(BusinessErrorCode.INVALID_SCHEDULE, error.code)
        assertTrue("Invalid step 'bad'" in error.details.toString())
    }

    @Test
    fun localDiagnosticPersistsMessageExceptionAndCauseOnly() {
        val root = Files.createTempDirectory("cloud-diagnostics-regression").toFile()
        try {
            val directory = root.resolve("diagnostics")
            val id = CloudTelemetryDiagnostics(directory.toPath()).use {
                assertNotNull(it.emit(SpanContext.getInvalid(), null, "test", "failure",
                    "provider stream closed", "java.io.IOException", "EOF after HTTP 200; code_verifier=do-not-write"))
            }
            val saved = directory.listFiles().orEmpty().single().readText()
            for (expected in listOf(id, "provider stream closed", "java.io.IOException", "EOF after HTTP 200")) {
                assertTrue(expected in saved, saved)
            }
            assertFalse("do-not-write" in saved)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun BusinessError.assertDiagnostic() {
        val diagnostic = assertNotNull(details).toString()
        assertTrue("storage link reset" in diagnostic, diagnostic)
        assertFalse("never-print-this" in diagnostic)
    }
}
