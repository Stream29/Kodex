package io.github.stream29.kodex.clientagent

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.AcpStreamCreditWindowChunks
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.ProcessSession
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.readByteArray

private class FakeRawSource(
    private val chunks: Channel<ByteArray> = Channel(512),
    private val hangOnEof: Boolean = false,
) : CoroutineRawSource {
    private var pending: ByteArray? = null
    private var pendingOffset: Int = 0
    val closed = CompletableDeferred<Unit>()

    fun enqueue(bytes: ByteArray) {
        check(chunks.trySend(bytes).isSuccess) { "FakeRawSource channel saturated" }
    }

    fun finishEof() {
        chunks.close()
    }

    override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
        require(byteCount >= 0L)
        if (byteCount == 0L) return 0L
        var current = pending
        if (current == null || pendingOffset >= current.size) {
            val next = chunks.receiveCatching()
            if (next.isClosed) {
                if (hangOnEof) awaitCancellation()
                return -1L
            }
            current = next.getOrThrow()
            pending = current
            pendingOffset = 0
        }
        val toRead = minOf(byteCount.toInt(), current.size - pendingOffset)
        sink.write(current, pendingOffset, pendingOffset + toRead)
        pendingOffset += toRead
        if (pendingOffset >= current.size) {
            pending = null
            pendingOffset = 0
        }
        return toRead.toLong()
    }

    override suspend fun close() {
        chunks.close()
        closed.complete(Unit)
    }
}

private class FakeRawSink : CoroutineRawSink {
    private val lock = Mutex()
    private val writes = mutableListOf<ByteArray>()
    val closed = CompletableDeferred<Unit>()

    override suspend fun write(source: Buffer, byteCount: Long) {
        val bytes = source.readByteArray(byteCount.toInt())
        lock.withLock { writes += bytes }
    }

    override suspend fun flush() = Unit

    override suspend fun close() {
        closed.complete(Unit)
    }
}

private class FakeProcessSession(
    val stdoutSource: FakeRawSource = FakeRawSource(),
    val stderrSource: FakeRawSource = FakeRawSource().apply { finishEof() },
    val stdinSink: FakeRawSink = FakeRawSink(),
) : ProcessSession {
    override val stdin: CoroutineRawSink = stdinSink
    override val stdout: CoroutineRawSource = stdoutSource
    override val stderr: CoroutineRawSource = stderrSource
    override val exitCode: CompletableDeferred<Int> = CompletableDeferred()
    val closed = CompletableDeferred<Unit>()

    override fun close() {
        closed.complete(Unit)
    }

    override suspend fun closeAndJoin() {
        stdoutSource.close()
        stderrSource.close()
        stdinSink.close()
        closed.complete(Unit)
    }
}

private class FakeProcessClient(
    private val sessionsByCommand: (ProcessCommand) -> FakeProcessSession,
) : ProcessClient {
    private val job = SupervisorJob()
    override val coroutineContext: CoroutineContext = Dispatchers.Default + job

    override suspend fun start(command: ProcessCommand): ProcessSession = sessionsByCommand(command)

    override fun close() {
        job.cancel()
    }
}

private class EmittedChunk(
    val generation: ConnectionGeneration,
    val bridgeId: String,
    val payload: ByteArray,
)

