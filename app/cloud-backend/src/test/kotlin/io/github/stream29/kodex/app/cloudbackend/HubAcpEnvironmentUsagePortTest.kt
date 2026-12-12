package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.backend.AcpShellExecutionResult
import io.github.stream29.kodex.acp.contract.AcpAccountUsageState
import io.github.stream29.kodex.acp.contract.AcpAccountUsageUnavailableReason
import io.github.stream29.kodex.backend.http.BusinessCallException
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult.OneShotCommandOutput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.produceIn
import kotlinx.coroutines.withTimeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

val hubAcpEnvironmentUsagePortTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("G115-G117 use credential-free RunOneShotCommand dispatch and multiplex usage state through G82/G83") {
        withTimeout(60_000L) {
            withGlobalBusinessLiveFixture {
                val id = EnvironmentId("agy-usage-fixture")
                val probes = Channel<CompletableDeferred<OneShotCommandOutput>>(Channel.UNLIMITED)
                val beforeTerminals = cloud.environmentHub.terminalStore!!.list()
                lateinit var clientId: String
                daemon(id, "agy usage fixture", usageShell = { agentId, operation, injected ->
                    assertNull(agentId)
                    assertTrue(injected.isEmpty())
                    val oneShot = assertIs<EnvironmentOperation.RunOneShotCommand>(operation)
                    assertEquals(
                        EnvironmentOperation.RunOneShotCommand(
                            executable = "/opt/agy tools/agy",
                            arguments = listOf("usage", "--json"),
                            workingDirectory = "~",
                            timeoutMillis = 20_000L,
                            maxOutputBytes = 262_144,
                        ),
                        oneShot,
                    )
                    CompletableDeferred<OneShotCommandOutput>().also { probes.send(it) }.await()
                }) {
                    val port = HubAcpEnvironmentUsagePort(CloudEnvironmentRuntimeBridge(initialHub = cloud.environmentHub))
                    for (control in listOf('\r', '\n', '\u0000')) {
                        assertIs<AcpShellExecutionResult.Failed>(
                            port.runExecutable(id.value, "$control/agy", emptyList(), 5_000L),
                        )
                        assertIs<AcpShellExecutionResult.Failed>(
                            port.runExecutable(id.value, "agy", listOf("usage$control"), 5_000L),
                        )
                    }
                    assertIs<AcpShellExecutionResult.Failed>(
                        port.runExecutable(id.value, "   ", listOf("usage"), 5_000L),
                    )

                    business(multiplexSubscriptions = true) { global ->
                        clientId = global.upsertAcpClientConfig(
                            null, "AGY", id.value, "/opt/agy tools/agy", listOf("acp"), emptyMap(),
                        ).id
                        val missing = assertFailsWith<BusinessCallException> {
                            global.getAcpClientAccountUsage("missing-client")
                        }
                        assertEquals(BusinessErrorCode.ACP_CLIENT_NOT_FOUND, missing.reportedError?.code)
                        assertEquals(404, BusinessErrorCode.ACP_CLIENT_NOT_FOUND.status)
                        assertEquals(BusinessErrorCode.INVALID_REQUEST, assertFailsWith<BusinessCallException> {
                            global.refreshAcpClientAccountUsage(clientId, -1)
                        }.reportedError?.code)
                        assertEquals(AcpAccountUsageState.Idle, global.getAcpClientAccountUsage(clientId))
                        val states = global.getAcpClientAccountUsageFlow(clientId).produceIn(this)
                        try {
                            assertEquals(AcpAccountUsageState.Idle, states.receive())
                            assertEquals(BusinessErrorCode.ACP_CLIENT_NOT_FOUND, assertFailsWith<BusinessCallException> {
                                global.getAcpClientAccountUsageFlow("missing-client").first()
                            }.reportedError?.code)

                            val first = async { global.refreshAcpClientAccountUsage(clientId, 60) }
                            val reply = probes.receive()
                            assertIs<AcpAccountUsageState.Loading>(states.receive())
                            reply.complete(
                                OneShotCommandOutput(
                                    exitCode = 0,
                                    output = """{"command":{"name":"usage","data":{"groups":[]}}}""",
                                    timedOut = false,
                                    outputTruncated = false,
                                ),
                            )
                            first.await()
                            assertIs<AcpAccountUsageState.Available>(states.receive())

                            val timeout = async { global.refreshAcpClientAccountUsage(clientId, null) }
                            val timeoutReply = probes.receive()
                            assertIs<AcpAccountUsageState.Loading>(states.receive())
                            timeoutReply.complete(
                                OneShotCommandOutput(
                                    exitCode = null,
                                    output = "",
                                    timedOut = true,
                                    outputTruncated = false,
                                ),
                            )
                            timeout.await()
                            assertTrue("Timed out" in assertIs<AcpAccountUsageState.Failed>(states.receive()).message)

                            val truncated = async { global.refreshAcpClientAccountUsage(clientId, null) }
                            val largeReply = probes.receive()
                            assertIs<AcpAccountUsageState.Loading>(states.receive())
                            largeReply.complete(
                                OneShotCommandOutput(
                                    exitCode = 0,
                                    output = "",
                                    timedOut = false,
                                    outputTruncated = true,
                                ),
                            )
                            truncated.await()
                            assertTrue("256 KiB" in assertIs<AcpAccountUsageState.Failed>(states.receive()).message)
                        } finally {
                            states.cancel()
                        }
                    }
                }
                business(multiplexSubscriptions = true) { global ->
                    val state = assertIs<AcpAccountUsageState.Unavailable>(global.getAcpClientAccountUsage(clientId))
                    assertEquals(AcpAccountUsageUnavailableReason.EnvironmentOffline, state.reason)
                    val states = global.getAcpClientAccountUsageFlow(clientId).produceIn(this)
                    assertEquals(state, states.receive())
                    assertTrue(global.deleteAcpClientConfig(clientId))
                    assertTrue(states.receiveCatching().isClosed)
                }
                assertEquals(beforeTerminals, cloud.environmentHub.terminalStore!!.list())
                assertTrue(observations.any { it.operation == "G82" && it.sse })
                assertTrue(observations.any { it.operation == "G83" })
            }
        }
    }
}
