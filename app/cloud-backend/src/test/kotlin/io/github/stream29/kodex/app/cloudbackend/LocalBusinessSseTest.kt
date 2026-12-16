package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessSse
import io.github.stream29.kodex.backend.http.BusinessSseEvent
import io.github.stream29.kodex.backend.http.BusinessSseFrame
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.ktor.utils.io.readBuffer
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.net.http.HttpClient
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

private fun state(id: Int) = "/api/agents/$id/turn/state/changes"

class CloudBusinessSseProgressTest {
    @kotlin.test.Test fun perChunkProgressCanExceedTheIdleBudgetButNotTheFrameBudget() = runTest {
        val chunk = 8 * 1024
        val wait = 15.seconds
        val conduit = io.ktor.utils.io.ByteChannel(autoFlush = true)
        try {
            val valid = async { conduit.writeFrame(ByteArray(chunk * 3), wait) { delay(10.seconds) } }
            repeat(3) { conduit.readBuffer(chunk.toLong()) }
            valid.await()
            assertFailsWith<BusinessSlowWriter> {
                conduit.writeFrame(ByteArray(chunk), wait) { delay(16.seconds) }
            }
            assertFailsWith<BusinessSlowWriter> {
                coroutineScope {
                    val writing = async { conduit.writeFrame(ByteArray(chunk * 7), wait) { delay(10.seconds) } }
                    repeat(5) { conduit.readBuffer(chunk.toLong()) }
                    writing.await()
                }
            }
        } finally {
            conduit.cancel(null)
        }
    }
}

private suspend fun LocalSseReply.checkStateTerminal(code: BusinessErrorCode) {
    val frame = BusinessSse.decodeFrame(
        nextEvent().encodeToByteArray(), BusinessSseEvent.Snapshot, StatelessAgentRoutes.turnState.responseSerializer,
    )
    assertEquals(code, assertIs<BusinessSseFrame.Error>(frame).error.code)
    assertNull(nextFrame())
}

val localBusinessSseTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("real HTTP SSE credential and instance BUSY remain head errors and release on disconnect") {
        val config = CloudBackendServerConfig(sseMaxPerCredential = 1, sseMaxPerInstance = 2)
        withLocalBusinessSse(HttpClient.Version.HTTP_2, config) { fixture, client ->
            client.openLocal(fixture, localModels, 0).use { first ->
                assertEquals(HttpClient.Version.HTTP_2, first.response.version())
                assertEquals("event: snapshot\ndata: []\n\n", first.nextEvent())
                client.openLocal(fixture, localModels, 0).use { it.checkHeadError(BusinessErrorCode.BUSY) }
                assertTrue(fixture.observations.any { it.sseLimit == BusinessSseLimitReason.CredentialFull && it.status == 429 })
                client.openLocal(fixture, localModels, 1).use { second ->
                    assertEquals("event: snapshot\ndata: []\n\n", second.nextEvent())
                    client.openLocal(fixture, localModels, 2).use { it.checkHeadError(BusinessErrorCode.BUSY) }
                    assertTrue(fixture.observations.any { it.sseLimit == BusinessSseLimitReason.InstanceFull && it.status == 429 })
                    client.openLocal(fixture, localUnary, 2).use {
                        assertEquals(200, it.status)
                        assertEquals("[]", it.body())
                    }
                }
                awaitSseState { fixture.subscriptions.snapshot().open == 1 }
                val pendingWrite = fixture.holdWriteUntilReset("replacement")
                client.openLocal(fixture, localModels, 2, track = "replacement").use {
                    assertEquals(HttpClient.Version.HTTP_2, it.response.version())
                    assertEquals("event: snapshot\ndata: []\n\n", it.nextEvent())
                    withTimeout(4.seconds) { pendingWrite.await() }
                }
            }
            awaitSseState { fixture.subscriptions.isIdle() }
            assertEquals(2, fixture.subscriptions.snapshot().peakTotal)
        }
    }

    test("first-frame failure, late error and terminal output EOF all release SSE capacity") {
        withLocalBusinessSse(HttpClient.Version.HTTP_1_1) { fixture, client ->
            client.openLocal(fixture, state(38)).use { it.checkHeadError(BusinessErrorCode.AGENT_NOT_FOUND) }
            awaitSseState { fixture.subscriptions.isIdle() }
            client.openLocal(fixture, state(39)).use {
                assertEquals(200, it.status)
                assertTrue(it.nextEvent().startsWith("event: snapshot\n"))
                it.checkStateTerminal(BusinessErrorCode.AGENT_NOT_FOUND)
            }
            val terminalRoute = GlobalBusinessRoutes.followEnvironmentTerminalOutput
            client.openLocal(fixture, localTerminalFollow).use {
                assertEquals(200, it.status)
                val first = BusinessSse.decodeFrame(
                    it.nextEvent().encodeToByteArray(),
                    BusinessSseEvent.Snapshot,
                    terminalRoute.responseSerializer,
                )
                assertEquals(
                    terminalTestFrame(localTerminalRef, TerminalLifecycle.Running, "a中🙂"),
                    assertIs<BusinessSseFrame.Value<EnvironmentTerminalOutputFrame>>(first).value,
                )
                val second = BusinessSse.decodeFrame(
                    it.nextEvent().encodeToByteArray(),
                    BusinessSseEvent.Snapshot,
                    terminalRoute.responseSerializer,
                )
                assertEquals(
                    terminalTestFrame(localTerminalRef, TerminalLifecycle.Exited(0), "\r\n终", offset = 8uL),
                    assertIs<BusinessSseFrame.Value<EnvironmentTerminalOutputFrame>>(second).value,
                )
                assertNull(it.nextFrame())
            }
            awaitSseState { fixture.subscriptions.isIdle() }
            assertTrue(fixture.observations.any { it.operation == terminalRoute.id && it.outcome == BusinessOutcome.Eof })
        }
    }

    test("encoded frame budget reports BUSY before headers and as a terminal SSE error after headers") {
        withLocalBusinessSse(HttpClient.Version.HTTP_1_1, frameBudget = 1024) { fixture, client ->
            client.openLocal(fixture, state(41)).use { it.checkHeadError(BusinessErrorCode.BUSY) }
            awaitSseState { fixture.subscriptions.isIdle() }
            client.openLocal(fixture, state(43)).use {
                assertEquals(200, it.status)
                assertTrue(it.nextEvent().startsWith("event: snapshot\n"))
                fixture.trigger.complete(Unit)
                it.checkStateTerminal(BusinessErrorCode.BUSY)
            }
            awaitSseState { fixture.subscriptions.isIdle() }
            assertEquals(listOf(429, 200), fixture.observations.filter { it.sseLimit == BusinessSseLimitReason.FrameBudget }.map { it.status })
            assertTrue(fixture.subscriptions.snapshot().peakInFlightBytes in 1..1024)
            client.openLocal(fixture, localModels).use { assertEquals("event: snapshot\ndata: []\n\n", it.nextEvent()) }
            awaitSseState { fixture.subscriptions.isIdle() }
        }
    }

    test("revoke before first snapshot releases pending; stop ends the remaining healthy stream") {
        withLocalBusinessSse(HttpClient.Version.HTTP_2) { fixture, client ->
            coroutineScope {
                client.openLocal(fixture, localState, credential = 1).use { healthy ->
                    assertTrue(healthy.nextEvent().startsWith("event: snapshot\n"))
                    val pending = async { client.openLocal(fixture, state(40)).use { it.checkHeadError(BusinessErrorCode.UNAUTHENTICATED) } }
                    withTimeout(3.seconds) { fixture.waitingForFirst.await() }
                    assertEquals(1, fixture.subscriptions.snapshot().pending)
                    fixture.subscriptions.revokeDevice("0")
                    pending.await()
                    assertEquals(0, fixture.subscriptions.snapshot().pending)
                    fixture.subscriptions.stop()
                    healthy.checkStateTerminal(BusinessErrorCode.UNAVAILABLE)
                }
            }
            awaitSseState { fixture.subscriptions.isIdle() }
        }
    }

    for (version in HttpClient.Version.entries) {
        test("real $version slow reader times out without ending the healthy stream") {
            val timing = BusinessIoTiming(keepalive = 150.milliseconds, write = 800.milliseconds)
            withLocalBusinessSse(version, timing = timing) { fixture, client ->
                client.openLocal(fixture, localSidebar, track = "healthy").use { healthy ->
                    assertEquals(version, healthy.response.version())
                    assertEquals("event: snapshot\ndata: \"0\"\n\n", healthy.nextEvent())
                    client.openLocal(fixture, state(42), track = "slow").use { slow ->
                        assertEquals(version, slow.response.version())
                        assertEquals(200, slow.status)
                        val healthyConnection = assertNotNull(fixture.trackedConnections["healthy"])
                        val slowConnection = assertNotNull(fixture.trackedConnections["slow"])
                        assertEquals(version == HttpClient.Version.HTTP_2, healthyConnection == slowConnection)
                        fixture.trigger.complete(Unit)
                        // Never consume slow.body(); this is real TCP/HTTP2 flow control.
                        awaitSseState { fixture.subscriptions.snapshot().inFlightBytes >= 1024 * 1024 }
                        client.openLocal(fixture, localUnary).use { assertEquals("[]", it.body()) }
                        awaitSseState(12.seconds) { fixture.observations.any { it.sseLimit == BusinessSseLimitReason.SlowWriter } }
                        awaitSseState { fixture.subscriptions.snapshot().let { it.open == 1 && it.pending == 0 && it.inFlightBytes == 0 } }
                        fixture.tick.value = 1
                        assertEquals("event: snapshot\ndata: \"1\"\n\n", healthy.nextEvent())
                        client.openLocal(fixture, localUnary, track = "unary").use {
                            assertEquals(200, it.status)
                            assertEquals("[]", it.body())
                        }
                        if (version == HttpClient.Version.HTTP_2) assertEquals(healthyConnection, fixture.trackedConnections["unary"])
                    }
                }
                awaitSseState { fixture.subscriptions.isIdle() }
            }
        }
    }

    test("real HTTP_2 concurrent unary and reset streams flush promptly alongside an active SSE stream") {
        withLocalBusinessSse(HttpClient.Version.HTTP_2) { fixture, client ->
            client.openLocal(fixture, localSidebar, track = "sse").use { sse ->
                assertEquals(HttpClient.Version.HTTP_2, sse.response.version())
                assertEquals("event: snapshot\ndata: \"0\"\n\n", sse.nextEvent())
                val sseConnection = assertNotNull(fixture.trackedConnections["sse"])
                withTimeout(5.seconds) {
                    coroutineScope {
                        val burst = List(16) { idx ->
                            async {
                                client.openLocal(fixture, localUnary, track = "burst-$idx").use {
                                    assertEquals(200, it.status)
                                    assertEquals("[]", it.body())
                                }
                            }
                        }
                        client.openLocal(fixture, localModels, credential = 1).use { cancelled ->
                            assertEquals("event: snapshot\ndata: []\n\n", cancelled.nextEvent())
                        }
                        burst.awaitAll()
                    }
                }
                awaitSseState { fixture.subscriptions.snapshot().open == 1 }
                withTimeout(2.seconds) {
                    client.openLocal(fixture, localUnary, track = "after").use {
                        assertEquals(200, it.status)
                        assertEquals("[]", it.body())
                    }
                }
                assertEquals(sseConnection, fixture.trackedConnections["after"])
            }
            awaitSseState { fixture.subscriptions.isIdle() }
        }
    }
}
