package io.github.stream29.kodex.app.cloudbackend

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.LoggerContext
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliEngine
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliHandlers
import io.github.stream29.kodex.app.cloudbackend.cli.core.installCloudCliRoute
import io.github.stream29.kodex.backend.http.BusinessEffect
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessHttpPrefix
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.cli.contract.CliCommandId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionItem
import io.github.stream29.kodex.rpc.models.BusinessSubscriptionTarget
import io.github.stream29.kodex.rpc.models.OpenSubscriptionStreamRequest
import io.github.stream29.kodex.rpc.models.SubscriptionStreamFrame
import io.github.stream29.kodex.scheduler.contract.CronExpression
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.engine.embeddedServer
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.request.receive
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.readLine
import io.opentelemetry.api.trace.SpanContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.slf4j.LoggerFactory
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
        withIsolatedRedisNamespaces(prefix = "diagnostic-mux") { redis, ns ->
            CloudSubscriptionMultiplexer(redis, ns.commandAdmissionNamespace).use { mux ->
                verifyHttpAndStreamDiagnostics(mux)
            }
        }
    }

    private suspend fun verifyHttpAndStreamDiagnostics(mux: CloudSubscriptionMultiplexer) {
        val owner = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val subscriptions = CloudBusinessSubscriptions(owner, CloudBackendServerConfig())
        val identity = CloudBusinessIdentity(BusinessCaller.OperatorBearer,
            BusinessCredential(BusinessCredentialKey.Device("fixture"), "fixture", null) { true })
        val unary = GlobalBusinessRoutes.getSettings
        val unaryInternal = GlobalBusinessRoutes.getFrontendSettings
        val unaryConflict = GlobalBusinessRoutes.listAcpClientConfigs
        val unaryCancelled = GlobalBusinessRoutes.getEnvironments
        val stream = GlobalBusinessRoutes.getProvidersFlow
        val open = GlobalBusinessRoutes.openSubscriptionStream
        fun failure() = IOException("upstream stream stopped", IOException("storage link reset; token=never-print-this"))
        val logger = (LoggerFactory.getILoggerFactory() as LoggerContext)
            .getLogger("io.github.stream29.kodex.app.cloudbackend")
        val capture = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(capture)
        val server = embeddedServer(Jetty, host = "127.0.0.1", port = 0) {
            installCloudJsonAndStatusPages()
            routing {
                installCloudBusinessRoutes(
                    authentication = { identity }, subscriptions = subscriptions,
                    commandAdmission = { error("The diagnostic fixture is read-only") },
                    access = { error("No access operations expected") }, observe = {},
                ) {
                    unary(unary) { _, _ ->
                        throw BusinessRejected(BusinessErrorCode.INVALID_SETTINGS, BusinessEffect.NotApplied,
                            message = "Cannot load settings", cause = failure())
                    }
                    unary(unaryInternal) { _, _ ->
                        throw IllegalStateException("unexpected storage failure", failure())
                    }
                    unary(unaryConflict) { _, _ ->
                        throw BusinessRejected(BusinessErrorCode.ACP_CLIENT_CONFIG_CONFLICT, BusinessEffect.NotApplied,
                            message = "Cannot change environment")
                    }
                    unary(unaryCancelled) { _, _ ->
                        throw CancellationException("client disconnected")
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

                // Expected 409 conflict and cancellation must emit zero INTERNAL error logs.
                val conflictResp = client.get(base + unaryConflict.relativePath)
                assertEquals(HttpStatusCode.Conflict, conflictResp.status)
                runCatching { client.get(base + unaryCancelled.relativePath) }
                assertTrue(
                    capture.list.none { it.level == Level.ERROR && "business internal failure" in it.formattedMessage },
                    capture.list.map { it.formattedMessage }.toString(),
                )

                // Unary 500 INTERNAL logs once with route, requestId, status, code, stack, and redacted cause.
                val internalResp = client.get(base + unaryInternal.relativePath)
                assertEquals(HttpStatusCode.InternalServerError, internalResp.status)
                val internalErr = BusinessJson.decode(BusinessError.serializer(), internalResp.bodyAsText())
                assertEquals(BusinessErrorCode.INTERNAL, internalErr.code)
                internalErr.assertDiagnostic()
                val unaryLogs = capture.list.filter {
                    it.level == Level.ERROR && "business internal failure" in it.formattedMessage && internalErr.requestId in it.formattedMessage
                }
                assertEquals(1, unaryLogs.size, unaryLogs.map { it.formattedMessage }.toString())
                assertInternalLogEvent(unaryLogs.single(), unaryInternal.relativePath, internalErr.requestId, expectedStatus = 500)

                val sse = client.get(base + stream.relativePath)
                assertEquals(HttpStatusCode.OK, sse.status)
                val sseText = sse.bodyAsText()
                assertTrue("event: error" in sseText, sseText)
                val sseErr = BusinessJson.decode(BusinessError.serializer(), sseText.lineSequence().filter { it.startsWith("data:") }
                    .last().substringAfter("data:").trim())
                sseErr.assertDiagnostic()
                val sseLogs = capture.list.filter {
                    it.level == Level.ERROR && "business internal failure" in it.formattedMessage && sseErr.requestId in it.formattedMessage
                }
                assertEquals(1, sseLogs.size, sseLogs.map { it.formattedMessage }.toString())
                assertInternalLogEvent(sseLogs.single(), stream.relativePath, sseErr.requestId, expectedStatus = 200)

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
                        val muxLogs = capture.list.filter {
                            it.level == Level.ERROR && "business internal failure" in it.formattedMessage && item.requestId in it.formattedMessage
                        }
                        assertEquals(1, muxLogs.size, muxLogs.map { it.formattedMessage }.toString())
                        assertTrue("subId=1" in muxLogs.single().formattedMessage, muxLogs.single().formattedMessage)
                        assertInternalLogEvent(muxLogs.single(), stream.relativePath, item.requestId, expectedStatus = 500)
                    }
                }
            }
        } finally {
            logger.detachAppender(capture)
            capture.stop()
            server.stop(100, 1_000)
            subscriptions.stop()
            owner.cancel()
        }
    }

    @Test
    fun cliRouteUnexpectedFailureRedactsCredentialsInErrorLog() = runBlocking {
        withIsolatedRedisNamespaces(prefix = "diagnostic-cli") { redis, ns ->
            verifyCliDiagnostics(AgentCliCredentialRegistry(redis, ns.turnKeyPrefix, ns.leaseId))
        }
    }

    private fun verifyCliDiagnostics(registry: AgentCliCredentialRegistry) = testApplication {
        val logger = (LoggerFactory.getILoggerFactory() as LoggerContext)
            .getLogger("io.github.stream29.kodex.app.cloudbackend.cli.core")
        val capture = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(capture)
        try {
            val handlers = CliHandlers().apply {
                command(CliCommandId.AcpClientList) {
                    throw IllegalStateException(
                        "unexpected CLI fault",
                        IOException("backend link failed; token=cli-secret-never-log"),
                    )
                }
            }
            val engine = CliEngine(handlers)
            val config = CloudBackendServerConfig(insecureHttp = true)
            val auth = CloudBusinessAuthentication(
                protocolVersion = TestBusinessProtocolVersion,
                config = config,
                proxies = validateTransportConfig(config),
                agentCli = registry,
                resolvePrincipal = {
                    AuthenticatedPrincipal(
                        tokenId = "op-token-id",
                        label = "Operator",
                        role = TokenRole.FrontendClient,
                        boundEnvironmentId = null,
                        viaCookie = false,
                    )
                },
                isBrowserActive = { false },
                isTokenActive = { it == "op-token-id" },
                isLiveHost = { false },
            )
            application {
                installCloudJsonAndStatusPages()
                routing {
                    installCloudCliRoute(auth, engine, TestBusinessProtocolVersion)
                }
            }
            val response = client.post(CliWireProtocol.Path) {
                header(HttpHeaders.Authorization, "Bearer test-operator-token")
                header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                contentType(ContentType.Application.Json)
                setBody(CliWireProtocol.encodeRequest(CliInvocation.Command(listOf("acp", "client", "list"), tty = false)))
            }
            assertEquals(HttpStatusCode.InternalServerError, response.status)
            assertEquals("INTERNAL\n", response.bodyAsText())
            val cliLogs = capture.list.filter {
                it.level == Level.ERROR && "Unhandled /api/cli failure" in it.formattedMessage
            }
            assertEquals(1, cliLogs.size, cliLogs.map { it.formattedMessage }.toString())
            val chain = generateSequence(cliLogs.single().throwableProxy) { it.cause }.toList()
            assertTrue(chain.any { it.stackTraceElementProxyArray.isNotEmpty() })
            assertTrue(chain.any { "backend link failed" in it.message.orEmpty() })
            assertTrue(chain.none { "cli-secret-never-log" in it.message.orEmpty() })
        } finally {
            logger.detachAppender(capture)
            capture.stop()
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

    private fun assertInternalLogEvent(
        event: ILoggingEvent,
        expectedRouteFragment: String,
        expectedRequestId: String,
        expectedStatus: Int,
    ) {
        val msg = event.formattedMessage
        assertTrue(expectedRouteFragment in msg, msg)
        assertTrue("requestId=$expectedRequestId" in msg, msg)
        assertTrue("status=$expectedStatus" in msg, msg)
        assertTrue("code=INTERNAL" in msg, msg)
        val proxy = assertNotNull(event.throwableProxy, "INTERNAL log must attach Throwable")
        val chain = generateSequence(proxy) { it.cause }.toList()
        assertTrue(chain.any { it.stackTraceElementProxyArray.isNotEmpty() })
        assertTrue(chain.any { "storage link reset" in it.message.orEmpty() })
        assertTrue(chain.none { "never-print-this" in it.message.orEmpty() })
    }
}
