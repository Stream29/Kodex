package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.ProcessException
import io.github.stream29.kodex.utils.processclient.ProcessSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClientAgentAcpHostTest {
    @Test
    fun `ACP startup publishes the executable and native process error`() = runBlocking {
        val host = ClientAgentAcpHost(this)
        val outgoing = Channel<EnvironmentControlFrame>(Channel.UNLIMITED)
        val gen = ConnectionGeneration(1)
        try {
            host.attachSession(gen, { outgoing.send(it) })
            val executable = "kodex-fixture-acp-executable-not-installed"
            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen, "missing", executable))
            val exited = withTimeout(5_000) {
                val first = assertIs<EnvironmentControlFrame.AcpBridgeStatePush>(outgoing.receive())
                if (first.state == AcpBridgeState.Ready) outgoing.receiveExit()
                else assertIs<AcpBridgeState.Exited>(first.state)
            }
            val reason = requireNotNull(exited.message)
            assertTrue(executable in reason, reason)
            if (exited.exitCode == null) {
                assertTrue("ProcessException" in reason, reason)
                assertTrue("error 2" in reason || "No such file" in reason || "cannot find" in reason, reason)
            } else {
                assertEquals(127, exited.exitCode)
                assertTrue("errno 2" in reason && "No such file" in reason, reason)
            }
        } finally {
            host.shutdownAndJoin()
        }
    }

    private class EchoProcessSession : ProcessSession {
        private val pipe = Channel<ByteArray>(Channel.UNLIMITED)
        private val exitDeferred = CompletableDeferred<Int>()
        val writtenChunks = mutableListOf<ByteArray>()
        val stdinClosed = CompletableDeferred<Unit>()

        override val stdin: CoroutineRawSink = object : CoroutineRawSink {
            override suspend fun write(source: Buffer, byteCount: Long) {
                val bytes = source.readByteArray(byteCount.toInt())
                writtenChunks += bytes
                pipe.send(bytes)
            }

            override suspend fun flush() = Unit
            override suspend fun close() {
                stdinClosed.complete(Unit)
                pipe.close()
            }
        }

        override val stdout: CoroutineRawSource = object : CoroutineRawSource {
            override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
                val chunk = pipe.receiveCatching().getOrNull() ?: return -1L
                sink.write(chunk)
                return chunk.size.toLong()
            }

            override suspend fun close() {
                pipe.close()
            }
        }

        override val stderr: CoroutineRawSource = object : CoroutineRawSource {
            override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long = -1L
            override suspend fun close() = Unit
        }

        override val exitCode: Deferred<Int> = exitDeferred

        fun finish(code: Int = 0) {
            pipe.close()
            exitDeferred.complete(code)
        }

        override fun close() = finish(0)
        override suspend fun closeAndJoin() = finish(0)
    }

    private class BlockingStdinProcessSession : ProcessSession {
        private val exitDeferred = CompletableDeferred<Int>()
        val firstWriteStarted = CompletableDeferred<Unit>()
        val unblockFirstWrite = CompletableDeferred<Unit>()
        val writtenPayloads = mutableListOf<String>()
        var closedCount = 0

        override val stdin: CoroutineRawSink = object : CoroutineRawSink {
            override suspend fun write(source: Buffer, byteCount: Long) {
                val text = source.readByteArray(byteCount.toInt()).decodeToString()
                if (firstWriteStarted.complete(Unit)) {
                    unblockFirstWrite.await()
                }
                writtenPayloads += text
            }

            override suspend fun flush() = Unit
            override suspend fun close() = Unit
        }

        override val stdout: CoroutineRawSource = object : CoroutineRawSource {
            override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
                exitDeferred.await()
                return -1L
            }

            override suspend fun close() = Unit
        }

        override val stderr: CoroutineRawSource = object : CoroutineRawSource {
            override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long = -1L
            override suspend fun close() = Unit
        }

        override val exitCode: Deferred<Int> = exitDeferred

        override fun close() {
            closedCount += 1
            exitDeferred.complete(0)
        }

        override suspend fun closeAndJoin() {
            close()
        }
    }

    @Test
    fun `ACP bridges launch only the specified executable and literal arguments`() = runBlocking {
        val commands = Channel<ProcessCommand>(Channel.UNLIMITED)
        val sessions = mutableListOf<EchoProcessSession>()
        val fakeClient = object : ProcessClient {
            override val coroutineContext: CoroutineContext = this@runBlocking.coroutineContext
            override suspend fun start(command: ProcessCommand): ProcessSession {
                commands.send(command)
                return EchoProcessSession().also { sessions += it }
            }
            override fun close() = Unit
        }
        val outgoing = Channel<EnvironmentControlFrame>(Channel.UNLIMITED)
        val host = ClientAgentAcpHost(this, fakeClient)
        val gen = ConnectionGeneration(1L)
        val args = listOf("--acp", "two words; literal $")
        try {
            host.attachSession(gen, { outgoing.send(it) })
            for (frame in listOf(
                EnvironmentControlFrame.AcpBridgeOpen(
                    gen,
                    "session",
                    "/opt/ACP Client",
                    args,
                    mapOf("KODEX_ACP_SESSION_ID" to "17", "KODEX_AGENT_ID" to "99", "KODEX_AGENT_TOKEN" to "fixture"),
                ),
                EnvironmentControlFrame.AcpBridgeOpen(gen, "probe", "another-client"),
            )) {
                host.handleOpen(frame)
                val actual = withTimeout(5_000) { commands.receive() }
                assertEquals(frame.command, actual.executable)
                assertEquals(frame.args, actual.arguments)
                assertEquals(
                    frame.environment + ("KODEX_AGENT_TOKEN" to "") +
                        if (frame.bridgeId == "session") mapOf("KODEX_AGENT_ID" to "") else emptyMap(),
                    actual.environment,
                )
                assertEquals(
                    EnvironmentControlFrame.AcpBridgeStatePush(gen, frame.bridgeId, AcpBridgeState.Ready),
                    withTimeout(5_000) { outgoing.receive() },
                )
            }
        } finally {
            host.shutdownAndJoin()
        }
        assertEquals(2, sessions.size)
        assertTrue(sessions.all { it.exitCode.isCompleted })
    }

    @Test
    fun `ClientAgentAcpHost opens bridge streams raw chunks bidirectionally and reports exit`() = runBlocking {
        val fakeSession = EchoProcessSession()
        val fakeClient = object : ProcessClient {
            override val coroutineContext: CoroutineContext = this@runBlocking.coroutineContext
            override suspend fun start(command: ProcessCommand): ProcessSession = fakeSession
            override fun close() = fakeSession.close()
        }

        val outgoingControl = Channel<EnvironmentControlFrame>(Channel.UNLIMITED)
        val outgoingChunks = Channel<Triple<ConnectionGeneration, String, ByteArray>>(Channel.UNLIMITED)
        val host = ClientAgentAcpHost(
            daemonScope = this,
            processClient = fakeClient,
        )
        val gen = ConnectionGeneration(1L)
        host.attachSession(
            generation = gen,
            sendControl = { frame -> outgoingControl.send(frame) },
            sendAcpChunk = { g, id, bytes -> outgoingChunks.send(Triple(g, id, bytes)) },
        )

        host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen, "b1", "echo-fixture"))
        val ready = withTimeout(5_000L) { outgoingControl.receive() }
        assertEquals(EnvironmentControlFrame.AcpBridgeStatePush(gen, "b1", AcpBridgeState.Ready), ready)

        val line = """{"jsonrpc":"2.0","id":1,"method":"initialize"}""" + "\n"
        host.handleChunk(gen, "b1", line.encodeToByteArray())
        val (echoGen, echoBridge, echoBytes) = withTimeout(5_000L) { outgoingChunks.receive() }
        assertEquals(gen, echoGen)
        assertEquals("b1", echoBridge)
        assertEquals(line, echoBytes.decodeToString())

        fakeSession.finish(0)
        val exited = withTimeout(5_000L) { outgoingControl.receive() } as EnvironmentControlFrame.AcpBridgeStatePush
        assertTrue(exited.state is AcpBridgeState.Exited)
        assertEquals(0, (exited.state as AcpBridgeState.Exited).exitCode)

        host.shutdownAndJoin()
    }

    @Test
    fun `same-bridge stdin chunks and normal close preserve strict FIFO ordering`() = runBlocking {
        val fakeSession = EchoProcessSession()
        val fakeClient = object : ProcessClient {
            override val coroutineContext: CoroutineContext = this@runBlocking.coroutineContext
            override suspend fun start(command: ProcessCommand): ProcessSession = fakeSession
            override fun close() = fakeSession.close()
        }
        val outgoingControl = Channel<EnvironmentControlFrame>(Channel.UNLIMITED)
        val host = ClientAgentAcpHost(this, fakeClient)
        val gen = ConnectionGeneration(1L)
        try {
            host.attachSession(gen, { outgoingControl.send(it) })
            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen, "ordered", "echo-fixture"))
            assertEquals(
                EnvironmentControlFrame.AcpBridgeStatePush(gen, "ordered", AcpBridgeState.Ready),
                withTimeout(5_000L) { outgoingControl.receive() },
            )
            for (i in 1..10) {
                host.handleChunk(gen, "ordered", "chunk-$i\n".encodeToByteArray())
            }
            host.handleClose(EnvironmentControlFrame.AcpBridgeClose(gen, "ordered"))
            withTimeout(5_000L) { fakeSession.stdinClosed.await() }
            withTimeout(5_000L) { fakeSession.exitCode.await() }
            assertEquals(
                (1..10).map { "chunk-$it\n" },
                fakeSession.writtenChunks.map { it.decodeToString() },
            )
        } finally {
            host.shutdownAndJoin()
        }
    }

    @Test
    fun slowBridgeOverflowsBoundedStdinQueueReportsExitOnceDiscardsQueuedDataAndNeverBlocksSiblingBridge() = runBlocking {
        val stalledSession = BlockingStdinProcessSession()
        val siblingSession = EchoProcessSession()
        val fakeClient = object : ProcessClient {
            override val coroutineContext: CoroutineContext = this@runBlocking.coroutineContext
            override suspend fun start(command: ProcessCommand): ProcessSession = when (command.executable) {
                "stalled" -> stalledSession
                else -> siblingSession
            }
            override fun close() = Unit
        }
        val outgoingControl = Channel<EnvironmentControlFrame>(Channel.UNLIMITED)
        val outgoingChunks = Channel<Triple<ConnectionGeneration, String, ByteArray>>(Channel.UNLIMITED)
        val host = ClientAgentAcpHost(
            daemonScope = this,
            processClient = fakeClient,
            maxStdinQueuedFrames = 2,
            maxStdinQueuedBytes = 1024L,
        )
        val gen = ConnectionGeneration(2L)
        try {
            host.attachSession(
                generation = gen,
                sendControl = { outgoingControl.send(it) },
                sendAcpChunk = { g, id, bytes -> outgoingChunks.send(Triple(g, id, bytes)) },
            )
            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen, "slow", "stalled"))
            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen, "fast", "sibling"))
            val readyIds = setOf(
                assertIs<EnvironmentControlFrame.AcpBridgeStatePush>(withTimeout(5_000L) { outgoingControl.receive() }).bridgeId,
                assertIs<EnvironmentControlFrame.AcpBridgeStatePush>(withTimeout(5_000L) { outgoingControl.receive() }).bridgeId,
            )
            assertEquals(setOf("slow", "fast"), readyIds)

            // Block stdinWriter on first chunk, fill bounded queue (2 frames), then overflow on 4th chunk.
            host.handleChunk(gen, "slow", "blocked-1\n".encodeToByteArray())
            withTimeout(5_000L) { stalledSession.firstWriteStarted.await() }
            host.handleChunk(gen, "slow", "queued-2\n".encodeToByteArray())
            host.handleChunk(gen, "slow", "queued-3\n".encodeToByteArray())
            host.handleChunk(gen, "slow", "overflow-4\n".encodeToByteArray())

            // Slow bridge must terminate and emit Exited exactly once, without waiting for unblock.
            val exitPush = withTimeout(5_000L) {
                assertIs<EnvironmentControlFrame.AcpBridgeStatePush>(outgoingControl.receive())
            }
            assertEquals("slow", exitPush.bridgeId)
            val exited = assertIs<AcpBridgeState.Exited>(exitPush.state)
            assertTrue("overflow" in exited.message.orEmpty(), exited.message)
            assertFalse(host.hasLiveBridge(gen, "slow"))
            assertTrue(stalledSession.closedCount >= 1)
            assertTrue(stalledSession.writtenPayloads.isEmpty(), "Queued chunks must be discarded on overflow")

            // Sibling bridge remained completely responsive.
            host.handleChunk(gen, "fast", "sibling-ok\n".encodeToByteArray())
            val (_, siblingId, siblingBytes) = withTimeout(5_000L) { outgoingChunks.receive() }
            assertEquals("fast", siblingId)
            assertEquals("sibling-ok\n", siblingBytes.decodeToString())

            // No duplicate Exited push for "slow".
            assertNull(withTimeoutOrNull(150L) { outgoingControl.receive() })
        } finally {
            stalledSession.unblockFirstWrite.complete(Unit)
            host.shutdownAndJoin()
        }
    }

    @Test
    fun `closing a bridge while process start is pending still closes the late process`() = runBlocking {
        val starting = CompletableDeferred<Unit>()
        val finishStarting = CompletableDeferred<Unit>()
        val process = EchoProcessSession()
        val fakeClient = object : ProcessClient {
            override val coroutineContext: CoroutineContext = this@runBlocking.coroutineContext
            override suspend fun start(command: ProcessCommand): ProcessSession {
                starting.complete(Unit)
                finishStarting.await()
                return process
            }
            override fun close() = Unit
        }
        val host = ClientAgentAcpHost(this, fakeClient)
        val gen = ConnectionGeneration(1)
        var ready = false
        try {
            host.attachSession(gen, { ready = true })
            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen, "pending", "pending-fixture"))
            withTimeout(5_000) { starting.await() }
            host.handleClose(EnvironmentControlFrame.AcpBridgeClose(gen, "pending"))
            finishStarting.complete(Unit)
            withTimeout(5_000) { process.exitCode.await() }
            assertTrue(!ready)
        } finally {
            host.shutdownAndJoin()
        }
    }

    @Test
    fun `ACP exit keeps bounded stderr and redacts an injected credential`() = runBlocking {
        val fakeSession = EchoProcessSession()
        val secret = "fixture-bearer-value"
        val fixtureStderr = Buffer().apply {
            write(("discard-this\n" + "x".repeat(9000) + "\nTLS certificate rejected ($secret)\n").encodeToByteArray())
        }
        val fakeClient = object : ProcessClient {
            override val coroutineContext: CoroutineContext = this@runBlocking.coroutineContext
            override suspend fun start(command: ProcessCommand): ProcessSession = object : ProcessSession by fakeSession {
                override val stderr = object : CoroutineRawSource {
                    override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long =
                        fixtureStderr.readAtMostTo(sink, byteCount)
                    override suspend fun close() = Unit
                }
            }
            override fun close() = Unit
        }
        val host = ClientAgentAcpHost(this, fakeClient)
        val outgoing = Channel<EnvironmentControlFrame>(Channel.UNLIMITED)
        val gen = ConnectionGeneration(1)
        try {
            host.attachSession(gen, { outgoing.send(it) })
            fakeSession.finish(23)
            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(
                gen, "broken", "fixture-client", environment = mapOf("BACKEND_TOKEN" to secret),
            ))
            assertEquals(AcpBridgeState.Ready, assertIs<EnvironmentControlFrame.AcpBridgeStatePush>(
                withTimeout(5_000) { outgoing.receive() },
            ).state)
            val exited = withTimeout(5_000) { outgoing.receiveExit() }
            val reason = requireNotNull(exited.message)
            assertEquals(23, exited.exitCode)
            assertTrue("code 23" in reason && "TLS certificate rejected" in reason, reason)
            assertTrue("discard-this" !in reason && secret !in reason && reason.length < 8400, reason)
        } finally {
            host.shutdownAndJoin()
        }
    }

    @Test
    fun `ACP exit observation reports the exception and cause rather than only unknown status`() = runBlocking {
        val session = EchoProcessSession().apply { finish() }
        val secret = "fixture-literal-secret"
        val exitFailure = CompletableDeferred<Int>().also {
            it.completeExceptionally(ProcessException("waitpid failed", IllegalStateException("errno 10: $secret")))
        }
        val fakeClient = object : ProcessClient {
            override val coroutineContext: CoroutineContext = this@runBlocking.coroutineContext
            override suspend fun start(command: ProcessCommand): ProcessSession = object : ProcessSession by session {
                override val exitCode: Deferred<Int> = exitFailure
            }
            override fun close() = Unit
        }
        val host = ClientAgentAcpHost(this, fakeClient)
        val outgoing = Channel<EnvironmentControlFrame>(Channel.UNLIMITED)
        val gen = ConnectionGeneration(1)
        try {
            host.attachSession(gen, { outgoing.send(it) })
            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(
                gen, "exit-watch", "fixture-client", args = listOf("--token", secret),
            ))
            withTimeout(5_000) { outgoing.receive() } // Ready
            val exited = withTimeout(5_000) { outgoing.receiveExit() }
            assertEquals(null, exited.exitCode)
            val reason = requireNotNull(exited.message)
            assertTrue("ProcessException: waitpid failed" in reason && "IllegalStateException: errno 10" in reason, reason)
            assertTrue(secret !in reason, reason)
        } finally {
            host.shutdownAndJoin()
        }
    }

    private suspend fun Channel<EnvironmentControlFrame>.receiveExit(): AcpBridgeState.Exited =
        assertIs<AcpBridgeState.Exited>(assertIs<EnvironmentControlFrame.AcpBridgeStatePush>(receive()).state)
}