val clientAgentAcpHostCreditTest by testSuite(
    testConfig = TestConfig.testScope(isEnabled = false),
) {
    test("StdoutCreditWindow enforces 64-chunk boundary, monotonic acks, and immediate unblock on close") {
        val window = StdoutCreditWindow()
        repeat(AcpStreamCreditWindowChunks) {
            assertTrue(window.awaitAndConsumePermit())
        }
        assertEquals(Triple(64L, 0L, false), window.snapshotForTest())

        coroutineScope {
            val blocked65 = async(start = CoroutineStart.UNDISPATCHED) { window.awaitAndConsumePermit() }
            assertFalse(blocked65.isCompleted, "65th chunk must suspend until credit arrives")

            // Invalid/non-positive acks do not advance window.
            window.recordAck(0L)
            window.recordAck(-5L)
            delay(30.milliseconds)
            assertFalse(blocked65.isCompleted)

            // Ack 2 chunks -> permits 65 and 66 pass, 67 blocks.
            window.recordAck(2L)
            assertTrue(withTimeout(2.seconds) { blocked65.await() })
            assertTrue(window.awaitAndConsumePermit())

            // Duplicate and out-of-order lower acks are ignored monotonically.
            window.recordAck(2L)
            window.recordAck(1L)
            val blocked67 = async(start = CoroutineStart.UNDISPATCHED) { window.awaitAndConsumePermit() }
            delay(30.milliseconds)
            assertFalse(blocked67.isCompleted, "Duplicate/lower acks must not grant extra permits")

            // close() immediately unblocks pending awaitAndConsumePermit() returning false.
            window.close()
            assertFalse(withTimeout(2.seconds) { blocked67.await() })
            assertFalse(window.awaitAndConsumePermit())
            assertEquals(Triple(66L, 2L, true), window.snapshotForTest())
        }
    }

    test("unthrottled 256-chunk mixed-size burst stays within 64-chunk credit window and delivers in order without loss or duplication") {
        val gen = ConnectionGeneration(1L)
        val session = FakeProcessSession()
        val expectedChunks = List(256) { index ->
            val size = when (index % 3) {
                0 -> 1
                1 -> 16 * 1024
                else -> 64 * 1024
            }
            ByteArray(size) { pos -> ((index * 31 + pos) and 0xFF).toByte() }
        }
        expectedChunks.forEach { session.stdoutSource.enqueue(it) }
        session.stdoutSource.finishEof()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val processClient = FakeProcessClient { session }
        val host = ClientAgentAcpHost(scope, processClient = processClient)
        val stateEvents = Channel<EnvironmentControlFrame.AcpBridgeStatePush>(32)
        val receivedChunks = Channel<EmittedChunk>(512)
        try {
            host.attachSession(
                generation = gen,
                sendControl = { frame ->
                    if (frame is EnvironmentControlFrame.AcpBridgeStatePush) {
                        stateEvents.send(frame)
                    }
                },
                sendAcpChunk = { g, id, bytes ->
                    receivedChunks.send(EmittedChunk(g, id, bytes.copyOf()))
                },
            )

            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen, "b-burst", "fake-acp"))
            val ready = withTimeout(5.seconds) { stateEvents.receive() }
            assertEquals(AcpBridgeState.Ready, ready.state)

            // Receive exactly 64 chunks before any ack.
            val delivered = mutableListOf<ByteArray>()
            withTimeout(5.seconds) {
                repeat(AcpStreamCreditWindowChunks) {
                    val emitted = receivedChunks.receive()
                    assertEquals(gen, emitted.generation)
                    assertEquals("b-burst", emitted.bridgeId)
                    delivered += emitted.payload
                }
            }
            // 65th chunk must NOT arrive before credit is returned.
            assertNull(withTimeoutOrNull(120.milliseconds) { receivedChunks.receive() })

            // Feed progressive, coalesced, duplicate, and out-of-order acks while completing process exit mid-burst.
            var acked = 0L
            session.exitCode.complete(0)
            while (delivered.size < expectedChunks.size) {
                val step = minOf(19, delivered.size - acked.toInt())
                acked += step.toLong()
                // Out-of-order lower ack and duplicate ack must be harmless.
                if (acked > 2L) host.handleAck(EnvironmentControlFrame.AcpBridgeAck(gen, "b-burst", acked - 1L))
                host.handleAck(EnvironmentControlFrame.AcpBridgeAck(gen, "b-burst", acked))
                host.handleAck(EnvironmentControlFrame.AcpBridgeAck(gen, "b-burst", acked))

                val target = minOf(expectedChunks.size, acked.toInt() + AcpStreamCreditWindowChunks)
                withTimeout(5.seconds) {
                    while (delivered.size < target) {
                        delivered += receivedChunks.receive().payload
                        assertTrue(
                            delivered.size - acked <= AcpStreamCreditWindowChunks,
                            "In-flight chunks exceeded window: sent=${delivered.size}, acked=$acked",
                        )
                    }
                }
            }

            // No extra chunks after 256.
            assertNull(withTimeoutOrNull(80.milliseconds) { receivedChunks.receive() })
            val exited = withTimeout(5.seconds) { stateEvents.receive() }
            val exitState = assertIs<AcpBridgeState.Exited>(exited.state)
            assertEquals(0, exitState.exitCode)

            assertEquals(expectedChunks.size, delivered.size)
            for (i in expectedChunks.indices) {
                assertContentEquals(expectedChunks[i], delivered[i], "Mismatch at chunk $i")
            }
        } finally {
            host.shutdownAndJoin()
            scope.cancel()
        }
    }

    test("ProcessExited(0) waits beyond 1s when paused for credit without truncating and tolerates late c2d chunks") {
        val gen = ConnectionGeneration(2L)
        val session = FakeProcessSession()
        val totalChunks = AcpStreamCreditWindowChunks + 6
        val expected = List(totalChunks) { idx -> "chunk-$idx\n".encodeToByteArray() }
        expected.forEach { session.stdoutSource.enqueue(it) }
        session.stdoutSource.finishEof()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val host = ClientAgentAcpHost(scope, processClient = FakeProcessClient { session })
        val stateEvents = Channel<EnvironmentControlFrame.AcpBridgeStatePush>(32)
        val receivedChunks = Channel<ByteArray>(128)
        try {
            host.attachSession(
                generation = gen,
                sendControl = { frame ->
                    if (frame is EnvironmentControlFrame.AcpBridgeStatePush) stateEvents.send(frame)
                },
                sendAcpChunk = { _, _, bytes -> receivedChunks.send(bytes.copyOf()) },
            )
            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen, "b-credit-exit", "fake-acp"))
            assertEquals(AcpBridgeState.Ready, withTimeout(5.seconds) { stateEvents.receive() }.state)

            val delivered = mutableListOf<ByteArray>()
            withTimeout(5.seconds) {
                repeat(AcpStreamCreditWindowChunks) { delivered += receivedChunks.receive() }
            }

            // Child process exits with code 0 while 6 chunks are still blocked waiting for d2c credit.
            session.exitCode.complete(0)
            // Late c2d chunk arriving after process exit must not trigger a false stdin overflow failure.
            delay(50.milliseconds)
            host.handleChunk(gen, "b-credit-exit", "late-c2d".encodeToByteArray())

            // Wait > 1s (default inherited-pipe timeout is 1s): must NOT truncate or emit Exited yet.
            assertNull(withTimeoutOrNull(1_250.milliseconds) { stateEvents.receive() })

            // Now grant credit: remaining 6 chunks must flush and Exited(0) must follow.
            host.handleAck(EnvironmentControlFrame.AcpBridgeAck(gen, "b-credit-exit", AcpStreamCreditWindowChunks.toLong()))
            withTimeout(5.seconds) {
                repeat(6) { delivered += receivedChunks.receive() }
            }
            val exited = assertIs<AcpBridgeState.Exited>(withTimeout(5.seconds) { stateEvents.receive() }.state)
            assertEquals(0, exited.exitCode)
            assertEquals(expected.size, delivered.size)
            for (i in expected.indices) {
                assertContentEquals(expected[i], delivered[i])
            }
        } finally {
            host.shutdownAndJoin()
            scope.cancel()
        }
    }

    test("ProcessExited(0) times out after 1s on inherited stdout pipe hang and suppresses exitCode=0") {
        val gen = ConnectionGeneration(3L)
        val session = FakeProcessSession(stdoutSource = FakeRawSource(hangOnEof = true))
        session.stdoutSource.enqueue("partial-1\n".encodeToByteArray())
        session.stdoutSource.finishEof() // enters hangOnEof inside readAtMostTo

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val host = ClientAgentAcpHost(scope, processClient = FakeProcessClient { session })
        val stateEvents = Channel<EnvironmentControlFrame.AcpBridgeStatePush>(32)
        val receivedChunks = Channel<ByteArray>(16)
        try {
            host.attachSession(
                generation = gen,
                sendControl = { frame ->
                    if (frame is EnvironmentControlFrame.AcpBridgeStatePush) stateEvents.send(frame)
                },
                sendAcpChunk = { _, _, bytes -> receivedChunks.send(bytes.copyOf()) },
            )
            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen, "b-hang", "fake-acp"))
            assertEquals(AcpBridgeState.Ready, withTimeout(5.seconds) { stateEvents.receive() }.state)
            assertEquals("partial-1\n", withTimeout(5.seconds) { receivedChunks.receive() }.decodeToString())

            // Give pumpStdout time to block inside readAtMostTo, then exit with code 0.
            delay(50.milliseconds)
            session.exitCode.complete(0)

            val exited = assertIs<AcpBridgeState.Exited>(withTimeout(4.seconds) { stateEvents.receive() }.state)
            assertNull(exited.exitCode, "Must never report exitCode=0 when stdout pipe timed out")
            val message = assertNotNull(exited.message)
            assertTrue("code 0" in message, "Expected original exit code in diagnostic: $message")
            assertTrue("Timed out draining ACP stdout pipe" in message, "Expected timeout diagnostic: $message")
        } finally {
            host.shutdownAndJoin()
            scope.cancel()
        }
    }

    test("ProcessExited(0) suppresses exitCode=0 when sendAcpChunk fails") {
        val gen = ConnectionGeneration(4L)
        val session = FakeProcessSession()
        session.stdoutSource.enqueue("first\n".encodeToByteArray())
        session.stdoutSource.enqueue("second\n".encodeToByteArray())
        session.stdoutSource.finishEof()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val host = ClientAgentAcpHost(scope, processClient = FakeProcessClient { session })
        val stateEvents = Channel<EnvironmentControlFrame.AcpBridgeStatePush>(32)
        var sendAttempts = 0
        val secondAttempted = CompletableDeferred<Unit>()
        try {
            host.attachSession(
                generation = gen,
                sendControl = { frame ->
                    if (frame is EnvironmentControlFrame.AcpBridgeStatePush) stateEvents.send(frame)
                },
                sendAcpChunk = { _, _, _ ->
                    sendAttempts++
                    if (sendAttempts == 2) {
                        secondAttempted.complete(Unit)
                        throw IllegalStateException("simulated websocket send failure")
                    }
                },
            )
            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen, "b-send-fail", "fake-acp"))
            assertEquals(AcpBridgeState.Ready, withTimeout(5.seconds) { stateEvents.receive() }.state)
            withTimeout(5.seconds) { secondAttempted.await() }
            session.exitCode.complete(0)

            val exited = assertIs<AcpBridgeState.Exited>(withTimeout(5.seconds) { stateEvents.receive() }.state)
            assertNull(exited.exitCode, "Must never report exitCode=0 when stdout forwarding failed")
            val message = assertNotNull(exited.message)
            assertTrue("code 0" in message, message)
            assertTrue("Failed sending ACP stdout" in message, message)
        } finally {
            host.shutdownAndJoin()
            scope.cancel()
        }
    }

    test("RemoteClose and generation switch abort credit-wait drain immediately, stale-gen ack is ignored, and sibling bridge is never blocked") {
        val gen1 = ConnectionGeneration(10L)
        val gen2 = ConnectionGeneration(11L)
        val sessions = mutableMapOf<String, FakeProcessSession>()

        fun prepareSession(command: String, chunkCount: Int): FakeProcessSession = FakeProcessSession().also { s ->
            repeat(chunkCount) { idx -> s.stdoutSource.enqueue("$command-$idx\n".encodeToByteArray()) }
            s.stdoutSource.finishEof()
            sessions[command] = s
        }

        val sRemoteClose = prepareSession("cmd-rc", AcpStreamCreditWindowChunks + 4)
        val sSiblingBlocked = prepareSession("cmd-blocked", AcpStreamCreditWindowChunks + 4)
        val sSiblingFast = prepareSession("cmd-fast", 3)
        val sGen2 = prepareSession("cmd-gen2", AcpStreamCreditWindowChunks + 2)

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val host = ClientAgentAcpHost(scope, processClient = FakeProcessClient { cmd -> sessions.getValue(cmd.executable) })
        val stateEvents = Channel<EnvironmentControlFrame.AcpBridgeStatePush>(64)
        val chunksByBridge = mutableMapOf<String, Channel<ByteArray>>()
        val chunksLock = Mutex()
        suspend fun chunkChannel(bridgeId: String): Channel<ByteArray> = chunksLock.withLock {
            chunksByBridge.getOrPut(bridgeId) { Channel(256) }
        }

        try {
            host.attachSession(
                generation = gen1,
                sendControl = { frame ->
                    if (frame is EnvironmentControlFrame.AcpBridgeStatePush) stateEvents.send(frame)
                },
                sendAcpChunk = { _, id, bytes -> chunkChannel(id).send(bytes.copyOf()) },
            )

            // 1. RemoteClose immediately aborts post-exit credit drain without waiting for credit or 1s timeout.
            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen1, "b-rc", "cmd-rc"))
            assertEquals(AcpBridgeState.Ready, withTimeout(5.seconds) { stateEvents.receive() }.state)
            val rcChunks = chunkChannel("b-rc")
            withTimeout(5.seconds) { repeat(AcpStreamCreditWindowChunks) { rcChunks.receive() } }
            sRemoteClose.exitCode.complete(0)
            delay(50.milliseconds)
            host.handleClose(EnvironmentControlFrame.AcpBridgeClose(gen1, "b-rc"))
            withTimeout(500.milliseconds) { sRemoteClose.closed.await() }
            assertNull(withTimeoutOrNull(120.milliseconds) { stateEvents.receive() })

            // 2. Blocked bridge on gen1 does NOT block sibling bridge on the same ClientAgentAcpHost.
            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen1, "b-same", "cmd-blocked"))
            assertEquals(AcpBridgeState.Ready, withTimeout(5.seconds) { stateEvents.receive() }.state)
            val blockedChunks = chunkChannel("b-same")
            withTimeout(5.seconds) { repeat(AcpStreamCreditWindowChunks) { blockedChunks.receive() } }
            sSiblingBlocked.exitCode.complete(0)

            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen1, "b-fast", "cmd-fast"))
            val fastReady = withTimeout(5.seconds) { stateEvents.receive() }
            assertEquals("b-fast", fastReady.bridgeId)
            assertEquals(AcpBridgeState.Ready, fastReady.state)
            val fastChunks = chunkChannel("b-fast")
            val fastReceived = withTimeout(5.seconds) { List(3) { fastChunks.receive().decodeToString() } }
            assertEquals(listOf("cmd-fast-0\n", "cmd-fast-1\n", "cmd-fast-2\n"), fastReceived)
            sSiblingFast.exitCode.complete(0)
            val fastExited = withTimeout(5.seconds) { stateEvents.receive() }
            assertEquals("b-fast", fastExited.bridgeId)
            assertEquals(0, assertIs<AcpBridgeState.Exited>(fastExited.state).exitCode)

            // 3. Generation switch detaches gen1 bridge immediately; stale gen1 ack cannot grant credit to gen2 bridge.
            val gen2Chunks = Channel<ByteArray>(256)
            val gen2States = Channel<EnvironmentControlFrame.AcpBridgeStatePush>(32)
            withTimeout(1.seconds) {
                host.attachSession(
                    generation = gen2,
                    sendControl = { frame ->
                        if (frame is EnvironmentControlFrame.AcpBridgeStatePush) gen2States.send(frame)
                    },
                    sendAcpChunk = { _, _, bytes -> gen2Chunks.send(bytes.copyOf()) },
                )
            }
            withTimeout(500.milliseconds) { sSiblingBlocked.closed.await() }

            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen2, "b-same", "cmd-gen2"))
            assertEquals(AcpBridgeState.Ready, withTimeout(5.seconds) { gen2States.receive() }.state)
            withTimeout(5.seconds) { repeat(AcpStreamCreditWindowChunks) { gen2Chunks.receive() } }

            // Stale gen1 ack for the exact same bridgeId must be ignored.
            host.handleAck(EnvironmentControlFrame.AcpBridgeAck(gen1, "b-same", AcpStreamCreditWindowChunks.toLong()))
            assertNull(withTimeoutOrNull(120.milliseconds) { gen2Chunks.receive() })

            // Valid gen2 ack releases the remaining 2 chunks.
            host.handleAck(EnvironmentControlFrame.AcpBridgeAck(gen2, "b-same", AcpStreamCreditWindowChunks.toLong()))
            val tail = withTimeout(5.seconds) { List(2) { gen2Chunks.receive().decodeToString() } }
            assertEquals(listOf("cmd-gen2-64\n", "cmd-gen2-65\n"), tail)
            sGen2.exitCode.complete(0)
            assertEquals(0, assertIs<AcpBridgeState.Exited>(withTimeout(5.seconds) { gen2States.receive() }.state).exitCode)

            // 4. Daemon control frame decoder accepts AcpBridgeAck cleanly.
            val ackFrame = EnvironmentControlFrame.AcpBridgeAck(gen2, "b-same", 66L)
            val encoded = EnvironmentControlJson.encodeToString(EnvironmentControlFrame.serializer(), ackFrame)
            assertEquals(ackFrame, decodeDaemonControlFrame(encoded))
        } finally {
            host.shutdownAndJoin()
            scope.cancel()
        }
    }
}
