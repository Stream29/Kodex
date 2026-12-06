@file:OptIn(kotlin.time.ExperimentalTime::class, kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package io.github.stream29.kodex.cli.app

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessJsonContentType
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseContentType
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.rpc.client.http.BusinessHttpReply
import io.github.stream29.kodex.rpc.client.http.BusinessHttpRequest
import io.github.stream29.kodex.rpc.client.http.BusinessHttpTransport
import io.github.stream29.kodex.rpc.client.http.BusinessTransportUnavailable
import io.github.stream29.kodex.rpc.client.http.businessHttpClient
import io.github.stream29.kodex.rpc.client.http.httpGlobalBusiness
import io.github.stream29.kodex.rpc.client.http.httpOAuthAttemptBusiness
import io.github.stream29.kodex.rpc.contract.http.AgentBusiness
import io.github.stream29.kodex.rpc.contract.http.FrontendBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusiness
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.models.AwaitEventsResult
import io.github.stream29.kodex.rpc.models.AwaitTriggeredEvent
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalStatus
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject

val cliEventAwaitTest by testSuite(testConfig = TestConfig.testScope(isEnabled = false)) {
    test("event await help documents the CLI event fields and both input sources") {
        val output = mutableListOf<String>()
        assertEquals(0, dispatchCli(
            listOf("event", "await", "--help"),
            { message, error -> assertFalse(error); output += message },
            withMcpDomains = { _, _ -> fail("The event domain is built in") },
        ) { fail("Help must not execute the command") })
        val help = output.single()
        val fields = listOf(
            "--json", "--stdin", "terminal_id", "acp_session_id", "expected_turn_id",
            "agent_id", "expected_cache_nonce", "ask_id", "duration_ms",
        )
        fields.forEach { assertContains(help, it) }
    }

    test("inline input parses all sources with no implicit timeout") {
        val payload = """{"events":[$terminalEvent,
            {"type":"acp_session_stopped","acp_session_id":12,"expected_turn_id":"turn-3"},
            {"type":"agent_stopped","agent_id":42,"expected_cache_nonce":9007199254740997},
            {"type":"ask_user_answered","agent_id":42,"ask_id":1}]}"""
        assertEquals(0, dispatchCli(listOf("event", "await", "--json", payload), { message, _ -> fail(message) }) {
            val command = assertIs<EventAwaitCommand>(it)
            val request = assertIs<CliPayloadInput.Inline<AwaitEventsRequest>>(command.arguments).value
            assertEquals(
                listOf(
                    CliAwaitEventInput.TerminalExited(terminalId),
                    CliAwaitEventInput.AcpSessionStopped(12, "turn-3"),
                    CliAwaitEventInput.AgentStopped(42, 9007199254740997L),
                    CliAwaitEventInput.AskUserAnswered(42, 1),
                ),
                request.events,
            )
            assertEquals(null, request.timeoutDelay)
            0
        })
    }

    test("inline and stdin accept exactly one source and apply strict event validation") {
        runTest {
            val invalid = listOf(
                """{"events":[]}""",
                """{"name":"Not a CLI field","events":[$terminalEvent]}""",
                """{"events":[{"type":"terminal_exited","session_id":42}]}""",
                """{"events":[{"type":"agent_stopped","agent_id":"42"}]}""",
                """{"events":[{"type":"timeout","duration_ms":1,"unexpected":true}]}""",
                """{"events":[{"type":"timeout","duration_ms":1,"duration_ms":2}]}""",
            ) + listOf("0", "-1", "\"300\"", "1.5", "1e3", "9223372036854775807", "9223372036854775808")
                .map { """{"events":[{"type":"timeout","duration_ms":$it}]}""" }
            val invalidArguments = listOf(emptyList(), listOf("--json", terminalRequest, "--stdin")) +
                invalid.map { listOf("--json", it) }
            for (args in invalidArguments) {
                val diagnostics = mutableListOf<String>()
                val code = dispatchCli(
                    listOf("event", "await") + args,
                    { message, error -> assertTrue(error); diagnostics += message },
                ) { fail("Invalid arguments entered execution") }
                assertNotEquals(0, code, args.toString())
                assertTrue(diagnostics.isNotEmpty(), args.toString())
            }
            val services = eventServices { _, _ -> fail("Invalid stdin made a service call") }
            for (payload in invalid) {
                val stdout = mutableListOf<String>()
                assertFailsWith<IllegalArgumentException>(payload) {
                    runEvent(services, listOf("--stdin"), stdout, readStdin = { payload })
                }
                assertTrue(stdout.isEmpty())
            }
        }
    }

    test("an interrupted event stream reconnects with decreasing timeouts and gets the current event") {
        runTest {
            val requests = mutableListOf<AwaitEventsRequest>()
            val replies = mutableListOf<EventReply>()
            val services = eventServices { attempt, request ->
                assertTrue(request.target.endsWith("/events/await"))
                assertEquals("POST", request.method.name)
                requests += decodeCliAwaitEvents(checkNotNull(request.body))
                when (attempt) {
                    0 -> EventReply(request, BusinessSseKeepalive, afterBody = {
                        delay(125)
                        -1 // EOF before a terminal snapshot
                    })
                    1 -> throw BusinessTransportUnavailable()
                    2 -> {
                        assertTrue(currentTime >= 300) // the terminal exited while disconnected
                        assertTrue(replies.all { it.closed })
                        EventReply(request, triggeredFrame)
                    }
                    else -> fail("Result did not end the wait")
                }.also(replies::add)
            }
            val payload = """{"events":[$terminalEvent,{"type":"timeout","duration_ms":1500},{"type":"timeout","duration_ms":1000}]}"""
            val stdout = mutableListOf<String>()
            var reads = 0
            assertEquals(0, runEvent(
                services, listOf("--stdin"), stdout,
                readStdin = { reads++; payload },
                now = { if (currentTime == 0L) wallStart else wallStart + 1.days },
            ))
            assertEquals(1, reads)
            assertEquals(listOf(1000L, 775L, 575L), requests.map { it.timeoutDelay?.inWholeMilliseconds })
            assertEquals(listOf(2, 1, 1), requests.map { it.events.filterIsInstance<CliAwaitEventInput.Timeout>().size })
            assertTrue(requests.all { it.events.first() == CliAwaitEventInput.TerminalExited(terminalId) })
            assertEquals(triggeredResult, CliToolJson.decodeFromString(AwaitEventsResult.serializer(), stdout.single()))
            assertTrue(replies.all { it.closed })
        }
    }

    test("a clean empty flow reconnects with an unchanged request when no timeout is set") {
        runTest {
            val request = decodeCliAwaitEvents(terminalRequest)
            val delegate = eventServices { _, _ -> fail("Unexpected HTTP request") }.global
            val attempts = mutableListOf<AwaitEventsRequest>()
            val global = object : GlobalBusiness by delegate {
                override fun awaitEvents(request: AwaitEventsRequest): Flow<AwaitEventsResult> {
                    attempts += request
                    return if (attempts.size == 1) emptyFlow() else flowOf(triggeredResult)
                }
            }
            assertEquals(triggeredResult, awaitCliEvents(global, request, { wallStart }, testScheduler.timeSource))
            assertEquals(listOf(request, request), attempts)
            assertEquals(100L, currentTime)
        }
    }

    test("local deadline cancels an in-flight request and emits one successful timeout result") {
        runTest {
            val request = """{"events":[$terminalEvent,{"type":"timeout","duration_ms":250}]}"""
            lateinit var reply: EventReply
            val services = eventServices { attempt, sent ->
                assertEquals(0, attempt)
                EventReply(sent, BusinessSseKeepalive, afterBody = { awaitCancellation() }).also { reply = it }
            }
            val stdout = mutableListOf<String>()
            assertEquals(0, runEvent(services, listOf("--json", request), stdout))
            val value = stdout.single()
            assertEquals("true", Json.parseToJsonElement(value).jsonObject.getValue("timed_out").toString())
            assertEquals(
                AwaitEventsResult(emptyList(), true, wallStart + 250.milliseconds),
                CliToolJson.decodeFromString(AwaitEventsResult.serializer(), value),
            )
            assertEquals(250L, currentTime)
            assertTrue(reply.closed)
        }
    }

    test("local deadline also applies during backoff and rejects an overflowing wall deadline") {
        runTest {
            val request = """{"events":[{"type":"timeout","duration_ms":25}]}"""
            var attempts = 0
            val services = eventServices { _, _ -> attempts++; throw BusinessTransportUnavailable() }
            val stdout = mutableListOf<String>()
            assertFailsWith<IllegalArgumentException> {
                runEvent(services, listOf("--json", request), stdout, now = { Instant.fromEpochSeconds(Long.MAX_VALUE) })
            }
            assertEquals(0, attempts)
            assertTrue(stdout.isEmpty())
            assertEquals(0, runEvent(services, listOf("--json", request), stdout))
            assertTrue(CliToolJson.decodeFromString(AwaitEventsResult.serializer(), stdout.single()).timedOut)
            assertEquals(1, attempts)
            assertEquals(25L, currentTime)
        }
    }

    test("persistent transport failures exhaust a bounded backoff and print no result") {
        runTest {
            val attempts = mutableListOf<Long>()
            val services = eventServices { _, _ -> attempts += currentTime; throw BusinessTransportUnavailable() }
            val stdout = mutableListOf<String>()
            val failure = assertFailsWith<IllegalStateException> {
                runEvent(services, listOf("--json", terminalRequest), stdout)
            }
            assertContains(failure.message.orEmpty(), "could not reconnect")
            assertEquals(listOf(0L, 100L, 300L, 700L, 1500L, 3100L, 5100L, 7100L, 9100L), attempts)
            assertTrue(stdout.isEmpty())
        }
    }

    test("permission and missing-target errors are nonzero and never retried") {
        runTest {
            for (code in listOf(BusinessErrorCode.FORBIDDEN, BusinessErrorCode.SHELL_NOT_REGISTERED)) {
                val services = eventServices { attempt, request ->
                    assertEquals(0, attempt)
                    EventReply(
                        request, BusinessJson.encode(BusinessError.serializer(), BusinessError(code, request.requestId)),
                        status = code.status, contentType = BusinessJsonContentType,
                    )
                }
                val stdout = mutableListOf<String>()
                val stderr = mutableListOf<String>()
                assertEquals(1, runCliSafely({}, stderr::add) {
                    runEvent(services, listOf("--json", terminalRequest), stdout)
                })
                assertTrue(stdout.isEmpty())
                assertContains(stderr.single(), "Unable to run Kodex:")
            }
            assertEquals(0L, currentTime)
        }
    }

    test("caller cancellation closes the stream without producing a timeout result") {
        runTest {
            lateinit var reply: EventReply
            val services = eventServices { attempt, request ->
                assertEquals(0, attempt)
                EventReply(request, BusinessSseKeepalive, afterBody = { awaitCancellation() }).also { reply = it }
            }
            val stdout = mutableListOf<String>()
            val wait = async {
                runEvent(services, listOf("--json", """{"events":[$terminalEvent,{"type":"timeout","duration_ms":250}]}"""), stdout)
            }
            runCurrent()
            wait.cancel()
            wait.join()
            assertTrue(wait.isCancelled)
            assertTrue(reply.closed)
            assertTrue(stdout.isEmpty())
            assertEquals(0L, currentTime)
        }
    }
}

private val terminalId = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
private val wallStart = Instant.parse("2026-12-06T00:00:00Z")
private val terminalEvent = """{"type":"terminal_exited","terminal_id":"${terminalId.value}"}"""
private val terminalRequest = """{"events":[$terminalEvent]}"""
private val triggeredResult = AwaitEventsResult(
    listOf(AwaitTriggeredEvent.TerminalExited(terminalId, EnvironmentTerminalStatus.Exited, 7)), false, wallStart,
)
private val triggeredFrame = BusinessSse.frame(
    BusinessSseEvent.Snapshot, GlobalBusinessRoutes.awaitEvents.responseSerializer, triggeredResult,
)

private suspend fun TestScope.runEvent(
    services: FrontendBusiness,
    args: List<String>,
    stdout: MutableList<String>,
    readStdin: () -> String = { fail("Unexpected stdin read") },
    now: () -> Instant = { wallStart + currentTime.milliseconds },
): Int = dispatchCli(listOf("event", "await") + args, { message, _ -> fail(message) }) { leaf ->
    executeCliToolCommand(
        assertIs<EventAwaitCommand>(leaf), services, readStdin = readStdin, writeStdout = stdout::add,
        now = now, timeSource = testScheduler.timeSource,
    )
}

private fun eventServices(
    open: suspend (attempt: Int, request: BusinessHttpRequest) -> BusinessHttpReply,
): FrontendBusiness {
    val http = businessHttpClient(object : BusinessHttpTransport {
        private var attempt = 0
        override suspend fun open(owner: CoroutineScope, request: BusinessHttpRequest): BusinessHttpReply =
            open(attempt++, request)
    })
    return object : FrontendBusiness {
        override val global: GlobalBusiness = httpGlobalBusiness(http, httpOAuthAttemptBusiness(http))
        override val agent: AgentBusiness get() = error("Event waits must not use AgentBusiness")
    }
}

private class EventReply(
    request: BusinessHttpRequest,
    body: String,
    override val status: Int = 200,
    override val contentType: String = BusinessSseContentType,
    private val afterBody: suspend () -> Int = { -1 },
) : BusinessHttpReply {
    override val requestId: String = request.requestId
    private val bytes = body.encodeToByteArray()
    private var consumed = 0
    var closed = false
        private set

    override suspend fun read(destination: ByteArray, offset: Int, length: Int): Int {
        if (consumed == bytes.size) return afterBody()
        val count = minOf(length, bytes.size - consumed)
        bytes.copyInto(destination, offset, consumed, consumed + count)
        consumed += count
        return count
    }

    override fun close() {
        closed = true
    }
}
