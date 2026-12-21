@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.environment.host

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.oshai.kotlinlogging.Level
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBridgeCloseCause
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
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
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import io.github.stream29.kodex.tool.spawnterminal.EnvironmentTerminalRef
import io.github.stream29.kodex.utils.shellclient.ResolvedShellSpec
import io.github.stream29.kodex.utils.shellclient.ShellKind
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject

val environmentDispatchTest by testSuite {
    test("formatRemoteCallFailureForAgent explicitly distinguishes FAILED_NOT_DISPATCHED vs FAILED_DISCONNECTED_UNKNOWN_OUTCOME") {
        val envId = EnvironmentId("env-unit-1")

        for (reason in NotDispatchedReason.entries) {
            val state = RemoteCallState.FailedNotDispatched(reason = reason, message = "reason=$reason")
            val msg = formatRemoteCallFailureForAgent(envId, state)
            assertFalse(state.sideEffectsPossible)
            assertTrue(msg.contains("FAILED_NOT_DISPATCHED"), "Missing FAILED_NOT_DISPATCHED in: $msg")
            assertTrue(msg.contains("no side effects occurred"), "Missing no-side-effects assurance in: $msg")
            assertTrue(msg.contains(envId.value))
        }

        for (reason in DisconnectReason.entries) {
            val state = RemoteCallState.FailedDisconnectedUnknownOutcome(
                generation = ConnectionGeneration(3L),
                reason = reason,
                message = "dropped",
            )
            val msg = formatRemoteCallFailureForAgent(envId, state)
            assertTrue(state.sideEffectsPossible)
            assertTrue(msg.contains("FAILED_DISCONNECTED_UNKNOWN_OUTCOME"), "Missing code in: $msg")
            assertTrue(msg.contains("generation 3"), "Missing generation in: $msg")
            assertTrue(msg.contains("side effects MAY have occurred"), "Missing side-effect warning in: $msg")
            assertTrue(msg.contains(reason.name), "Missing reason in: $msg")
        }

        val toolErr = formatRemoteCallFailureForAgent(
            envId,
            RemoteCallState.FailedToolError(message = "patch conflict", code = "PATCH_FAILED"),
        )
        assertTrue(toolErr.contains("FAILED_TOOL_ERROR") && toolErr.contains("PATCH_FAILED"))

        val cancelled = formatRemoteCallFailureForAgent(
            envId,
            RemoteCallState.CancelledByBackend(reason = "user aborted"),
        )
        assertTrue(cancelled.contains("CANCELLED_BY_BACKEND") && cancelled.contains("user aborted"))
    }

    test("Environment hub limits reject invalid values") {
        assertFailsWith<IllegalArgumentException> {
            EnvironmentHubConfig(heartbeatIntervalMillis = 0L)
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentHubConfig(heartbeatIntervalMillis = 500L, deadTimeoutMillis = 500L)
        }
        assertFailsWith<IllegalArgumentException> {
            EnvironmentHubConfig(agentCliTokenTtlSeconds = -1L)
        }

    }

    test("pre-decode identifies mismatched protocolVersion on legacy AgentHello with removed capabilities") {
        assertEquals(
            "0.14.2",
            mismatchedAgentHelloProtocolVersion(
                """{"frame_type":"agent_hello","protocolVersion":"0.14.2","capabilities":{"maxFrameBytes":16777216,"maxConcurrentCalls":32}}""",
                expectedProtocolVersion = "0.15.0",
            ),
        )
        assertEquals(
            "5",
            mismatchedAgentHelloProtocolVersion(
                """{"frame_type":"agent_hello","protocolVersion":5,"capabilities":{}}""",
                expectedProtocolVersion = "0.15.0",
            ),
        )
        assertNull(
            mismatchedAgentHelloProtocolVersion(
                """{"frame_type":"agent_hello","protocolVersion":"0.15.0","capabilities":{}}""",
                expectedProtocolVersion = "0.15.0",
            ),
        )
        assertNull(
            mismatchedAgentHelloProtocolVersion(
                """{"frame_type":"heartbeat","protocolVersion":"0.14.2"}""",
                expectedProtocolVersion = "0.15.0",
            ),
        )
        assertNull(mismatchedAgentHelloProtocolVersion("not-json", expectedProtocolVersion = "0.15.0"))
    }

    test("AgentSessionOutgoing prioritizes coalesced heartbeats, enforces binary ACP backpressure/tail-barrier/sealing/anti-starvation, and reclaims quota on drain/urgent/close") {
        val gen = ConnectionGeneration(7L)
        val outgoing = AgentSessionOutgoing(
            generation = gen,
            controlMaxBytes = 1024L,
            acpDataMaxFrames = 2,
            acpDataMaxBytes = 1024L,
        )

        // 1. Coalesced heartbeat slot preempts both controlOutgoing and acpDataOutgoing without blocking.
        val dispatch1 = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("c-1"),
            generation = gen,
            operation = EnvironmentOperation.StatFile("/work"),
        )
        val acpWire1 = encodeAcpBinaryFrame(gen, "b-1", AcpBinaryEncoding.Identity, "aaa".encodeToByteArray())
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(dispatch1))
        assertTrue(outgoing.sendAcpBinaryFrame("b-1", acpWire1))
        assertEquals(acpWire1.size.toLong(), outgoing.acpDataQueuedBytesForTest())
        assertEquals(1, outgoing.acpDataQueuedFramesForTest())
        outgoing.requestHeartbeat(100L)
        outgoing.requestHeartbeat(250L)

        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.Heartbeat(gen, 250L)), outgoing.nextItemOrNull())
        assertEquals(OutboundWsItem.Control(dispatch1), outgoing.nextItemOrNull())
        val firstAcp = assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull())
        assertEquals("b-1", firstAcp.bridgeId)
        assertTrue(firstAcp.frame.fin)
        assertContentEquals(acpWire1, firstAcp.frame.data)
        assertEquals(0L, outgoing.acpDataQueuedBytesForTest())
        assertEquals(0, outgoing.acpDataQueuedFramesForTest())

        // 2. McpStdioConfigSync -> McpCallTool order + sync coalescing even under saturated control budget.
        val largeDispatch = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("c-large"),
            generation = gen,
            operation = EnvironmentOperation.ApplyPatch(workingDirectory = "/work", patch = "p".repeat(1200)),
        )
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(largeDispatch))
        assertTrue(outgoing.enqueueConfigSync(EnvironmentControlFrame.McpStdioConfigSync(gen, 2L, mapOf("s" to StdioMcpSpec("old")))))
        assertTrue(outgoing.enqueueConfigSync(EnvironmentControlFrame.McpStdioConfigSync(gen, 3L, mapOf("s" to StdioMcpSpec("new")))))
        assertEquals(OutboundWsItem.Control(largeDispatch), outgoing.nextItemOrNull())

        val mcpCall = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("c-mcp"),
            generation = gen,
            operation = EnvironmentOperation.McpCallTool("s", "echo", buildJsonObject {}),
        )
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(mcpCall))
        val syncFrame = assertIs<EnvironmentControlFrame.McpStdioConfigSync>(
            assertIs<OutboundWsItem.Control>(outgoing.nextItemOrNull()).frame,
        )
        assertEquals(3L, syncFrame.revision)
        assertEquals("new", syncFrame.servers.getValue("s").command)
        assertEquals(OutboundWsItem.Control(mcpCall), outgoing.nextItemOrNull())

        // 3. ACP bounded backpressure, normal AcpBridgeClose tail barrier (even when full), bridge sealing,
        //    anti-starvation, and urgent close preemption with quota reclamation.
        coroutineScope {
            val chunkA = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "A".encodeToByteArray())
            val chunkB = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "B".encodeToByteArray())
            val chunkC = encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "C".encodeToByteArray())
            assertTrue(outgoing.sendAcpBinaryFrame("b-2", chunkA))
            assertTrue(outgoing.sendAcpBinaryFrame("b-2", chunkB))

            val blockedChunk = async(start = CoroutineStart.UNDISPATCHED) { outgoing.sendAcpBinaryFrame("b-2", chunkC) }
            assertFalse(blockedChunk.isCompleted, "3rd ACP chunk must wait for acpDataOutgoing capacity")

            val poppedA = assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull())
            assertContentEquals(chunkA, poppedA.frame.data)
            assertTrue(blockedChunk.await())

            // Queue is currently full (2/2 frames); normal close barrier must STILL queue at acpData tail
            // and seal b-2 so no further chunk can be admitted after the barrier.
            val normalClose = EnvironmentControlFrame.AcpBridgeClose(gen, "b-2")
            val barrierUtf8Bytes = EnvironmentControlJson
                .encodeToString(EnvironmentControlFrame.serializer(), normalClose)
                .encodeToByteArray().size.toLong()
            assertTrue(outgoing.enqueueAcpCloseBarrier(normalClose))
            assertEquals(chunkB.size.toLong() + chunkC.size.toLong() + barrierUtf8Bytes, outgoing.acpDataQueuedBytesForTest())
            assertFalse(outgoing.sendAcpBinaryFrame("b-2", encodeAcpBinaryFrame(gen, "b-2", AcpBinaryEncoding.Identity, "LATE".encodeToByteArray())))

            // Queue 9 control frames while ACP frames are pending -> anti-starvation yields an ACP frame after 8 controls.
            val burstControl = List(9) { idx ->
                EnvironmentControlFrame.DispatchCall(
                    callId = ExecutionCallId("burst-$idx"),
                    generation = gen,
                    operation = EnvironmentOperation.StatFile("/work/$idx"),
                )
            }
            burstControl.forEach { assertTrue(outgoing.enqueuePriorityControl(it)) }

            val drained = List(12) { checkNotNull(outgoing.nextItemOrNull()) }
            for (i in 0 until 8) {
                assertEquals(OutboundWsItem.Control(burstControl[i]), drained[i])
            }
            assertContentEquals(chunkB, assertIs<OutboundWsItem.AcpData>(drained[8]).frame.data, "Anti-starvation must serve ACP after 8 consecutive control writes")
            assertEquals(OutboundWsItem.Control(burstControl[8]), drained[9])
            assertContentEquals(chunkC, assertIs<OutboundWsItem.AcpData>(drained[10]).frame.data)
            val barrierItem = assertIs<OutboundWsItem.AcpCloseBarrier>(drained[11])
            assertEquals(normalClose, barrierItem.controlFrame, "Normal AcpBridgeClose must not overtake earlier ACP chunks")
            assertEquals(0L, outgoing.acpDataQueuedBytesForTest())
            assertEquals(0, outgoing.acpDataQueuedFramesForTest())

            // Urgent close on controlOutgoing preempts queued ACP chunks and discards unsent data for the failed bridge,
            // while preserving queued chunks for healthy sibling bridges.
            val failedChunk = encodeAcpBinaryFrame(gen, "b-3", AcpBinaryEncoding.Identity, "D".encodeToByteArray())
            val siblingChunk = encodeAcpBinaryFrame(gen, "b-4", AcpBinaryEncoding.Identity, "E".encodeToByteArray())
            val urgentClose = EnvironmentControlFrame.AcpBridgeClose(gen, "b-3")
            assertTrue(outgoing.sendAcpBinaryFrame("b-3", failedChunk))
            assertTrue(outgoing.sendAcpBinaryFrame("b-4", siblingChunk))
            assertTrue(outgoing.enqueueUrgentAcpClose(urgentClose))
            assertEquals(siblingChunk.size.toLong(), outgoing.acpDataQueuedBytesForTest())
            assertEquals(OutboundWsItem.Control(urgentClose), outgoing.nextItemOrNull())
            assertContentEquals(siblingChunk, assertIs<OutboundWsItem.AcpData>(outgoing.nextItemOrNull()).frame.data)
            assertEquals(0L, outgoing.acpDataQueuedBytesForTest())
        }

        // 4. closeAndCollectUnsentCallIds returns only DispatchCalls still queued when closed and clears all quotas.
        val sentCall = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("c-popped"),
            generation = gen,
            operation = EnvironmentOperation.StatFile("/sent"),
        )
        val unsentCall = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("c-unsent"),
            generation = gen,
            operation = EnvironmentOperation.StatFile("/unsent"),
        )
        assertTrue(outgoing.enqueuePriorityControl(sentCall))
        assertTrue(outgoing.enqueuePriorityControl(unsentCall))
        assertEquals(OutboundWsItem.Control(sentCall), outgoing.nextItemOrNull())
        val unsent = outgoing.closeAndCollectUnsentCallIds()
        assertEquals(setOf(unsentCall.callId), unsent)
        assertEquals(0L, outgoing.acpDataQueuedBytesForTest())
        assertNull(outgoing.nextItemOrNull())
    }

    test("AgentSessionOutgoing merges monotonic AcpBridgeAck per bridge, bypasses saturated controlOutgoing, cleans up on close, and prevents starvation") {
        val gen = ConnectionGeneration(9L)
        val outgoing = AgentSessionOutgoing(
            generation = gen,
            controlMaxBytes = 512L,
            acpDataMaxFrames = 8,
            acpDataMaxBytes = 4096L,
        )

        // 1. Monotonic per-bridge merge preserves max watermark and FIFO bridge order.
        assertTrue(outgoing.enqueueAcpAck("b-1", 5L))
        assertTrue(outgoing.enqueueAcpAck("b-2", 2L))
        assertTrue(outgoing.enqueueAcpAck("b-1", 3L)) // lower watermark ignored
        assertTrue(outgoing.enqueueAcpAck("b-1", 12L)) // raises watermark in place
        assertEquals(2, outgoing.pendingAcpAckCountForTest())
        assertEquals(
            OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-1", 12L)),
            outgoing.nextItemOrNull(),
        )
        assertEquals(
            OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-2", 2L)),
            outgoing.nextItemOrNull(),
        )
        assertEquals(0, outgoing.pendingAcpAckCountForTest())

        // 2. Saturated controlOutgoing does NOT block AcpBridgeAck and ack does not wait behind full control queue.
        val largeControl = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("c-sat-1"),
            generation = gen,
            operation = EnvironmentOperation.ApplyPatch("/work", "x".repeat(600)),
        )
        val overflowControl = EnvironmentControlFrame.DispatchCall(
            callId = ExecutionCallId("c-sat-2"),
            generation = gen,
            operation = EnvironmentOperation.StatFile("/work"),
        )
        assertEquals(ControlEnqueueResult.Enqueued, outgoing.tryEnqueueControl(largeControl))
        assertEquals(ControlEnqueueResult.NeedSpace, outgoing.tryEnqueueControl(overflowControl))
        assertTrue(outgoing.enqueueAcpAck("b-sat", 7L))
        assertEquals(
            OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-sat", 7L)),
            outgoing.nextItemOrNull(),
        )
        assertEquals(OutboundWsItem.Control(largeControl), outgoing.nextItemOrNull())

        // 3. Heartbeat stays highest priority and continuous acks cannot starve control or acpData.
        val controls = List(10) { idx ->
            EnvironmentControlFrame.DispatchCall(
                callId = ExecutionCallId("fair-$idx"),
                generation = gen,
                operation = EnvironmentOperation.StatFile("/work/$idx"),
            )
        }
        controls.forEach { assertTrue(outgoing.enqueuePriorityControl(it)) }
        repeat(3) { idx ->
            val wire = encodeAcpBinaryFrame(gen, "b-data", AcpBinaryEncoding.Identity, "d$idx".encodeToByteArray())
            assertTrue(outgoing.sendAcpBinaryFrame("b-data", wire))
        }
        assertTrue(outgoing.enqueueAcpAck("b-a", 1L))
        assertTrue(outgoing.enqueueAcpAck("b-b", 1L))
        outgoing.requestHeartbeat(999L)

        assertEquals(OutboundWsItem.Control(EnvironmentControlFrame.Heartbeat(gen, 999L)), outgoing.nextItemOrNull())

        var ackCount = 0
        var controlCount = 0
        var acpDataCount = 0
        var nextWatermark = 2L
        repeat(20) {
            when (val item = checkNotNull(outgoing.nextItemOrNull())) {
                is OutboundWsItem.Control -> when (item.frame) {
                    is EnvironmentControlFrame.AcpBridgeAck -> {
                        ackCount++
                        // Continuously refill acks to try to starve control and acpData.
                        assertTrue(outgoing.enqueueAcpAck(item.frame.bridgeId, nextWatermark++))
                    }
                    else -> controlCount++
                }
                is OutboundWsItem.AcpData -> acpDataCount++
                is OutboundWsItem.AcpCloseBarrier -> error("Unexpected close barrier")
            }
        }
        assertTrue(ackCount > 0, "Expected acks to make progress")
        assertTrue(controlCount >= 8, "Expected control frames not to starve under continuous acks, got $controlCount")
        assertTrue(acpDataCount >= 1, "Expected acpData frames not to starve under continuous acks, got $acpDataCount")

        // Drain leftover controls and acpData, then verify barrier/urgent/close cleanup of pendingAcpAcks.
        assertTrue(outgoing.enqueueAcpAck("b-barrier", 4L))
        assertTrue(outgoing.enqueueAcpAck("b-urgent", 5L))
        assertTrue(outgoing.enqueueAcpAck("b-keep", 6L))
        assertTrue(outgoing.enqueueAcpCloseBarrier(EnvironmentControlFrame.AcpBridgeClose(gen, "b-barrier")))
        assertFalse(outgoing.enqueueAcpAck("b-barrier", 8L))
        assertTrue(outgoing.enqueueUrgentAcpClose(EnvironmentControlFrame.AcpBridgeClose(gen, "b-urgent")))
        assertFalse(outgoing.enqueueAcpAck("b-urgent", 9L))

        val seenAckBridges = mutableSetOf<String>()
        while (outgoing.pendingAcpAckCountForTest() > 0) {
            val item = checkNotNull(outgoing.nextItemOrNull())
            val ack = (item as? OutboundWsItem.Control)?.frame as? EnvironmentControlFrame.AcpBridgeAck
            if (ack != null) seenAckBridges += ack.bridgeId
        }
        assertFalse("b-barrier" in seenAckBridges)
        assertFalse("b-urgent" in seenAckBridges)
        assertTrue("b-keep" in seenAckBridges)

        assertTrue(outgoing.enqueueAcpAck("b-close", 10L))
        assertEquals(1, outgoing.pendingAcpAckCountForTest())
        outgoing.closeAndCollectUnsentCallIds()
        assertEquals(0, outgoing.pendingAcpAckCountForTest())
        assertFalse(outgoing.enqueueAcpAck("b-close", 11L))
    }

    test("EnvironmentAcpTransport forwards monotonic notifyAcked while open and keeps HandoffFull as over-window safety fuse") {
        val gen = ConnectionGeneration(11L)
        val outgoing = AgentSessionOutgoing(gen)
        val dummySession = object : EnvironmentFrameSession {
            override suspend fun receive(): EnvironmentFrame? = null
            override suspend fun send(frame: EnvironmentFrame) = Unit
            override suspend fun sendControl(frame: EnvironmentControlFrame) = Unit
            override suspend fun awaitClose(): EnvironmentClose? = null
            override suspend fun close(reason: EnvironmentClose) = Unit
        }
        val live = LiveAgentSession(
            environmentId = EnvironmentId("env-acp-unit"),
            tokenId = "tok-1",
            generation = gen,
            kodexHome = "/tmp/kodex",
            wsSession = dummySession,
            outgoing = outgoing,
            lastActivityEpochMillis = 0L,
        )
        var released = false
        val transport = EnvironmentAcpTransport(
            maxChunks = 2,
            bridgeId = "b-fuse",
            live = live,
            release = { released = true },
        )

        assertFailsWith<IllegalArgumentException> { transport.notifyAcked(0L) }
        transport.notifyAcked(2L)
        transport.notifyAcked(1L)
        transport.notifyAcked(5L)
        assertEquals(
            OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeAck(gen, "b-fuse", 5L)),
            outgoing.nextItemOrNull(),
        )

        // Two chunks fit the bounded channel; the 3rd triggers HandoffFull without suspending.
        assertNull(transport.acceptChunk("c1".encodeToByteArray()))
        assertNull(transport.acceptChunk("c2".encodeToByteArray()))
        assertEquals(AcpBridgeCloseCause.HandoffFull, transport.acceptChunk("c3".encodeToByteArray()))

        transport.notifyAcked(6L)
        assertEquals(1, outgoing.pendingAcpAckCountForTest())
        assertTrue(transport.end(AcpBridgeCloseCause.HandoffFull))
        assertTrue(released)
        assertFalse(transport.isOpen)
        assertEquals(AcpBridgeCloseCause.HandoffFull, transport.closed.await())
        assertEquals(0, outgoing.pendingAcpAckCountForTest())
        assertEquals(
            OutboundWsItem.Control(EnvironmentControlFrame.AcpBridgeClose(gen, "b-fuse")),
            outgoing.nextItemOrNull(),
        )

        // Post-close notifyAcked is silently ignored.
        transport.notifyAcked(7L)
        assertEquals(0, outgoing.pendingAcpAckCountForTest())
    }
}

