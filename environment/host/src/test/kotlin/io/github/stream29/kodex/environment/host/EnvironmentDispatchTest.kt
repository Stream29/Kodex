package io.github.stream29.kodex.environment.host

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBridgeCloseCause
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.DisconnectReason
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.ExecutionCallId
import io.github.stream29.kodex.env.protocol.NotDispatchedReason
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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
