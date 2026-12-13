package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliHandlers
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliContext
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliEngine
import io.github.stream29.kodex.app.cloudbackend.cli.core.CliResult
import io.github.stream29.kodex.app.cloudbackend.cli.core.installCloudCliRoute
import io.github.stream29.kodex.app.cloudbackend.cli.streaming.registerCliEventAwaitCommand
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliWireProtocol
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.tool.awaitevent.AwaitEventsRequest
import io.github.stream29.kodex.tool.awaitevent.CliAwaitEventInput
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.single
import kotlinx.coroutines.test.runTest
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TestTimeSource

private const val TerminalId = "AAAAAAAAAAAAAAAAAAAAAA"

private val duplicateInputs = listOf(
    """{"type":"terminal_exited","terminal_id":"$TerminalId"},{"type":"terminal_exited","terminal_id":"$TerminalId"}""",
    """{"type":"agent_stopped","agent_id":4,"expected_cache_nonce":1},{"type":"agent_stopped","agent_id":4,"expected_cache_nonce":2}""",
    """{"type":"ask_user_answered","agent_id":4,"ask_id":8},{"type":"ask_user_answered","agent_id":4,"ask_id":8}""",
    """{"type":"timeout","duration_ms":10},{"type":"timeout","duration_ms":20}""",
).map { """{"events":[$it]}""" }

private val operatorCliIdentity = CallerIdentity.OperatorBearer(
    BusinessCredential(BusinessCredentialKey.Device("op"), "op", null) { true },
)

private fun eventAwaitEngine(): CliEngine = CliEngine(CliHandlers().apply {
    registerCliEventAwaitCommand(
        AwaitEventsCoordinator(observe = { error("The rejected request must not read any target.") }),
        CompletableDeferred(),
    )
})

val awaitEventLintRegressionTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("CLI rejects duplicate semantic keys as usage errors and documents unique targets") {
        val engine = eventAwaitEngine()
        val help = assertIs<CliResult.Text>(engine.execute(CliContext(
            operatorCliIdentity, CliInvocation.Command(listOf("event", "await", "--help"), tty = false),
        )))
        assertContains(help.body, "List each event target at most once.")
        assertContains(help.body, "Specify at most one timeout.")
        assertFalse("shortest" in help.body)
        for (payload in duplicateInputs) {
            val request = CliInvocation.Command(args = listOf("event", "await", "--json", payload), tty = false)
            val result = assertIs<CliResult.Text>(engine.execute(CliContext(operatorCliIdentity, request)))
            assertEquals(2, result.exitCode, payload)
            assertContains(result.body, "Invalid event await JSON.")
        }
    }

    test("POST /cli rejects duplicate semantic keys before committing an SSE stream") {
        val config = CloudBackendServerConfig(insecureHttp = true, publicBaseUrl = "http://localhost")
        val operator = DeviceTokenRecord("op", "operator", createdAt = Clock.System.now())
        val registry = AgentCliCredentialRegistry()
        val authentication = CloudBusinessAuthentication(
            protocolVersion = TestBusinessProtocolVersion,
            config = config,
            proxies = validateTransportConfig(config),
            agentCli = registry,
            resolvePrincipal = { call ->
                call.resolveOptionalSessionPrincipal(
                    registry,
                    verifyDevice = { token -> operator.takeIf { token == "operator" } },
                    verifyBrowser = { null },
                )
            },
            isBrowserActive = { false },
            isTokenActive = { it == operator.tokenId },
            isLiveHost = { false },
        )
        val engine = eventAwaitEngine()
        testApplication {
            application {
                installCloudSessionCredentials(config)
                routing { installCloudCliRoute(authentication, engine, protocolVersion = TestBusinessProtocolVersion) }
            }
            for (payload in duplicateInputs) {
                val request = CliInvocation.Command(args = listOf("event", "await", "--stdin"), tty = false, stdin = payload)
                val response = client.post(CliWireProtocol.Path) {
                    bearerAuth("operator")
                    header(BusinessProtocolHeader, TestBusinessProtocolVersion)
                    contentType(ContentType.Application.Json)
                    setBody(CliWireProtocol.encodeRequest(request))
                }
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("2", response.headers[CliWireProtocol.ExitCodeHeader], payload)
                assertEquals(ContentType.Text.Plain, response.contentType()?.withoutParameters())
                assertContains(response.bodyAsText(), "Invalid event await JSON.")
            }
        }
    }

    test("a single timeout expires and releases every coordinator subscription") {
        runTest {
            val now = Instant.parse("2026-12-06T12:00:00Z")
            val targets = listOf(
                CliAwaitEventInput.TerminalExited(EnvironmentTerminalRef(TerminalId)),
                CliAwaitEventInput.AgentStopped(4),
                CliAwaitEventInput.AskUserAnswered(4, 8),
            )
            val subscribed = mutableSetOf<CliAwaitEventInput>()
            val released = mutableSetOf<CliAwaitEventInput>()
            val coordinator = AwaitEventsCoordinator(
                observe = { input ->
                    AwaitEventObservation(null, flow {
                        subscribed += input
                        try {
                            awaitCancellation()
                        } finally {
                            released += input
                        }
                    })
                },
                clock = object : Clock {
                    override fun now() = now
                },
                timeSource = TestTimeSource(),
            )
            val result = coordinator.open(AwaitEventsRequest(targets + CliAwaitEventInput.Timeout(80))).single()
            assertTrue(result.timedOut)
            assertTrue(result.triggered.isEmpty())
            assertEquals(targets.toSet(), subscribed)
            assertEquals(subscribed, released)
        }
    }
}