private const val DispatchTestProtocolVersion = "0.16.1-test"

private data class CapturedCallLog(
    val level: Level,
    val message: String,
)

private class FakeEnvironmentFrameSession : EnvironmentFrameSession {
    private val incoming = Channel<EnvironmentFrame>(Channel.UNLIMITED)
    val outboundControls = Channel<EnvironmentControlFrame>(Channel.UNLIMITED)
    private val closedDeferred = CompletableDeferred<EnvironmentClose?>()

    @Volatile
    var holdAfterNextDispatch: CompletableDeferred<Unit>? = null

    fun sendFromDaemon(frame: EnvironmentControlFrame) {
        val wire = EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), frame).encodeToByteArray()
        check(incoming.trySend(EnvironmentFrame.Text(fin = true, data = wire)).isSuccess)
    }

    fun closeFromDaemon(close: EnvironmentClose = EnvironmentClose(1000, "test close")) {
        closedDeferred.complete(close)
        incoming.close()
    }

    suspend fun nextOutboundControl(): EnvironmentControlFrame = withTimeout(5_000L) {
        outboundControls.receive()
    }

    override suspend fun receive(): EnvironmentFrame? = incoming.receiveCatching().getOrNull()

    override suspend fun send(frame: EnvironmentFrame) = Unit

    override suspend fun sendControl(frame: EnvironmentControlFrame) {
        check(outboundControls.trySend(frame).isSuccess)
        if (frame is EnvironmentControlFrame.DispatchCall) {
            val gate = holdAfterNextDispatch
            if (gate != null) {
                holdAfterNextDispatch = null
                gate.await()
            }
        }
    }

    override suspend fun awaitClose(): EnvironmentClose? = closedDeferred.await()

    override suspend fun close(reason: EnvironmentClose) {
        closedDeferred.complete(reason)
        incoming.close()
    }
}

