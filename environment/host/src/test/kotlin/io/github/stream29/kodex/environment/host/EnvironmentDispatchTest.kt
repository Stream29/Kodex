@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.environment.host

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBridgeCloseCause
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.StdioMcpSpec
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.buildJsonObject

private object NoopFrameSession : EnvironmentFrameSession {
    override suspend fun receive(): EnvironmentFrame? = null
    override suspend fun send(frame: EnvironmentFrame) = Unit
    override suspend fun sendControl(frame: EnvironmentControlFrame) = Unit
    override suspend fun awaitClose(): EnvironmentClose? = null
    override suspend fun close(reason: EnvironmentClose) = Unit
}

private fun minimalChannel(): EnvironmentChannel = EnvironmentChannel(
    stateLock = Any(),
    onStdioConnected = { _, _, _ -> },
    onStdioDisconnected = {},
    onStdioState = { _, _ -> },
    admitStdio = { _, _, _ -> true },
    store = object : EnvironmentStore {
        override val ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined
        override fun listEnvironments(): List<PersistedEnvironmentRecord> = emptyList()
        override fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean = false
        override fun upsertEnvironment(environmentId: EnvironmentId, displayName: String, osPlatform: OsPlatform, hostname: String) = error("unused")
        override fun nextConnectionGeneration(environmentId: EnvironmentId): ConnectionGeneration? = null
        override fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration): Boolean = false
        override fun updateEnvironmentHeartbeat(environmentId: EnvironmentId, heartbeatAt: Instant, generation: ConnectionGeneration): Boolean = false
        override fun getEnvironment(environmentId: EnvironmentId): PersistedEnvironmentRecord? = null
        override fun renameEnvironment(environmentId: EnvironmentId, displayName: String): PersistedEnvironmentRecord? = null
    },
    auth = object : EnvironmentAuthPort {
        override val backendInstanceId: BackendInstanceId = BackendInstanceId("backend-model-test")
        override fun isTokenActive(tokenId: String): Boolean = true
        override fun findRevokedConnections(connections: Collection<ActiveConnectionAuthCheck>): Set<ActiveConnectionAuthCheck> = emptySet()
        override suspend fun issueEnrollment(token: String, enrollment: StoredEnvironmentEnrollment, ttl: Duration) = Unit
        override suspend fun consumeEnrollment(token: String): StoredEnvironmentEnrollment? = null
        override suspend fun issueDeviceTokens(environmentId: EnvironmentId, displayName: String) = error("unused")
    },
    injector = object : EnvironmentEnvInjector {
        override suspend fun inject(environmentId: EnvironmentId, operation: EnvironmentOperation.SpawnTerminal, agentId: AgentId, invocationId: String?) = error("unused")
        override suspend fun revokeCredential(credentialId: String) = Unit
        override suspend fun revokeByEnvironment(environmentId: EnvironmentId, generation: ConnectionGeneration?) = Unit
    },
    onShellsDiscovered = OnShellsDiscovered { _, _, _ -> },
    onRevoked = OnEnvironmentRevoked { false to emptyList() },
    owners = object : EnvironmentOwnerDirectory {
        override val changes: String = "changes"
        override fun takeover(id: EnvironmentId): String = "takeover:${id.value}"
        override suspend fun current(id: EnvironmentId): EnvironmentOwner? = null
        override suspend fun snapshot(ids: List<EnvironmentId>): Map<EnvironmentId, EnvironmentOwner> = emptyMap()
        override suspend fun signal(channel: String) = Unit
        override suspend fun claim(id: EnvironmentId, owner: EnvironmentOwner): Boolean = true
        override suspend fun renew(id: EnvironmentId, owner: EnvironmentOwner): Boolean = true
        override suspend fun release(id: EnvironmentId, owner: EnvironmentOwner): Boolean = true
        override suspend fun <T> withSubscription(channel: String, capacity: Int, block: suspend (ReceiveChannel<*>) -> T): T = error("unused")
    },
    commands = object : EnvironmentCommandStore {
        override fun route(id: EnvironmentId, owner: EnvironmentOwner, ttl: Long): CommandRoute = error("unused")
    },
    replicaId = "replica-model",
    config = EnvironmentHubConfig(),
    clock = Clock.System,
    openAcp = { _, _ -> },
    diagnostics = object : EnvironmentDiagnostics {
        override fun forLog(failure: Throwable): Throwable = failure
        override fun describe(failure: Throwable): String = failure.message.orEmpty()
    },
    streams = object : BoundedByteStreamFactory {
        override suspend fun create(id: String, owner: String, direction: String, generation: Long, creatorWrites: Boolean, ttl: Duration, metadata: String) = error("unused")
        override suspend fun claim(id: String, owner: String, direction: String) = BoundedByteStream.Claim.Gone
    },
    rateLimiter = IpAttemptLimiter { true },
    newEnrollmentToken = { "enr-model" },
)

