package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.contract.AcpSessionId
import io.github.stream29.kodex.acp.contract.AcpSessionStateValue
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.BackendBusinessProtocol
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseFrame
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.AwaitAgentPhase
import io.github.stream29.kodex.rpc.models.AwaitEventsResult
import io.github.stream29.kodex.rpc.models.AwaitTriggeredEvent
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputAnswer
import io.github.stream29.kodex.tool.requestuserinput.RequestUserInputResponse
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.bearerAuth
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
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.cancel
import io.ktor.utils.io.readLineStrict
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private val clock = object : Clock {
    override fun now(): Instant = Instant.parse("2026-12-06T12:00:00Z")
}
private val terminal = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
private val examples = linkedMapOf<CliAwaitEventInput, AwaitTriggeredEvent>(
    CliAwaitEventInput.TerminalExited(terminal) to AwaitTriggeredEvent.TerminalExited(terminal, EnvironmentTerminalStatus.Exited, 7),
    CliAwaitEventInput.AcpSessionStopped(12, "t1") to
        AwaitTriggeredEvent.AcpSessionStopped(12, AcpSessionStateValue.Idle, "t1", "end_turn", 31),
    CliAwaitEventInput.AgentStopped(42, 9) to AwaitTriggeredEvent.AgentStopped(42, AwaitAgentPhase.AssistantMessage, 9),
    CliAwaitEventInput.AskUserAnswered(42, 1) to AwaitTriggeredEvent.AskUserAnswered(
        42, 1, RequestUserInputResponse(mapOf("choice" to RequestUserInputAnswer(listOf("yes")))),
    ),
)

private class TestAwaitSources(ready: Boolean = false) {
    private class Target(val state: MutableStateFlow<AwaitTriggeredEvent?>) {
        val subscribed = CompletableDeferred<Unit>()
    }

    private val targets = examples.mapValues { (_, result) -> Target(MutableStateFlow(result.takeIf { ready })) }
    val readers = AtomicInteger()
    val coordinator = AwaitEventsCoordinator(::observe, clock)

    suspend fun observe(input: CliAwaitEventInput): AwaitEventObservation {
        val target = targets[input] ?: rejectBusiness(when (input) {
            is CliAwaitEventInput.TerminalExited -> BusinessErrorCode.SHELL_NOT_REGISTERED
            is CliAwaitEventInput.AcpSessionStopped -> BusinessErrorCode.SESSION_NOT_FOUND
            is CliAwaitEventInput.AgentStopped -> BusinessErrorCode.AGENT_NOT_FOUND
            is CliAwaitEventInput.AskUserAnswered -> BusinessErrorCode.ASK_NOT_FOUND
            is CliAwaitEventInput.Timeout -> error("Unexpected timeout source")
        })
        return AwaitEventObservation(
            target.state.value,
            target.state.onSubscription {
                readers.incrementAndGet()
                target.subscribed.complete(Unit)
            }.filterNotNull().onCompletion { readers.decrementAndGet() },
        )
    }

    fun fire(input: CliAwaitEventInput) {
        targets.getValue(input).state.value = examples.getValue(input)
    }

    suspend fun waitForReaders(inputs: Set<CliAwaitEventInput> = targets.keys) {
        for (input in inputs) targets.getValue(input).subscribed.await()
    }
}

val awaitEventsCoordinatorTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("one snapshot contains all four events already satisfied, with no subscriptions") {
        val sources = TestAwaitSources(ready = true)
        val result = sources.coordinator.open(AwaitEventsRequest(examples.keys.toList())).single()
        assertEquals(AwaitEventsResult(examples.values.toList(), false, clock.now()), result)
        assertEquals(0, sources.readers.get())
    }

    test("each event source wakes a pending wait and subscriptions close") {
        for ((input, value) in examples) {
            val sources = TestAwaitSources()
            withTimeout(5.seconds) {
                val outcome = async { sources.coordinator.open(AwaitEventsRequest(listOf(input))).single() }
                sources.waitForReaders(setOf(input))
                sources.fire(input)
                assertEquals(AwaitEventsResult(listOf(value), false, clock.now()), outcome.await())
                assertEquals(0, sources.readers.get())
            }
        }
    }

    test("a change before subscription is observed, and an ANY winner cancels the other readers") {
        val input = examples.keys.last()
        val request = AwaitEventsRequest(examples.keys.toList() + CliAwaitEventInput.Timeout(30_000))
        val between = TestAwaitSources()
        val flow = between.coordinator.open(request)
        between.fire(input)
        withTimeout(5.seconds) {
            assertEquals(listOf(examples.getValue(input)), flow.single().triggered)
            assertEquals(0, between.readers.get())
            val competing = TestAwaitSources()
            val result = async { competing.coordinator.open(request).single() }
            competing.waitForReaders()
            competing.fire(input)
            assertEquals(listOf(examples.getValue(input)), result.await().triggered)
            assertEquals(0, competing.readers.get())
        }
    }

    test("shortest timeout wins and releases all subscriptions") {
        val sources = TestAwaitSources()
        val request = AwaitEventsRequest(examples.keys.toList() +
            listOf(CliAwaitEventInput.Timeout(30_000), CliAwaitEventInput.Timeout(80)))
        withTimeout(5.seconds) {
            val result = sources.coordinator.open(request).single()
            assertEquals(AwaitEventsResult(emptyList(), true, clock.now()), result)
            assertEquals(0, sources.readers.get())
        }
    }

    test("unknown targets fail before a ready event is returned") {
        val sources = TestAwaitSources(ready = true)
        for ((input, code) in listOf(
            CliAwaitEventInput.TerminalExited(EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAQ")) to BusinessErrorCode.SHELL_NOT_REGISTERED,
            CliAwaitEventInput.AcpSessionStopped(999) to BusinessErrorCode.SESSION_NOT_FOUND,
            CliAwaitEventInput.AgentStopped(999) to BusinessErrorCode.AGENT_NOT_FOUND,
            CliAwaitEventInput.AskUserAnswered(42, 999) to BusinessErrorCode.ASK_NOT_FOUND,
        )) {
            assertEquals(code, assertFailsWith<BusinessRejected> {
                sources.coordinator.open(AwaitEventsRequest(listOf(examples.keys.first(), input)))
            }.code)
        }
        assertEquals(0, sources.readers.get())
    }
}

val awaitEventsHttpTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("G79 permits operator bearer/cookie and both CLI credentials but rejects environment agents") {
        val coordinator = TestAwaitSources(ready = true).coordinator
        withAwaitHttp(coordinator) { f ->
            val request = AwaitEventsRequest(examples.keys.toList())
            val auth = listOf("operator", "cookie", f.agentCli, f.acpCli)
            for (credential in auth) {
                val response = f.client.post(f.url) { f.request(this, credential, request) }
                assertEquals(HttpStatusCode.OK, response.status)
                val result = response.bodyAsChannel().readResultAndEof()
                assertEquals(examples.values.toList(), result.triggered)
                assertEquals(false, result.timedOut)
            }
            f.assertError("environment", request.toWire(), BusinessErrorCode.FORBIDDEN)
            f.assertError(null, request.toWire(), BusinessErrorCode.UNAUTHENTICATED)
            f.assertError("cookie", request.toWire(), BusinessErrorCode.FORBIDDEN, csrf = false)
        }
    }

    test("route validates strict JSON and all targets before sending SSE") {
        withAwaitHttp(TestAwaitSources(ready = true).coordinator) { f ->
            f.assertError("operator", """{"events":[{"type":"timeout","duration_ms":"42"}]}""", BusinessErrorCode.INVALID_REQUEST)
            f.assertError("operator", """{"events":[{"type":"timeout","duration_ms":1.5}]}""", BusinessErrorCode.INVALID_REQUEST)
            f.assertError("operator", """{"events":[{"type":"timeout","duration_ms":0}]}""", BusinessErrorCode.INVALID_REQUEST)
            f.assertError("operator", """{"events":[{"type":"timeout","duration_ms":9223372036854775808}]}""", BusinessErrorCode.INVALID_REQUEST)
            f.assertError("operator", """{"events":[{"type":"timeout","duration_ms":10,"extra":true}]}""", BusinessErrorCode.INVALID_REQUEST)
            f.assertError("operator", """{"events":[]}""", BusinessErrorCode.INVALID_REQUEST)
            f.assertError("operator", AwaitEventsRequest(
                listOf(examples.keys.first(), CliAwaitEventInput.AskUserAnswered(42, 999)),
            ).toWire(), BusinessErrorCode.ASK_NOT_FOUND)
        }
    }

    test("pending G79 emits periodic keepalives, one terminal snapshot, then EOF") {
        val sources = TestAwaitSources()
        withTimeout(8.seconds) {
            withAwaitHttp(sources.coordinator) { f ->
                val input = examples.keys.first()
                f.client.preparePost(f.url) { f.request(this, "operator", AwaitEventsRequest(listOf(input))) }.execute { response ->
                    assertEquals(HttpStatusCode.OK, response.status)
                    assertTrue(response.headers[HttpHeaders.ContentType]?.startsWith("text/event-stream") == true)
                    val channel = response.bodyAsChannel()
                    repeat(2) {
                        assertEquals(": keepalive", channel.readLineStrict())
                        assertEquals("", channel.readLineStrict())
                    }
                    sources.waitForReaders(setOf(input))
                    sources.fire(input)
                    assertEquals(listOf(examples.getValue(input)), channel.readResultAndEof().triggered)
                }
                assertEquals(0, sources.readers.get())
            }
        }
    }

    test("timeout is a normal finite snapshot") {
        withAwaitHttp(AwaitEventsCoordinator({ AwaitEventObservation(null, emptyFlow()) }, clock)) { f ->
            val response = f.client.post(f.url) {
                f.request(this, "operator", AwaitEventsRequest(listOf(CliAwaitEventInput.Timeout(40))))
            }
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals(AwaitEventsResult(emptyList(), true, clock.now()), response.bodyAsChannel().readResultAndEof())
        }
    }

    test("disconnect cancels a wait without a timeout") {
        val sources = TestAwaitSources()
        withTimeout(8.seconds) {
            withAwaitHttp(sources.coordinator) { f ->
                val input = examples.keys.first()
                f.client.preparePost(f.url) { f.request(this, "operator", AwaitEventsRequest(listOf(input))) }.execute { response ->
                    assertEquals(HttpStatusCode.OK, response.status)
                    val channel = response.bodyAsChannel()
                    assertEquals(": keepalive", channel.readLineStrict())
                    sources.waitForReaders(setOf(input))
                    channel.cancel()
                }
                while (sources.readers.get() != 0) delay(10.milliseconds)
            }
        }
    }
}