private class InMemoryDispatchTestStore : EnvironmentStore {
    private val lock = Any()
    private val records = linkedMapOf<EnvironmentId, PersistedEnvironmentRecord>()
    private val generations = linkedMapOf<EnvironmentId, Long>()
    override val ioDispatcher: CoroutineDispatcher = Dispatchers.Default

    override fun listEnvironments(): List<PersistedEnvironmentRecord> = synchronized(lock) { records.values.toList() }

    override fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean =
        synchronized(lock) { records[environmentId]?.revokedAt != null }

    override fun upsertEnvironment(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
    ): PersistedEnvironmentRecord = synchronized(lock) {
        val now = Clock.System.now()
        val existing = records[environmentId]
        val updated = PersistedEnvironmentRecord(
            environmentId = environmentId,
            displayName = displayName,
            osPlatform = osPlatform,
            hostname = hostname,
            revokedAt = existing?.revokedAt,
            lastHeartbeatAt = existing?.lastHeartbeatAt ?: now,
            createdAt = existing?.createdAt ?: now,
        )
        records[environmentId] = updated
        updated
    }

    override fun nextConnectionGeneration(environmentId: EnvironmentId): ConnectionGeneration? = synchronized(lock) {
        if (records[environmentId]?.revokedAt != null) return null
        val next = (generations[environmentId] ?: 0L) + 1L
        generations[environmentId] = next
        ConnectionGeneration(next)
    }

