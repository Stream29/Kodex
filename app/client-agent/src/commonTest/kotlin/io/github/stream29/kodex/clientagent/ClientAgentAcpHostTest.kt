package io.github.stream29.kodex.clientagent

import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.ProcessSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.Buffer
import kotlinx.io.readByteArray
import kotlin.coroutines.CoroutineContext
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalEncodingApi::class)
class ClientAgentAcpHostTest {
    private class EchoProcessSession : ProcessSession {
        private val pipe = Channel<ByteArray>(Channel.UNLIMITED)
        private val exitDeferred = CompletableDeferred<Int>()

        override val stdin: CoroutineRawSink = object : CoroutineRawSink {
            override suspend fun write(source: Buffer, byteCount: Long) {
                val bytes = source.readByteArray(byteCount.toInt())
                pipe.send(bytes)
            }

            override suspend fun flush() = Unit
            override suspend fun close() {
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

    @Test
    fun `ACP bridges launch literal profile commands and keep the agy fallback`() = runBlocking {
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
            host.attachSession(gen) { outgoing.send(it) }
            for (frame in listOf(
                EnvironmentControlFrame.AcpBridgeOpen(gen, "custom", "/opt/ACP Client", args, mapOf("KODEX_ACP_SESSION_ID" to "17")),
                EnvironmentControlFrame.AcpBridgeOpen(gen, "legacy", environment = mapOf("KODEX_ACP_SESSION_ID" to "18")),
                EnvironmentControlFrame.AcpBridgeOpen(gen, "blank", " ", listOf("ignored")),
            )) {
                host.handleOpen(frame)
                val actual = withTimeout(5_000) { commands.receive() }
                val expected = if (frame.bridgeId == "custom") ProcessCommand("/opt/ACP Client", args) else defaultAgyAcpProcessCommand()
                assertEquals(expected.executable, actual.executable)
                assertEquals(expected.arguments, actual.arguments)
                assertEquals(
                    frame.environment + ("KODEX_AGENT_TOKEN" to "") +
                        if (frame.environment.isEmpty()) emptyMap() else mapOf("KODEX_AGENT_ID" to ""),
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
        assertEquals(3, sessions.size)
        assertTrue(sessions.all { it.exitCode.isCompleted })
    }

    @Test
    fun `ClientAgentAcpHost opens bridge, streams chunks bidirectionally, and reports exit`() = runBlocking {
        val fakeSession = EchoProcessSession()
        val fakeClient = object : ProcessClient {
            override val coroutineContext: CoroutineContext = this@runBlocking.coroutineContext
            override suspend fun start(command: ProcessCommand): ProcessSession = fakeSession
            override fun close() = fakeSession.close()
        }

        val outgoing = Channel<EnvironmentControlFrame>(Channel.UNLIMITED)
        val host = ClientAgentAcpHost(
            daemonScope = this,
            processClient = fakeClient,
        )
        val gen = ConnectionGeneration(1L)
        host.attachSession(gen) { frame -> outgoing.send(frame) }

        host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen, "b1"))
        val ready = withTimeout(5_000L) { outgoing.receive() }
        assertEquals(EnvironmentControlFrame.AcpBridgeStatePush(gen, "b1", AcpBridgeState.Ready), ready)

        val line = """{"jsonrpc":"2.0","id":1,"method":"initialize"}""" + "\n"
        host.handleChunk(EnvironmentControlFrame.AcpStreamChunk(gen, "b1", Base64.encode(line.encodeToByteArray())))
        val echoed = withTimeout(5_000L) { outgoing.receive() } as EnvironmentControlFrame.AcpStreamChunk
        assertEquals(line, Base64.decode(echoed.dataBase64).decodeToString())

        fakeSession.finish(0)
        val exited = withTimeout(5_000L) { outgoing.receive() } as EnvironmentControlFrame.AcpBridgeStatePush
        assertTrue(exited.state is AcpBridgeState.Exited)
        assertEquals(0, (exited.state as AcpBridgeState.Exited).exitCode)

        host.shutdownAndJoin()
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
            host.attachSession(gen) { ready = true }
            host.handleOpen(EnvironmentControlFrame.AcpBridgeOpen(gen, "pending"))
            withTimeout(5_000) { starting.await() }
            host.handleClose(EnvironmentControlFrame.AcpBridgeClose(gen, "pending"))
            finishStarting.complete(Unit)
            withTimeout(5_000) { process.exitCode.await() }
            assertTrue(!ready)
        } finally {
            host.shutdownAndJoin()
        }
    }
}