private class AwaitHttpFixture(
    val client: HttpClient,
    private val origin: String,
    val agentCli: String,
    val acpCli: String,
) {
    val url = "$origin${GlobalBusinessRoutes.awaitEvents.pathTemplate}"

    fun request(builder: HttpRequestBuilder, credential: String?, body: AwaitEventsRequest) =
        request(builder, credential, body.toWire())

    private fun request(builder: HttpRequestBuilder, credential: String?, body: String, csrf: Boolean = true) = with(builder) {
        when (credential) {
            null -> Unit
            "cookie" -> {
                header(HttpHeaders.Cookie, "$CloudSessionCookieName=session")
                header(HttpHeaders.Origin, origin)
                if (csrf) header(BusinessCsrfHeader, BackendBusinessProtocol)
            }
            else -> bearerAuth(credential)
        }
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    suspend fun assertError(credential: String?, body: String, code: BusinessErrorCode, csrf: Boolean = true) {
        val response = client.post(url) { request(this, credential, body, csrf) }
        assertEquals(code.status, response.status.value)
        assertEquals(code, BusinessJson.decode(BusinessError.serializer(), response.bodyAsText()).code)
    }
}

private fun AwaitEventsRequest.toWire() = BusinessJson.encode(AwaitEventsRequest.serializer(), this)

private suspend fun ByteReadChannel.readResultAndEof(): AwaitEventsResult = withTimeout(5.seconds) {
    var result: AwaitEventsResult? = null
    while (true) {
        val first = readLineStrict() ?: break
        val frame = StringBuilder().append(first).append('\n')
        while (true) {
            val line = checkNotNull(readLineStrict()) { "Incomplete SSE frame" }
            frame.append(line).append('\n')
            if (line.isEmpty()) break
        }
        val value = BusinessSse.decodeFrame(frame.toString().encodeToByteArray(), BusinessSseEvent.Snapshot, AwaitEventsResult.serializer())
        if (value != null) {
            assertNull(result, "G79 must send only one snapshot")
            result = assertIs<BusinessSseFrame.Value<AwaitEventsResult>>(value).value
        }
    }
    checkNotNull(result) { "SSE ended before its terminal snapshot" }
}

private suspend fun withAwaitHttp(
    coordinator: AwaitEventsCoordinator,
    test: suspend (AwaitHttpFixture) -> Unit,
) = coroutineScope {
    val config = CloudBackendServerConfig(host = "127.0.0.1", port = 0, insecureHttp = true)
    val proxies = validateTransportConfig(config)
    val agentRegistry = AgentCliCredentialRegistry()
    val environment = EnvironmentId("await-event-fixture")
    val generation = ConnectionGeneration(1)
    val agentHost = AgentCliHostKey(AgentId(11), "invocation", environment, generation)
    val acpHost = AcpCliHostKey(AcpSessionId(13), "bridge", environment, generation)
    val acpRegistry = AcpCliCredentialRegistry(Any(), isLiveBridge = { it == acpHost })
    val agentToken = agentRegistry.issue(agentHost).plaintextToken
    val acpToken = acpRegistry.issue(acpHost)
    val operator = DeviceTokenRecord("op", "operator", createdAt = clock.now())
    val daemon = DeviceTokenRecord("env", "environment", TokenRole.EnvironmentAgent, environment, clock.now())
    val browser = VerifiedBrowserSession(BrowserAuthMethod.DeviceToken, operator, Clock.System.now() + 60.seconds)
    val authentication = CloudBusinessAuthentication(
        config, proxies, agentRegistry,
        resolvePrincipal = { call ->
            call.resolveOptionalSessionPrincipal(
                agentRegistry,
                verifyDevice = { token -> when (token) { "operator" -> operator; "environment" -> daemon; else -> null } },
                verifyBrowser = { id -> browser.takeIf { id == "session" } },
            )
        },
        isBrowserActive = { it == "session" },
        isTokenActive = { it == "op" },
        isLiveHost = { it == agentHost },
    )
    val subscriptions = CloudBusinessSubscriptions(this, config)
    val netty = embeddedServer(Netty, configure = { connector { host = config.host; port = config.port } }) {
        installCloudSessionCredentials(config, acpRegistry)
        routing {
            installCloudBusinessRoutes(
                authentication, subscriptions, CloudCommandAdmission(null, "await-http-fixture"),
                legacy = { _, _ -> error("G79 must not call legacy RPC") },
                timing = BusinessIoTiming(keepalive = 25.milliseconds),
            ) {
                registerAwaitEventDomain(coordinator)
            }
        }
    }
    try {
        netty.startSuspend(wait = false)
        val origin = "http://127.0.0.1:${netty.engine.resolvedConnectors().single().port}"
        HttpClient(CIO).use { test(AwaitHttpFixture(it, origin, agentToken, acpToken)) }
    } finally {
        withContext(NonCancellable) {
            subscriptions.stop()
            netty.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
        }
    }
}