    override fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration): Boolean =
        synchronized(lock) { generations[environmentId] == generation.value }

    override fun updateEnvironmentHeartbeat(
        environmentId: EnvironmentId,
        heartbeatAt: Instant,
        generation: ConnectionGeneration,
    ): Boolean = synchronized(lock) {
        if (generations[environmentId] != generation.value) return false
        records[environmentId]?.let { records[environmentId] = it.copy(lastHeartbeatAt = heartbeatAt) }
        true
    }

    override fun getEnvironment(environmentId: EnvironmentId): PersistedEnvironmentRecord? =
        synchronized(lock) { records[environmentId] }

    override fun renameEnvironment(environmentId: EnvironmentId, displayName: String): PersistedEnvironmentRecord? =
        synchronized(lock) {
            records[environmentId]?.let { existing ->
                existing.copy(displayName = displayName).also { records[environmentId] = it }
            }
        }
}

private class InMemoryDispatchTestOwners : EnvironmentOwnerDirectory {
    private val lock = Any()
    private val owners = linkedMapOf<EnvironmentId, EnvironmentOwner>()
    override val changes: String = "changes"

    override fun takeover(id: EnvironmentId): String = "takeover:${id.value}"

    override suspend fun current(id: EnvironmentId): EnvironmentOwner? = synchronized(lock) { owners[id] }

    override suspend fun snapshot(ids: List<EnvironmentId>): Map<EnvironmentId, EnvironmentOwner> =
        synchronized(lock) { ids.mapNotNull { id -> owners[id]?.let { id to it } }.toMap() }

    override suspend fun signal(channel: String) = Unit

    override suspend fun claim(id: EnvironmentId, owner: EnvironmentOwner): Boolean = synchronized(lock) {
        val current = owners[id]
        if (current != null && current.generation >= owner.generation) return false
        owners[id] = owner
        true
    }

    override suspend fun renew(id: EnvironmentId, owner: EnvironmentOwner): Boolean =
        synchronized(lock) { owners[id] == owner }

    override suspend fun release(id: EnvironmentId, owner: EnvironmentOwner): Boolean = synchronized(lock) {
        if (owners[id] != owner) return false
        owners.remove(id)
        true
    }

    override suspend fun <T> withSubscription(
        channel: String,
        capacity: Int,
        block: suspend (ReceiveChannel<*>) -> T,
    ): T {
        val ch = Channel<Unit>(capacity)
        return try {
            block(ch)
        } finally {
            ch.close()
        }
    }
}

private class NoOpDispatchCommandStore : EnvironmentCommandStore {
    override fun route(id: EnvironmentId, owner: EnvironmentOwner, ttl: Long): CommandRoute = object : CommandRoute {
        override val stream: String = "cmd:${id.value}:${owner.generation.value}"
        override suspend fun enqueue(key: String, kind: String, payload: String): Boolean = false
        override suspend fun missing(keys: Array<String>): List<String> = emptyList()
        override suspend fun peek(): List<String>? = null
        override suspend fun reply(key: String): String? = null
        override suspend fun release(key: String) = Unit
        override suspend fun claim(key: String, entryId: String): String? = null
        override suspend fun admit(key: String): Boolean = false
        override suspend fun finish(key: String, reply: String) = Unit
    }
}