val environmentDispatchTest by testSuite {
    test("remote call failure classification, diagnostic sanitization, config bounds, and AgentHello version precheck") {
        val envId = EnvironmentId("env-unit-1")
        for (reason in NotDispatchedReason.entries) {
            val state = RemoteCallState.FailedNotDispatched(reason = reason, message = "reason=$reason")
            assertFalse(state.sideEffectsPossible)
            val msg = formatRemoteCallFailureForAgent(envId, state)
            assertTrue("FAILED_NOT_DISPATCHED" in msg && "no side effects occurred" in msg)
        }
        for (reason in DisconnectReason.entries) {
            val state = RemoteCallState.FailedDisconnectedUnknownOutcome(ConnectionGeneration(3L), reason, "dropped")
            assertTrue(state.sideEffectsPossible)
            val msg = formatRemoteCallFailureForAgent(envId, state)
            assertTrue("FAILED_DISCONNECTED_UNKNOWN_OUTCOME" in msg && "side effects MAY have occurred" in msg && reason.name in msg)
        }

        val rawSecret = "sk-proj-secret12345678901234567890"
        val safe = ExecutionCallId("call-1\nBearer $rawSecret\tkdx_${"a".repeat(43)}").safeDiagnosticId()
        assertFalse('\n' in safe || '\r' in safe || '\t' in safe || rawSecret in safe)
        assertTrue("\\u000a" in safe && "[redacted]" in safe)

        assertFailsWith<IllegalArgumentException> { EnvironmentHubConfig(heartbeatIntervalMillis = 0L) }
        assertFailsWith<IllegalArgumentException> { EnvironmentHubConfig(heartbeatIntervalMillis = 500L, deadTimeoutMillis = 500L) }
        assertFailsWith<IllegalArgumentException> { EnvironmentHubConfig(agentCliTokenTtlSeconds = -1L) }

        assertEquals(
            "0.14.2",
            mismatchedAgentHelloProtocolVersion("""{"frame_type":"agent_hello","protocolVersion":"0.14.2","capabilities":{}}""", "0.15.0"),
        )
        assertEquals(
            "5",
            mismatchedAgentHelloProtocolVersion("""{"frame_type":"agent_hello","protocolVersion":5}""", "0.15.0"),
        )
        assertNull(mismatchedAgentHelloProtocolVersion("""{"frame_type":"agent_hello","protocolVersion":"0.15.0"}""", "0.15.0"))
        assertNull(mismatchedAgentHelloProtocolVersion("""{"frame_type":"heartbeat","protocolVersion":"0.14.2"}""", "0.15.0"))
        assertNull(mismatchedAgentHelloProtocolVersion("not-json", "0.15.0"))
    }

    test("AgentSessionOutgoing enforces heartbeat preemption, config sync coalescing, ACP backpressure/barriers/sealing, anti-starvation, and close quota reclamation") {
        val gen = ConnectionGeneration(7L)
        val outgoing = AgentSessionOutgoing(gen, controlMaxBytes = 1024L, acpDataMaxFrames = 2, acpDataMaxBytes = 1024L)

        // Heartbeat coalescing preempts control & ACP data.
        val dispatch1 = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-1"), gen, operation = EnvironmentOperation.StatFile("/work"))
        val acpWire1 = encodeAcpBinaryFrame(gen, "b-1", AcpBinaryEncoding.Identity, "aaa".encodeToByteArray())
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(dispatch1))
        assertTrue(outgoing.sendAcpBinaryFrame("b-1", acpWire1))
        outgoing.requestHeartbeat(100L)
        outgoing.requestHeartbeat(250L)
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.Heartbeat(gen, 250L)), outgoing.nextItemOrNull())
        assertEquals(OutboundWsItem.Control(dispatch1), outgoing.nextItemOrNull())
        assertContentEquals(acpWire1, assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull()).frame.data)
        assertEquals(0L, outgoing.acpDataQueuedBytesForTest())

        // Config sync coalescing stays ordered ahead of subsequent McpCallTool even when control lane is saturated.
        val large = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-large"), gen, operation = EnvironmentOperation.ApplyPatch("/work", "p".repeat(1200)))
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(large))
        assertTrue(outgoing.enqueueConfigSync(EnvironmentControlFrame.McpStdioConfigSync(gen, 2L, mapOf("s" to StdioMcpSpec("old")))))
        assertTrue(outgoing.enqueueConfigSync(EnvironmentControlFrame.McpStdioConfigSync(gen, 3L, mapOf("s" to StdioMcpSpec("new")))))
        assertEquals(OutboundWsItem.Control(large), outgoing.nextItemOrNull())
        val mcpCall = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-mcp"), gen, operation = EnvironmentOperation.McpCallTool("s", "echo", buildJsonObject {}))
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(mcpCall))
        assertEquals(3L, assertIs<EnvironmentControlFrame.McpStdioConfigSync>(assertIs<OutboundWsItem.Control>(outgoing.nextItemOrNull()).frame).revision)
        assertEquals(OutboundWsItem.Control(mcpCall), outgoing.nextItemOrNull())

        // Bounded ACP backpressure, tail close barrier sealing, anti-starvation after 8 controls, and urgent close preemption.
        coroutineScope {
            val chunkA = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "A".encodeToByteArray())
            val chunkB = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "B".encodeToByteArray())
            val chunkC = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "C".encodeToByteArray())
            assertTrue(outgoing.sendAcpBinaryFrame("b-2", chunkA))
            assertTrue(outgoing.sendAcpBinaryFrame("b-2", chunkB))
            val blocked = async(start = CoroutineStart.UNDISPATCHED) { outgoing.sendAcpBinaryFrame("b-2", chunkC) }
            assertFalse(blocked.isCompleted)
            assertContentEquals(chunkA, assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull()).frame.data)
            assertTrue(blocked.await())

            val normalClose = EnvironmentControlFrame.AcpBridgeClose(gen, "b-2")
            val barrierBytes = EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), normalClose).encodeToByteArray().size.toLong()
            assertTrue(outgoing.enqueueAcpCloseBarrier(normalClose))
            assertEquals(chunkB.size.toLong() + chunkC.size.toLong() + barrierBytes, outgoing.acpDataQueuedBytesForTest())
            assertFalse(outgoing.sendAcpBinaryFrame("b-2", encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "LATE".encodeToByteArray())))

            val burst = List(9) { i -> EnvironmentControlFrame.DispatchCall(ExecutionCallId("burst-$i"), gen, operation = EnvironmentOperation.StatFile("/w/$i")) }
            burst.forEach { assertTrue(outgoing.enqueuePriorityControl(it)) }
            val drained = List(12) { checkNotNull(outgoing.nextItemOrNull()) }
            for (i in 0 until 8) assertEquals(OutboundWsItem.Control(burst[i]), drained[i])
            assertContentEquals(chunkB, assertIs<OutboundWsItem.AcpData>(drained[8]).frame.data)
            assertEquals(OutboundWsItem.Control(burst[8]), drained[9])
            assertContentEquals(chunkC, assertIs<OutboundWsItem.AcpData>(drained[10]).frame.data)
            assertEquals(normalClose, assertIs<OutboundWsItem.AcpCloseBarrier>(drained[11]).controlFrame)

            val failedChunk = encodeAcpBinaryFrame(gen, "b-3", AcpBinaryEncoding.Identity, "D".encodeToByteArray())
            val siblingChunk = encodeAcpBinaryFrame(gen, "b-4", AcpBinaryEncoding.Identity, "E".encodeToByteArray())
            val urgentClose = EnvironmentControlFrame.AcpBridgeClose(gen, "b-3")
            assertTrue(outgoing.sendAcpBinaryFrame("b-3", failedChunk))
            assertTrue(outgoing.sendAcpBinaryFrame("b-4", siblingChunk))
            assertTrue(outgoing.enqueueUrgentAcpClose(urgentClose))
            assertEquals(siblingChunk.size.toLong(), outgoing.acpDataQueuedBytesForTest())
            assertEquals(OutboundWsItem.Control(urgentClose), outgoing.nextItemOrNull())
            assertContentEquals(siblingChunk, assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull()).frame.data)
        }

        // closeAndCollectUnsentCallIds returns only still-queued DispatchCalls and zeroes quotas.
        val popped = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-pop"), gen, operation = EnvironmentOperation.StatFile("/a"))
        val unsent = EnvironmentControlFrame.DispatchCall(ExecutionCallId("c-unsent"), gen, operation = EnvironmentOperation.StatFile("/b"))
        assertTrue(outgoing.enqueuePriorityControl(popped))
        assertTrue(outgoing.enqueuePriorityControl(unsent))
        assertEquals(OutboundWsItem.Control(popped), outgoing.nextItemOrNull())
        assertEquals(setOf(unsent.callId), outgoing.closeAndCollectUnsentCallIds())
        assertEquals(0L, outgoing.acpDataQueuedBytesForTest())
        assertNull(outgoing.nextItemOrNull())
    }

    test("AgentSessionOutgoing merges monotonic AcpBridgeAck, bypasses saturated control lane, prevents starvation, and cleans up on close") {
        val gen = ConnectionGeneration(9L)
        val outgoing = AgentSessionOutgoing(gen, controlMaxBytes = 512L, acpDataMaxFrames = 8, acpDataMaxBytes = 4096L)

        assertTrue(outgoing.enqueueAcpAck("b-1", 5L))
        assertTrue(outgoing.enqueueAcpAck("b-2", 2L))
        assertTrue(outgoing.enqueueAcpAck("b-1", 3L))
        assertTrue(outgoing.enqueueAcpAck("b-1", 12L))
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-1", 12L)), outgoing.nextItemOrNull())
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-2", 2L)), outgoing.nextItemOrNull())

        val sat = EnvironmentControlFrame.DispatchCall(ExecutionCallId("sat-1"), gen, operation = EnvironmentOperation.ApplyPatch("/w", "x".repeat(600)))
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(sat))
        assertEquals(ControlEnqueueResult.NeedSpace, outgoing.tryEnqueueControl(sat.copy(callId = ExecutionCallId("sat-2"))))
        assertTrue(outgoing.enqueueAcpAck("b-sat", 7L))
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-sat", 7L)), outgoing.nextItemOrNull())
        assertEquals(OutboundWsItem.Control(sat), outgoing.nextItemOrNull())

        // Continuous acks cannot starve control or ACP data.
        repeat(10) { i -> outgoing.enqueuePriorityControl(EnvironmentControlFrame.DispatchCall(ExecutionCallId("f-$i"), gen, operation = EnvironmentOperation.StatFile("/$i"))) }
        repeat(3) { i -> outgoing.sendAcpBinaryFrame("b-data", encodeAcpBinaryFrame(gen, "b-data", AcpBinaryEncoding.Identity, "d$i".encodeToByteArray())) }
        outgoing.enqueueAcpAck("b-a", 1L)
        var acks = 0; var controls = 0; var data = 0; var nextW = 2L
        repeat(20) {
            when (val item = checkNotNull(outgoing.nextItemOrNull())) {
                is OutboundWsItem.Control -> if (item.frame is EnvironmentControlFrame.AcpBridgeAck) {
                    acks++; outgoing.enqueueAcpAck(item.frame.bridgeId, nextW++)
                } else controls++
                is OutboundWsItem.AcpData -> data++
                is OutboundWsItem.AcpCloseBarrier -> error("unexpected")
            }
        }
        assertTrue(acks > 0 && controls >= 8 && data >= 1)

        outgoing.enqueueAcpAck("b-barrier", 4L)
        outgoing.enqueueAcpAck("b-urgent", 5L)
        outgoing.enqueueAcpAck("b-keep", 6L)
        outgoing.enqueueAcpCloseBarrier(EnvironmentControlFrame.AcpBridgeClose(gen, "b-barrier"))
        assertFalse(outgoing.enqueueAcpAck("b-barrier", 8L))
        outgoing.enqueueUrgentAcpClose(EnvironmentControlFrame.AcpBridgeClose(gen, "b-urgent"))
        assertFalse(outgoing.enqueueAcpAck("b-urgent", 9L))
        val seen = mutableSetOf<String>()
        while (outgoing.pendingAcpAckCountForTest() > 0) {
            ((outgoing.nextItemOrNull() as? OutboundWsItem.Control)?.frame as? EnvironmentControlFrame.AcpBridgeAck)?.let { seen += it.bridgeId }
        }
        assertEquals(setOf("b-keep"), seen - setOf("b-a"))
        outgoing.enqueueAcpAck("b-close", 10L)
        outgoing.closeAndCollectUnsentCallIds()
        assertEquals(0, outgoing.pendingAcpAckCountForTest())
        assertFalse(outgoing.enqueueAcpAck("b-close", 11L))
    }

    test("EnvironmentAcpTransport enforces monotonic notifyAcked, HandoffFull fuse, and post-close cleanup") {
        val gen = ConnectionGeneration(11L)
        val outgoing = AgentSessionOutgoing(gen)
        val live = LiveAgentSession(EnvironmentId("env-acp"), "tok-1", gen, "/tmp/kodex", NoopFrameSession, outgoing, 0L)
        var released = false
        val transport = EnvironmentAcpTransport(maxChunks = 2, bridgeId = "b-fuse", live = live, release = { released = true })

        assertFailsWith<IllegalArgumentException> { transport.notifyAcked(0L) }
        transport.notifyAcked(2L); transport.notifyAcked(1L); transport.notifyAcked(5L)
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-fuse", 5L)), outgoing.nextItemOrNull())

        assertNull(transport.acceptChunk("c1".encodeToByteArray()))
        assertNull(transport.acceptChunk("c2".encodeToByteArray()))
        assertEquals(AcpBridgeCloseCause.HandoffFull, transport.acceptChunk("c3".encodeToByteArray()))

        transport.notifyAcked(6L)
        assertTrue(transport.end(AcpBridgeCloseCause.HandoffFull))
        assertTrue(released && !transport.isOpen)
        assertEquals(AcpBridgeCloseCause.HandoffFull, transport.closed.await())
        assertEquals(0, outgoing.pendingAcpAckCountForTest())
        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeClose(gen, "b-fuse")), outgoing.nextItemOrNull())
        transport.notifyAcked(7L)
        assertEquals(0, outgoing.pendingAcpAckCountForTest())
    }

    test("resolveCallResult and detachSession enforce single delivery, generation/handle/session fencing, and unsent vs unknown-outcome classification") {
        val hub = minimalChannel()
        val envId = EnvironmentId("env-fence")
        val gen1 = ConnectionGeneration(1L)
        val gen2 = ConnectionGeneration(2L)
        val live1 = LiveAgentSession(envId, "tok-1", gen1, "/tmp/k", NoopFrameSession, AgentSessionOutgoing(gen1), 0L)
        val live2 = LiveAgentSession(envId, "tok-2", gen2, "/tmp/k", NoopFrameSession, AgentSessionOutgoing(gen2), 0L)
        hub.liveSessions[envId] = live1

        val okId = ExecutionCallId("c-ok")
        val wrongGenId = ExecutionCallId("c-wrong-gen")
        val wrongOwnerId = ExecutionCallId("c-wrong-owner")
        val okHandle = PendingCallHandle(live1, okId, gen1)
        val wrongGenHandle = PendingCallHandle(live1, wrongGenId, ConnectionGeneration(99L))
        val wrongOwnerHandle = PendingCallHandle(live2, wrongOwnerId, gen1)
        live1.pendingCalls[okId] = okHandle
        live1.pendingCalls[wrongGenId] = wrongGenHandle
        live1.pendingCalls[wrongOwnerId] = wrongOwnerHandle

        val okOutcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.FileDeleted(existed = true))

        // Generation mismatch and handle mismatch drop without mutating handles.
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.GenerationMismatch, gen1),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(okId, gen2, okOutcome)),
        )
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.HandleMismatch, gen1),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(wrongGenId, gen1, okOutcome)),
        )
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.HandleMismatch, gen1),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(wrongOwnerId, gen1, okOutcome)),
        )
        assertTrue(okId in live1.pendingCalls)

        // Exact match accepts once; duplicate drops as NoPendingCall.
        val accepted = assertIs<CallResultResolution.Accepted>(
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(okId, gen1, okOutcome)),
        )
        assertEquals(okHandle, accepted.handle)
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.NoPendingCall, gen1),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(okId, gen1, okOutcome)),
        )

        // detachSession classifies queued DispatchCalls as FailedNotDispatched and already-sent ones as FailedDisconnectedUnknownOutcome.
        val sentId = ExecutionCallId("c-sent")
        val queuedId = ExecutionCallId("c-queued")
        val sentHandle = PendingCallHandle(live1, sentId, gen1)
        val queuedHandle = PendingCallHandle(live1, queuedId, gen1)
        live1.pendingCalls.clear()
        live1.pendingCalls[sentId] = sentHandle
        live1.pendingCalls[queuedId] = queuedHandle
        live1.outgoing.enqueuePriorityControl(EnvironmentControlFrame.DispatchCall(queuedId, gen1, operation = EnvironmentOperation.ProbeShells))

        hub.detachSession(live1, DisconnectReason.HeartbeatTimeout, "idle")
        assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(sentHandle.deferred.await())
        assertIs<RemoteCallState.FailedNotDispatched>(queuedHandle.deferred.await())

        // Detached session reports SessionInactive with activeGeneration=null, and activeGeneration=gen2 once superseded.
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.SessionInactive, activeGeneration = null),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(sentId, gen1, okOutcome)),
        )
        hub.liveSessions[envId] = live2
        assertEquals(
            CallResultResolution.Dropped(CallResultDropReason.SessionInactive, activeGeneration = gen2),
            resolveCallResult(hub, live1, EnvironmentControlFrame.CallResult(sentId, gen1, okOutcome)),
        )
    }
}