private class DispatchTestHarness(
    val envId: EnvironmentId,
    val channel: EnvironmentChannel,
    val logs: CopyOnWriteArrayList<CapturedCallLog>,
    private val logSignal: Channel<CapturedCallLog>,
    private val scope: CoroutineScope,
    private val backendId: BackendInstanceId,
) {
    private val activeSessions = mutableListOf<Pair<FakeEnvironmentFrameSession, Job>>()

    suspend fun connectSession(): Pair<FakeEnvironmentFrameSession, LiveAgentSession> {
        val frameSession = FakeEnvironmentFrameSession()
        val tokenContext = AuthenticatedTokenContext(
            tokenId = "tok-${envId.value}",
            role = TokenRole.EnvironmentAgent,
            boundEnvironmentId = envId,
        )
        frameSession.sendFromDaemon(
            EnvironmentControlFrame.AgentHello(
                protocolVersion = DispatchTestProtocolVersion,
                expectedBackendInstanceId = backendId,
                environmentId = envId,
                displayName = "Test Environment",
                osPlatform = OsPlatform.Linux,
                hostname = "test-host",
                kodexHome = "/tmp/kodex-home",
            ),
        )
        val sessionJob = scope.launch {
            channel.runAgentWebSocketSession(
                session = frameSession,
                tokenContext = tokenContext,
                expectedProtocolVersion = DispatchTestProtocolVersion,
            )
        }
        activeSessions += frameSession to sessionJob
        val welcome = assertIs<EnvironmentControlFrame.BackendWelcome>(frameSession.nextOutboundControl())
        val live = withTimeout(5_000L) {
            while (true) {
                val candidate = channel.liveSession(envId)
                if (candidate != null && !candidate.closed && candidate.generation == welcome.connectionGeneration) {
                    return@withTimeout candidate
                }
                kotlinx.coroutines.yield()
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }
        return frameSession to live
    }

    suspend fun awaitLog(predicate: (CapturedCallLog) -> Boolean): CapturedCallLog = withTimeout(5_000L) {
        logs.firstOrNull(predicate)?.let { return@withTimeout it }
        while (true) {
            val next = logSignal.receive()
            if (predicate(next)) return@withTimeout next
        }
        @Suppress("UNREACHABLE_CODE")
        error("unreachable")
    }

    suspend fun close() {
        channel.closeAll()
        for ((frameSession, job) in activeSessions) {
            frameSession.closeFromDaemon()
            job.cancelAndJoin()
        }
        scope.cancel()
    }
}

private suspend fun withDispatchHarness(
    envId: EnvironmentId = EnvironmentId("env-callresult-test"),
    block: suspend (DispatchTestHarness) -> Unit,
) {
    val backendId = BackendInstanceId("backend-dispatch-test")
    val logs = CopyOnWriteArrayList<CapturedCallLog>()
    val logSignal = Channel<CapturedCallLog>(Channel.UNLIMITED)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val store = InMemoryDispatchTestStore()
    val owners = InMemoryDispatchTestOwners()
    val channel = EnvironmentChannel(
        stateLock = Any(),
        onStdioConnected = { _, _, _ -> },
        onStdioDisconnected = { },
        onStdioState = { _, _ -> },
        admitStdio = { _, _, _ -> true },
        store = store,
        auth = object : EnvironmentAuthPort {
            override val backendInstanceId: BackendInstanceId = backendId
            override fun isTokenActive(tokenId: String): Boolean = true
            override suspend fun issueEnrollment(token: String, enrollment: StoredEnvironmentEnrollment, ttl: Duration) = Unit
            override suspend fun consumeEnrollment(token: String): StoredEnvironmentEnrollment? = null
            override suspend fun issueDeviceTokens(environmentId: EnvironmentId, displayName: String): Pair<String, String> =
                error("unused")
        },
        injector = object : EnvironmentEnvInjector {
            override suspend fun inject(
                environmentId: EnvironmentId,
                operation: EnvironmentOperation.SpawnTerminal,
                agentId: AgentId,
                invocationId: String?,
            ): InjectedEnvironment = InjectedEnvironment(
                credentialId = "cred-1",
                variables = mapOf("KODEX_BACKEND_TOKEN" to "kdx_cli_" + "x".repeat(43)),
            )

            override suspend fun revokeCredential(credentialId: String) = Unit
            override suspend fun revokeByEnvironment(environmentId: EnvironmentId, generation: ConnectionGeneration?) = Unit
        },
        onShellsDiscovered = OnShellsDiscovered { _, _, _ -> },
        onRevoked = OnEnvironmentRevoked { false to emptyList() },
        owners = owners,
        commands = NoOpDispatchCommandStore(),
        replicaId = "replica-1",
        config = EnvironmentHubConfig(heartbeatIntervalMillis = 60_000L, deadTimeoutMillis = 120_000L),
        clock = Clock.System,
        openAcp = { _, _ -> },
        diagnostics = object : EnvironmentDiagnostics {
            override fun forLog(failure: Throwable): Throwable = failure
            override fun describe(failure: Throwable): String = failure.message ?: failure::class.simpleName.orEmpty()
        },
        streams = object : BoundedByteStreamFactory {
            override suspend fun create(
                id: String,
                owner: String,
                direction: String,
                generation: Long,
                creatorWrites: Boolean,
                ttl: Duration,
                metadata: String,
            ): BoundedByteStream = error("unused")

            override suspend fun claim(id: String, owner: String, direction: String): BoundedByteStream.Claim =
                BoundedByteStream.Claim.Gone
        },
        rateLimiter = IpAttemptLimiter { true },
        newEnrollmentToken = { "enr-test" },
    )
    channel.callDiagnosticObserverForTest = { level, message ->
        val entry = CapturedCallLog(level, message)
        logs += entry
        logSignal.trySend(entry)
    }

    val harness = DispatchTestHarness(
        envId = envId,
        channel = channel,
        logs = logs,
        logSignal = logSignal,
        scope = scope,
        backendId = backendId,
    )
    try {
        block(harness)
    } finally {
        harness.close()
    }
}

val environmentCallResultTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("CallResult delivers once, drops duplicate as no_pending_call WARN, and keeps later calls healthy") {
        withDispatchHarness { harness ->
            val (frameSession, live) = harness.connectSession()
            val call1 = ExecutionCallId("call-once-1")
            val call2 = ExecutionCallId("call-once-2")

            coroutineScope {
                val firstDispatch = async {
                    harness.channel.dispatchCall(
                        environmentId = harness.envId,
                        operation = EnvironmentOperation.DeleteFile("/tmp/one"),
                        callId = call1,
                    )
                }
                val dispatched1 = assertIs<EnvironmentControlFrame.DispatchCall>(frameSession.nextOutboundControl())
                assertEquals(call1, dispatched1.callId)
                assertEquals(live.generation, dispatched1.generation)

                frameSession.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = call1,
                        generation = live.generation,
                        outcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.FileDeleted(existed = true)),
                    ),
                )
                val firstState = withTimeout(5_000L) { firstDispatch.await() }
                assertEquals(
                    RemoteCallState.Succeeded(EnvironmentOperationResult.FileDeleted(existed = true)),
                    firstState,
                )

                // Duplicate CallResult for already completed call1 must hit no_pending_call WARN without breaking call2.
                frameSession.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = call1,
                        generation = live.generation,
                        outcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.FileDeleted(existed = false)),
                    ),
                )

                val secondDispatch = async {
                    harness.channel.dispatchCall(
                        environmentId = harness.envId,
                        operation = EnvironmentOperation.ProbeShells,
                        callId = call2,
                    )
                }
                val dispatched2 = assertIs<EnvironmentControlFrame.DispatchCall>(frameSession.nextOutboundControl())
                assertEquals(call2, dispatched2.callId)
                frameSession.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = call2,
                        generation = live.generation,
                        outcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.ShellsProbed(emptyList(), null)),
                    ),
                )
                assertEquals(
                    RemoteCallState.Succeeded(EnvironmentOperationResult.ShellsProbed(emptyList(), null)),
                    withTimeout(5_000L) { secondDispatch.await() },
                )
            }

            val warnLogs = harness.logs.filter { it.level == Level.WARN && "callId=${call1.value}" in it.message }
            assertEquals(1, warnLogs.size, "Expected exactly one WARN for duplicate CallResult, got: $warnLogs")
            val dropWarn = warnLogs.single().message
            assertTrue("reason=no_pending_call" in dropWarn, dropWarn)
            assertTrue("outcomeType=Succeeded" in dropWarn, dropWarn)
            assertTrue("frameGen=${live.generation.value}" in dropWarn, dropWarn)
            assertTrue("activeGen=${live.generation.value}" in dropWarn, dropWarn)
            assertTrue("env='${harness.envId.value}'" in dropWarn, dropWarn)

            val debugLogsForCall1 = harness.logs.filter { it.level == Level.DEBUG && "callId=${call1.value}" in it.message }
            assertTrue(debugLogsForCall1.any { "Dispatched environment call" in it.message && "operationType=DeleteFile" in it.message })
            assertTrue(
                debugLogsForCall1.any {
                    "Accepted CallResult" in it.message &&
                        "removalReason=call_result" in it.message &&
                        "outcomeType=Succeeded" in it.message &&
                        "firstCompletion=true" in it.message
                },
            )
            assertTrue(debugLogsForCall1.any { "Consumed environment call result" in it.message && "state=Succeeded" in it.message })
        }
    }

    test("caller cancellation logs unsent/cancelSent and classifies late Succeeded, ToolError, and legacy Cancelled as no_pending_call WARN") {
        withDispatchHarness { harness ->
            val (frameSession, live) = harness.connectSession()
            val inflightCallId = ExecutionCallId("call-cancel-inflight")
            val unsentCallId = ExecutionCallId("call-cancel-unsent")
            val barrierCallId = ExecutionCallId("call-after-late-results")

            coroutineScope {
                // 1. In-flight caller cancellation -> unsent=false, cancelSent=true, emits CancelCall.
                val inflightJob = launch {
                    harness.channel.dispatchCall(
                        environmentId = harness.envId,
                        operation = EnvironmentOperation.DeleteFile("/tmp/inflight"),
                        callId = inflightCallId,
                    )
                }
                val dispatched = assertIs<EnvironmentControlFrame.DispatchCall>(frameSession.nextOutboundControl())
                assertEquals(inflightCallId, dispatched.callId)

                inflightJob.cancel(CancellationException("user cancelled"))
                withTimeout(5_000L) { inflightJob.join() }

                val cancelFrame = assertIs<EnvironmentControlFrame.CancelCall>(frameSession.nextOutboundControl())
                assertEquals(inflightCallId, cancelFrame.callId)
                assertEquals(live.generation, cancelFrame.generation)

                // Send late Succeeded, ToolError, and legacy Cancelled for the cancelled call.
                frameSession.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = inflightCallId,
                        generation = live.generation,
                        outcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.FileDeleted(existed = true)),
                    ),
                )
                frameSession.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = inflightCallId,
                        generation = live.generation,
                        outcome = EnvironmentCallOutcome.ToolError(message = "late tool failure", code = "LATE_ERR"),
                    ),
                )
                frameSession.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = inflightCallId,
                        generation = live.generation,
                        outcome = EnvironmentCallOutcome.Cancelled(reason = "legacy daemon cancel"),
                    ),
                )

                // 2. Unsent caller cancellation -> unsent=true, cancelSent=false, emits no CancelCall.
                val holdWriter = CompletableDeferred<Unit>()
                frameSession.holdAfterNextDispatch = holdWriter
                val blockerCallId = ExecutionCallId("call-hold-writer")
                val blockerJob = async {
                    harness.channel.dispatchCall(
                        environmentId = harness.envId,
                        operation = EnvironmentOperation.ProbeShells,
                        callId = blockerCallId,
                    )
                }
                assertEquals(blockerCallId, assertIs<EnvironmentControlFrame.DispatchCall>(frameSession.nextOutboundControl()).callId)

                val unsentJob = launch {
                    harness.channel.dispatchCall(
                        environmentId = harness.envId,
                        operation = EnvironmentOperation.ProbeShells,
                        callId = unsentCallId,
                    )
                }
                harness.awaitLog {
                    it.level == Level.DEBUG &&
                        "Dispatched environment call" in it.message &&
                        "callId=${unsentCallId.value}" in it.message
                }
                unsentJob.cancel(CancellationException("cancel before send"))
                withTimeout(5_000L) { unsentJob.join() }
                holdWriter.complete(Unit)

                frameSession.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = blockerCallId,
                        generation = live.generation,
                        outcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.ShellsProbed(emptyList(), null)),
                    ),
                )
                assertIs<RemoteCallState.Succeeded>(withTimeout(5_000L) { blockerJob.await() })

                // 3. New call on the same generation acts as synchronization barrier and verifies healthy session.
                val barrierJob = async {
                    harness.channel.dispatchCall(
                        environmentId = harness.envId,
                        operation = EnvironmentOperation.ProbeShells,
                        callId = barrierCallId,
                    )
                }
                val barrierDispatched = assertIs<EnvironmentControlFrame.DispatchCall>(frameSession.nextOutboundControl())
                assertEquals(barrierCallId, barrierDispatched.callId)
                frameSession.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = barrierCallId,
                        generation = live.generation,
                        outcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.ShellsProbed(emptyList(), null)),
                    ),
                )
                assertIs<RemoteCallState.Succeeded>(withTimeout(5_000L) { barrierJob.await() })
            }

            // Confirm no CancelCall was emitted for unsentCallId.
            assertNull(frameSession.outboundControls.tryReceive().getOrNull())

            val lateWarns = harness.logs.filter { it.level == Level.WARN && "callId=${inflightCallId.value}" in it.message }
            assertEquals(3, lateWarns.size, "Expected 3 no_pending_call WARN logs for late results, got: $lateWarns")
            assertTrue(lateWarns.all { "reason=no_pending_call" in it.message && "frameGen=${live.generation.value}" in it.message && "activeGen=${live.generation.value}" in it.message })
            assertEquals(
                listOf("Succeeded", "ToolError", "Cancelled"),
                listOf("Succeeded", "ToolError", "Cancelled").filter { type -> lateWarns.any { "outcomeType=$type" in it.message } },
            )

            assertTrue(
                harness.logs.any {
                    it.level == Level.DEBUG &&
                        "callId=${inflightCallId.value}" in it.message &&
                        "reason=caller_cancelled" in it.message &&
                        "unsent=false" in it.message &&
                        "cancelSent=true" in it.message
                },
            )
            assertTrue(
                harness.logs.any {
                    it.level == Level.DEBUG &&
                        "callId=${inflightCallId.value}" in it.message &&
                        "Consumed environment call cancellation" in it.message &&
                        "callerCancelled=true" in it.message &&
                        "dispatched=true" in it.message
                },
            )
            assertTrue(
                harness.logs.any {
                    it.level == Level.DEBUG &&
                        "callId=${unsentCallId.value}" in it.message &&
                        "reason=caller_cancelled" in it.message &&
                        "unsent=true" in it.message &&
                        "cancelSent=false" in it.message
                },
            )
        }
    }

    test("session_inactive, generation_mismatch, and handle_mismatch drop reasons isolate active sessions and pending calls") {
        withDispatchHarness { harness ->
            val (session1Frames, live1) = harness.connectSession()
            val gen1CallId = ExecutionCallId("call-gen1-active")
            val wrongGenHandleId = ExecutionCallId("call-handle-wrong-gen")
            val wrongOwnerHandleId = ExecutionCallId("call-handle-wrong-owner")
            val otherSession = LiveAgentSession(
                environmentId = harness.envId,
                tokenId = "tok-other",
                generation = live1.generation,
                kodexHome = "/tmp/other",
                wsSession = FakeEnvironmentFrameSession(),
                lastActivityEpochMillis = 0L,
            )
            val wrongGenHandle = PendingCallHandle(
                ownerSession = live1,
                callId = wrongGenHandleId,
                generation = ConnectionGeneration(99L),
            )
            val wrongOwnerHandle = PendingCallHandle(
                ownerSession = otherSession,
                callId = wrongOwnerHandleId,
                generation = live1.generation,
            )
            synchronized(harness.channel.stateLock) {
                live1.pendingCalls[wrongGenHandleId] = wrongGenHandle
                live1.pendingCalls[wrongOwnerHandleId] = wrongOwnerHandle
            }

            coroutineScope {
                val activeCall = async {
                    harness.channel.dispatchCall(
                        environmentId = harness.envId,
                        operation = EnvironmentOperation.ProbeShells,
                        callId = gen1CallId,
                    )
                }
                assertEquals(gen1CallId, assertIs<EnvironmentControlFrame.DispatchCall>(session1Frames.nextOutboundControl()).callId)

                // 1. generation_mismatch: frameGen=2 against activeGen=1 must drop without touching pending gen1CallId.
                session1Frames.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = gen1CallId,
                        generation = ConnectionGeneration(2L),
                        outcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.ShellsProbed(emptyList(), null)),
                    ),
                )

                // 2. handle_mismatch: mismatched handle generation and mismatched ownerSession must drop without completing handles.
                session1Frames.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = wrongGenHandleId,
                        generation = live1.generation,
                        outcome = EnvironmentCallOutcome.ToolError(message = "bad handle gen", code = "E_GEN"),
                    ),
                )
                session1Frames.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = wrongOwnerHandleId,
                        generation = live1.generation,
                        outcome = EnvironmentCallOutcome.Cancelled(reason = "bad handle owner"),
                    ),
                )

                // Valid gen 1 result still completes gen1CallId cleanly.
                session1Frames.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = gen1CallId,
                        generation = live1.generation,
                        outcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.ShellsProbed(emptyList(), "bash")),
                    ),
                )
                assertEquals(
                    RemoteCallState.Succeeded(EnvironmentOperationResult.ShellsProbed(emptyList(), "bash")),
                    withTimeout(5_000L) { activeCall.await() },
                )
            }

            assertFalse(wrongGenHandle.deferred.isCompleted)
            assertFalse(wrongOwnerHandle.deferred.isCompleted)

            val genMismatchWarn = harness.logs.single {
                it.level == Level.WARN && "callId=${gen1CallId.value}" in it.message
            }.message
            assertTrue("reason=generation_mismatch" in genMismatchWarn, genMismatchWarn)
            assertTrue("outcomeType=Succeeded" in genMismatchWarn, genMismatchWarn)
            assertTrue("frameGen=2" in genMismatchWarn, genMismatchWarn)
            assertTrue("activeGen=1" in genMismatchWarn, genMismatchWarn)

            val wrongGenWarn = harness.logs.single {
                it.level == Level.WARN && "callId=${wrongGenHandleId.value}" in it.message
            }.message
            assertTrue("reason=handle_mismatch" in wrongGenWarn, wrongGenWarn)
            assertTrue("outcomeType=ToolError" in wrongGenWarn, wrongGenWarn)

            val wrongOwnerWarn = harness.logs.single {
                it.level == Level.WARN && "callId=${wrongOwnerHandleId.value}" in it.message
            }.message
            assertTrue("reason=handle_mismatch" in wrongOwnerWarn, wrongOwnerWarn)
            assertTrue("outcomeType=Cancelled" in wrongOwnerWarn, wrongOwnerWarn)

            // 3. session_inactive (detached, no live session -> activeGen=none).
            harness.channel.detachSession(live1, DisconnectReason.SocketClosed, "closed for test")
            val detachedDrop = handleIncomingCallResult(
                hub = harness.channel,
                receivingSession = live1,
                controlFrame = EnvironmentControlFrame.CallResult(
                    callId = ExecutionCallId("call-after-detach"),
                    generation = live1.generation,
                    outcome = EnvironmentCallOutcome.Cancelled("late after detach"),
                ),
            )
            assertEquals(
                CallResultResolution.Dropped(CallResultDropReason.SessionInactive, activeGeneration = null),
                detachedDrop,
            )
            val detachedWarn = harness.logs.single {
                it.level == Level.WARN && "callId=call-after-detach" in it.message
            }.message
            assertTrue("reason=session_inactive" in detachedWarn, detachedWarn)
            assertTrue("outcomeType=Cancelled" in detachedWarn, detachedWarn)
            assertTrue("frameGen=1" in detachedWarn, detachedWarn)
            assertTrue("activeGen=none" in detachedWarn, detachedWarn)

            // 4. session_inactive (superseded by gen 2 -> activeGen=2) does not affect active gen 2 call.
            val (session2Frames, live2) = harness.connectSession()
            assertEquals(ConnectionGeneration(2L), live2.generation)
            val gen2CallId = ExecutionCallId("call-gen2-isolated")
            coroutineScope {
                val gen2Call = async {
                    harness.channel.dispatchCall(
                        environmentId = harness.envId,
                        operation = EnvironmentOperation.ProbeShells,
                        callId = gen2CallId,
                    )
                }
                assertEquals(gen2CallId, assertIs<EnvironmentControlFrame.DispatchCall>(session2Frames.nextOutboundControl()).callId)

                val supersededDrop = handleIncomingCallResult(
                    hub = harness.channel,
                    receivingSession = live1,
                    controlFrame = EnvironmentControlFrame.CallResult(
                        callId = gen2CallId,
                        generation = live1.generation,
                        outcome = EnvironmentCallOutcome.ToolError("stale gen 1 result"),
                    ),
                )
                assertEquals(
                    CallResultResolution.Dropped(CallResultDropReason.SessionInactive, activeGeneration = live2.generation),
                    supersededDrop,
                )

                session2Frames.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = gen2CallId,
                        generation = live2.generation,
                        outcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.ShellsProbed(emptyList(), "zsh")),
                    ),
                )
                assertEquals(
                    RemoteCallState.Succeeded(EnvironmentOperationResult.ShellsProbed(emptyList(), "zsh")),
                    withTimeout(5_000L) { gen2Call.await() },
                )
            }

            val supersededWarn = harness.logs.single {
                it.level == Level.WARN && "callId=${gen2CallId.value}" in it.message
            }.message
            assertTrue("reason=session_inactive" in supersededWarn, supersededWarn)
            assertTrue("outcomeType=ToolError" in supersededWarn, supersededWarn)
            assertTrue("frameGen=1" in supersededWarn, supersededWarn)
            assertTrue("activeGen=2" in supersededWarn, supersededWarn)
        }
    }

    test("lifecycle and drop logs sanitize identifiers without leaking commands or credentials, and detach preserves unknown-outcome no-replay semantics") {
        val rawApiKey = "sk-proj-secret12345678901234567890"
        val rawDaemonToken = "kdx_" + "a".repeat(43)
        val rawCommand = "echo SECRET_COMMAND_PAYLOAD --password=raw_password_val"
        val rawCmdEnv = "RAW_KODEX_CMD_SECRET"
        val rawStdout = "RAW_STDOUT_SECRET_OUTPUT"
        val dirtyCallId = ExecutionCallId("call-1\nBearer $rawApiKey\t$rawDaemonToken")
        val expectedSafeCallId = dirtyCallId.safeDiagnosticId()

        withDispatchHarness { harness ->
            val (session1Frames, live1) = harness.connectSession()

            // 1. Verify sanitized correlation logs and no leakage of command, env, stdout, or credentials.
            coroutineScope {
                val spawnDispatch = async {
                    harness.channel.dispatchCall(
                        environmentId = harness.envId,
                        operation = EnvironmentOperation.SpawnTerminal(
                            terminalId = EnvironmentTerminalRef.forCli(1),
                            command = rawCommand,
                            workingDirectory = "/work/secret-dir",
                            shellSpec = ResolvedShellSpec("sh", ShellKind.Sh, "/bin/sh"),
                            env = mapOf("KODEX_CMD" to rawCmdEnv),
                        ),
                        agentId = AgentId(1),
                        callId = dirtyCallId,
                    )
                }
                val dispatched = assertIs<EnvironmentControlFrame.DispatchCall>(session1Frames.nextOutboundControl())
                assertEquals(dirtyCallId, dispatched.callId)

                session1Frames.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = dirtyCallId,
                        generation = live1.generation,
                        outcome = EnvironmentCallOutcome.Succeeded(
                            EnvironmentOperationResult.OneShotCommandOutput(
                                exitCode = 0,
                                output = rawStdout,
                                timedOut = false,
                                outputTruncated = false,
                            ),
                        ),
                    ),
                )
                assertIs<RemoteCallState.Succeeded>(withTimeout(5_000L) { spawnDispatch.await() })

                // Also emit a duplicate WARN for the same dirty callId.
                session1Frames.sendFromDaemon(
                    EnvironmentControlFrame.CallResult(
                        callId = dirtyCallId,
                        generation = live1.generation,
                        outcome = EnvironmentCallOutcome.Succeeded(EnvironmentOperationResult.SpawnTerminalStarted),
                    ),
                )
                harness.awaitLog { it.level == Level.WARN && "callId=$expectedSafeCallId" in it.message }
            }

            assertFalse("\n" in expectedSafeCallId)
            assertFalse("\t" in expectedSafeCallId)
            assertTrue("\\u000a" in expectedSafeCallId, expectedSafeCallId)
            assertTrue("[redacted]" in expectedSafeCallId, expectedSafeCallId)

            val allLogs = harness.logs.map { it.message }
            assertTrue(allLogs.isNotEmpty())
            for (line in allLogs) {
                assertFalse('\n' in line, "Log line must be single-line: $line")
                assertFalse('\r' in line, "Log line must be single-line: $line")
                assertFalse('\t' in line, "Log line must escape control chars: $line")
                assertFalse(rawApiKey in line, "Raw API key leaked: $line")
                assertFalse(rawDaemonToken in line, "Raw daemon token leaked: $line")
                assertFalse(rawCommand in line, "Raw command leaked: $line")
                assertFalse(rawCmdEnv in line, "Raw command env leaked: $line")
                assertFalse(rawStdout in line, "Raw stdout leaked: $line")
            }
            assertTrue(allLogs.any { "Dispatched environment call" in it && "callId=$expectedSafeCallId" in it && "operationType=SpawnTerminal" in it })
            assertTrue(allLogs.any { "Accepted CallResult" in it && "callId=$expectedSafeCallId" in it && "firstCompletion=true" in it })
            assertTrue(allLogs.any { "Consumed environment call result" in it && "callId=$expectedSafeCallId" in it && "state=Succeeded" in it })
            assertTrue(allLogs.any { "Dropping CallResult" in it && "reason=no_pending_call" in it && "callId=$expectedSafeCallId" in it })

            // 2. Disconnect classifies in-flight call as unknown_outcome (no replay) vs queued call as unsent.
            val sentCallId = ExecutionCallId("call-detach-sent")
            val unsentCallId = ExecutionCallId("call-detach-unsent")
            val holdWriter = CompletableDeferred<Unit>()
            session1Frames.holdAfterNextDispatch = holdWriter
            try {
                coroutineScope {
                    val sentCall = async {
                        harness.channel.dispatchCall(
                            environmentId = harness.envId,
                            operation = EnvironmentOperation.DeleteFile("/tmp/side-effect"),
                            callId = sentCallId,
                        )
                    }
                    assertEquals(sentCallId, assertIs<EnvironmentControlFrame.DispatchCall>(session1Frames.nextOutboundControl()).callId)

                    val unsentCall = async {
                        harness.channel.dispatchCall(
                            environmentId = harness.envId,
                            operation = EnvironmentOperation.DeleteFile("/tmp/not-sent"),
                            callId = unsentCallId,
                        )
                    }
                    harness.awaitLog {
                        it.level == Level.DEBUG &&
                            "Dispatched environment call" in it.message &&
                            "callId=${unsentCallId.value}" in it.message
                    }

                    harness.channel.detachSession(live1, DisconnectReason.HeartbeatTimeout, "idle for test")
                    holdWriter.complete(Unit)

                    val sentOutcome = assertIs<RemoteCallState.FailedDisconnectedUnknownOutcome>(withTimeout(5_000L) { sentCall.await() })
                    assertTrue(sentOutcome.sideEffectsPossible)
                    assertEquals(live1.generation, sentOutcome.generation)
                    assertEquals(DisconnectReason.HeartbeatTimeout, sentOutcome.reason)

                    val unsentOutcome = assertIs<RemoteCallState.FailedNotDispatched>(withTimeout(5_000L) { unsentCall.await() })
                    assertFalse(unsentOutcome.sideEffectsPossible)
                    assertEquals(NotDispatchedReason.EnvironmentOffline, unsentOutcome.reason)
                }
            } finally {
                holdWriter.complete(Unit)
            }

            assertTrue(
                harness.logs.any {
                    it.level == Level.DEBUG &&
                        "callId=${sentCallId.value}" in it.message &&
                        "reason=session_detached" in it.message &&
                        "disconnectReason=HeartbeatTimeout" in it.message &&
                        "classification=unknown_outcome" in it.message &&
                        "firstCompletion=true" in it.message
                },
            )
            assertTrue(
                harness.logs.any {
                    it.level == Level.DEBUG &&
                        "callId=${unsentCallId.value}" in it.message &&
                        "reason=session_detached" in it.message &&
                        "disconnectReason=HeartbeatTimeout" in it.message &&
                        "classification=unsent" in it.message &&
                        "firstCompletion=true" in it.message
                },
            )

            // Reconnecting gen 2 must NOT automatically replay previously detached calls.
            val (session2Frames, live2) = harness.connectSession()
            assertEquals(ConnectionGeneration(2L), live2.generation)
            assertNull(session2Frames.outboundControls.tryReceive().getOrNull())
        }
    }
}
