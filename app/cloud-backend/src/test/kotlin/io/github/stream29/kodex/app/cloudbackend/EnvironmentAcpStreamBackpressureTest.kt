package io.github.stream29.kodex.app.cloudbackend

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxyUtil
import ch.qos.logback.core.AppenderBase
import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.acp.backend.AcpV1Bridge
import io.github.stream29.kodex.acp.backend.AcpEnvironmentOfflineException
import io.github.stream29.kodex.agentruntime.contract.LiveAcpAttachment
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.agentstorage.postgres.PostgresDatabase
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBinaryFrameDecodeResult
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.env.protocol.decodeAcpBinaryFrame
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.compressBlock
import io.github.stream29.kodex.utils.zlib.compressBlockIfBeneficial
import io.github.stream29.kodex.utils.zlib.decompressBlock
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.slf4j.LoggerFactory
import java.util.Base64
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private const val KiB = 1024
private const val MiB = 1024 * KiB
private const val MaxChunk = AcpStreamMaxChunkBytes
private const val AuthMarker = "fixture-only-ACP-auth-token-marker"
private const val StderrMarker = "fixture-only-ACP-stderr-marker"
private const val PayloadMarker = "fixture-only-ACP-payload-marker"
private val FixtureEnv = EnvironmentId("acp-backpressure-fixture")

val environmentAcpBurstTest by testSuite(compartment = { CloudStorageConcurrentCompartment }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }

    for (chunkSize in listOf(1, 16 * KiB, MaxChunk)) {
        test("paused reader resumes and accepts 256 ordered $chunkSize byte chunks across Redis windows") {
            withIsolatedAuthDatabase(adminPool()) { database ->
                withBridgePeer(database) {
                val bridge = openBridge()
                // Four unequal JSON-RPC lines, split at arbitrary chunk boundaries (including within UTF-8).
                val expected = List(4) { i -> rpcLine(i, 64 * chunkSize + if (i % 2 == 0) 1 else -1) }
                val wire = expected.joinToString("\n", postfix = "\n").encodeToByteArray()
                assertEquals(256 * chunkSize, wire.size)
                val sentinel = rpcLine(999, 64)
                val received = coroutineScope {
                    val reader = async(start = kotlinx.coroutines.CoroutineStart.LAZY) {
                        bridge.incomingLines.takeWhile { it != sentinel }.toList()
                    }
                    for (i in 0 until 256) {
                        chunk(bridge, wire.copyOfRange(i * chunkSize, (i + 1) * chunkSize))
                        if ((i + 1) % 32 == 0) {
                            if (i == 31) {
                                barrier()
                                assertTrue(bridge.isOpen)
                                reader.start()
                            }
                            awaitChunks(bridge, i + 1)
                        }
                    }
                    chunk(bridge, "$sentinel\n".encodeToByteArray())
                    reader.await()
                }
                assertEquals(expected.size, received.size)
                for ((i, line) in received.withIndex()) {
                    assertTrue(line == expected[i], "JSON-RPC line $i differs or arrived out of order")
                }
                expectCloseFrame(bridge)
                println("ACP burst: 256 x $chunkSize B, ${wire.size} payload B, four exact ordered lines")
            }
            }
        }
    }
}

val environmentAcpLifecycleTest by testSuite(compartment = { TestCompartment.RealTime }) {
    val adminPool = testFixture { openCloudPostgresAdminPool() } closeWith { closeAsync() }

    test("a remote worker owns multiple prompts and cancellation, while the WS replica resolves and retires its invocation") {
        withIsolatedAuthDatabase(adminPool()) { database ->
            withBridgePeer(database) {
                val agent = AgentId(73)
                val invocation = "invocation-73"
                val env = FixtureEnv.value
                val gen = generation.value
                val transport = coroutineScope {
                    val pending = async { provider.openTransport(env, "fixture", emptyList(), agent, invocation) }
                    val open = receive<EnvironmentControlFrame.AcpBridgeOpen>()
                    assertTrue(!open.environment["KODEX_BACKEND_TOKEN"].isNullOrBlank())
                    send(EnvironmentControlFrame.AcpBridgeStatePush(generation, open.bridgeId, AcpBridgeState.Ready))
                    assertIs<RedisAcpTransport>(pending.await().second)
                }
                assertTrue(worker.liveSessions.isEmpty())
                assertTrue(hub.acp.hasLiveBridge(agent, invocation, env, gen))
                assertFalse(hub.acp.hasLiveBridge(agent, "previous", env, gen))
                assertFalse(hub.acp.hasLiveBridge(agent, invocation, env, gen + 1))
                assertEquals(null, hub.acp.currentLiveAttachment(agent, invocation, env, gen))
                coroutineScope {
                    AcpV1Bridge(this, transport).use { protocol ->
                        suspend fun reply(request: JsonObject, result: String) {
                            val id = checkNotNull(request["id"])
                            chunk(transport, "{\"jsonrpc\":\"2.0\",\"id\":$id,\"result\":$result}\n".encodeToByteArray())
                        }
                        val opening = async {
                            protocol.ensureInitialized()
                            protocol.newSession("/fixture")
                        }
                        reply(rpc(transport, "initialize"), """{"protocolVersion":1}""")
                        reply(rpc(transport, "session/new"), """{"sessionId":"s"}""")
                        assertEquals("s", opening.await().externalSessionId)
                        val attachment = LiveAcpAttachment(agent, invocation, env, gen, 17)
                        provider.publishAttachment(attachment)
                        assertEquals(attachment, hub.acp.currentLiveAttachment(agent, invocation, env, gen))
                        assertEquals(null, hub.acp.currentLiveAttachment(agent, "previous", env, gen))
                        for (stop in listOf("end_turn", "cancelled")) {
                            val prompt = async { protocol.compactNative("s") }
                            val request = rpc(transport, "session/prompt")
                            if (stop == "cancelled") {
                                transport.sendLine("""{"jsonrpc":"2.0","method":"session/cancel","params":{"sessionId":"s"}}""")
                                rpc(transport, "session/cancel")
                            }
                            reply(request, """{"stopReason":"$stop"}""")
                            assertEquals(stop, prompt.await().stopReason)
                        }
                        hub.acp.closeAgent(agent)
                        expectCloseFrame(transport)
                        transport.closed.await()
                        assertFalse(provider.hasLiveBridge(agent, invocation, env, gen))
                    }
                }
            }
        }
    }

    test("a stalled bridge does not block another bridge, remote calls or heartbeats") {
        withIsolatedAuthDatabase(adminPool()) { database ->
            withBridgePeer(database) {
            val stalled = openBridge()
            val progressing = openBridge()
            val filler = ByteArray(MaxChunk) { 'a'.code.toByte() }
            val fillerFrame = buildBinaryChunk(stalled, filler)
            repeat(RedisBoundedByteStream.MaxChunks) { socket.send(Frame.Binary(fin = true, data = fillerFrame)) }
            awaitChunks(stalled, RedisBoundedByteStream.MaxChunks)
            val line = rpcLine(123, 64)
            chunk(progressing, "$line\n".encodeToByteArray())
            assertEquals(line, progressing.incomingLines.first())
            expectCloseFrame(progressing)

            coroutineScope {
                val operation = EnvironmentOperation.RunOneShotCommand("echo", listOf("fixture"), workingDirectory = "/fixture")
                val call = async { hub.dispatchCall(FixtureEnv, operation) }
                val dispatch = receive<EnvironmentControlFrame.DispatchCall>()
                assertEquals(operation, dispatch.operation)
                val output = EnvironmentOperationResult.OneShotCommandOutput(
                    exitCode = 0,
                    output = "fixture",
                    timedOut = false,
                    outputTruncated = false,
                )
                send(EnvironmentControlFrame.CallResult(dispatch.callId, generation, EnvironmentCallOutcome.Succeeded(output)))
                assertEquals(RemoteCallState.Succeeded(output), call.await())
            }
            val now = clock.millis.addAndGet(1_000)
            send(EnvironmentControlFrame.Heartbeat(generation, now))
            hub.environments.first { (it.singleOrNull()?.lastHeartbeatEpochMillis ?: 0L) >= now }
            assertEquals(now, hub.listEnvironments().single().lastHeartbeatEpochMillis)
            var echoed = receive<EnvironmentControlFrame.Heartbeat>()
            while (echoed.timestampEpochMillis < now) {
                echoed = receive<EnvironmentControlFrame.Heartbeat>()
            }
            assertEquals(now, echoed.timestampEpochMillis)
            assertTrue(stalled.isOpen)

            stalled.close()
            stalled.close() // Idempotent, with no second wire close.
            expectCloseFrame(stalled)
            assertClosed(stalled, "initiator=local-close", "Transport closed locally")
            openBridge().close()
        }
        }
    }

    test("a stalled bridge closes only after both the Redis window and bounded WS handoff are exhausted") {
        withIsolatedAuthDatabase(adminPool()) { database ->
        captureBridgeLogs { logs ->
            withBridgePeer(database) {
                val bridge = openBridge()
                val enteredCollector = CompletableDeferred<Unit>()
                coroutineScope {
                    val reader = launch {
                        bridge.incomingLines.collect {
                            enteredCollector.complete(Unit)
                            awaitCancellation()
                        }
                    }
                    chunk(bridge, "${rpcLine(1, 64)}\n".encodeToByteArray())
                    enteredCollector.await()
                    val fillerFrame = buildBinaryChunk(bridge, ByteArray(MaxChunk) { 'a'.code.toByte() })
                    repeat(RedisBoundedByteStream.MaxChunks - 1) { socket.send(Frame.Binary(fin = true, data = fillerFrame)) }
                    awaitChunks(bridge, RedisBoundedByteStream.MaxChunks)
                    assertTrue(bridge.isOpen)
                    repeat(RedisBoundedByteStream.MaxChunks + 2) { socket.send(Frame.Binary(fin = true, data = fillerFrame)) }
                    expectCloseFrame(bridge)
                    bridge.closed.await()
                    reader.cancelAndJoin()
                    assertClosed(bridge, "initiator=backpressure", "handoff full")
                    logs.assertClose(bridge.bridgeId, "initiator=backpressure", "handoff full")
                    barrier()
                }
            }
        }
        }
    }

    test("Exited(0) drains final stdout before retiring the bridge, even when the RPC reader starts late") {
        withIsolatedAuthDatabase(adminPool()) { database ->
            withBridgePeer(database) {
                val bridge = openBridge()
                val response = """{"jsonrpc":"2.0","id":4,"result":{"stopReason":"end_turn"}}"""
                chunk(bridge, response.take(17).encodeToByteArray())
                chunk(bridge, "${response.drop(17)}\n".encodeToByteArray())
                send(EnvironmentControlFrame.AcpBridgeStatePush(generation, bridge.bridgeId, AcpBridgeState.Exited(0)))
                barrier()
                assertEquals(listOf(response), bridge.incomingLines.toList())
                assertClosed(bridge, "initiator=remote-exit", "exitCode=0")
                openBridge().close() // Exited must not be echoed as a close.
            }
        }
    }

    test("a delayed launch cannot replace the current invocation on another worker") {
        withIsolatedAuthDatabase(adminPool()) { database ->
            withBridgePeer(database) {
                val agent = AgentId(97)
                val env = FixtureEnv.value
                val bridge = coroutineScope {
                    val opening = async { provider.openTransport(env, "fixture", emptyList(), agent, "current") }
                    val open = receive<EnvironmentControlFrame.AcpBridgeOpen>()
                    send(EnvironmentControlFrame.AcpBridgeStatePush(generation, open.bridgeId, AcpBridgeState.Ready))
                    assertIs<RedisAcpTransport>(opening.await().second)
                }
                val late = HubAcpEnvironmentBridgeProvider(CloudEnvironmentRuntimeBridge(initialHub = hub))
                assertFailsWith<AcpEnvironmentOfflineException> {
                    late.openTransport(env, "fixture", emptyList(), agent, "old")
                }
                assertTrue(late.hasLiveBridge(agent, "current", env, generation.value))
                assertFalse(late.hasLiveBridge(agent, "old", env, generation.value))
                chunk(bridge, "still-live\n".encodeToByteArray())
                assertEquals("still-live", bridge.incomingLines.first())
                expectCloseFrame(bridge)
            }
        }
    }

    test("remote exits report the exit code during startup and suppress the daemon message") {
        withIsolatedAuthDatabase(adminPool()) { database ->
        captureBridgeLogs { logs ->
            withBridgePeer(database) {
                coroutineScope {
                    val opening = async { runCatching { provider.openTransport(FixtureEnv.value, "fixture", emptyList(), null) } }
                    val open = receive<EnvironmentControlFrame.AcpBridgeOpen>()
                    send(EnvironmentControlFrame.AcpBridgeStatePush(generation, open.bridgeId, AcpBridgeState.Exited(23, "$AuthMarker $StderrMarker")))
                    val failure = opening.await().exceptionOrNull() ?: fail("An exited process must not open a bridge")
                    assertDiagnostic(failure.message.orEmpty(), open.bridgeId, "initiator=remote-exit", "exitCode=23")
                    barrier()
                    logs.assertClose(open.bridgeId, "initiator=remote-exit", "exitCode=23")
                }
                val bridge = openBridge()
                chunk(bridge, "$PayloadMarker\n".encodeToByteArray())
                send(EnvironmentControlFrame.AcpBridgeStatePush(generation, bridge.bridgeId, AcpBridgeState.Exited(message = StderrMarker)))
                barrier()
                assertClosed(bridge, "initiator=remote-exit", "exitCode=unknown")
                logs.assertClose(bridge.bridgeId, "initiator=remote-exit", "exitCode=unknown")
                openBridge().close() // Remote exit must not be echoed as AcpBridgeClose.
            }
            logs.assertNoSecrets()
        }
        }
    }

    test("socket disconnect closes bridges with an environment reason and discards their queues") {
        withIsolatedAuthDatabase(adminPool()) { database ->
        captureBridgeLogs { logs ->
            withBridgePeer(database) {
                val bridges = List(2) { openBridge() }
                for (bridge in bridges) chunk(bridge, "$PayloadMarker\n".encodeToByteArray())
                barrier()
                socket.close()
                hub.environments.first { it.singleOrNull()?.status == EnvironmentStatus.Offline }
                for (bridge in bridges) {
                    assertClosed(bridge, "initiator=environment-disconnect", "SocketClosed")
                    logs.assertClose(bridge.bridgeId, "initiator=environment-disconnect", "SocketClosed")
                }
            }
            logs.assertNoSecrets()
        }
        }
    }

    test("malformed binary frames and corrupt zlib streams close only the offending bridge without logging frame bodies") {
        withIsolatedAuthDatabase(adminPool()) { database ->
        captureBridgeLogs { logs ->
            withBridgePeer(database) {
                val healthy = openBridge()

                // Unroutable frames (bad magic, truncated header) are dropped without closing healthy bridges.
                socket.send(Frame.Binary(fin = true, data = "BADM".encodeToByteArray() + ByteArray(20)))
                socket.send(Frame.Binary(fin = true, data = byteArrayOf(0x4B, 0x41, 0x43)))
                // Legacy JSON AcpStreamChunk is rejected as a malformed control frame without closing healthy bridges.
                socket.send(Frame.Text(
                    """{"frame_type":"acp_stream_chunk","generation":${generation.value},"bridgeId":"${healthy.bridgeId}","dataBase64":"${encode(PayloadMarker.encodeToByteArray())}"}""",
                ))
                // Wrong generation and unknown bridge with corrupt zlib are dropped before decompressing.
                val wrongGen = encodeAcpBinaryFrame(
                    generation.next(),
                    healthy.bridgeId,
                    AcpBinaryEncoding.Zlib,
                    byteArrayOf(0x00, 0x01, 0x02),
                )
                socket.send(Frame.Binary(fin = true, data = wrongGen))
                val unknownBridge = encodeAcpBinaryFrame(
                    generation,
                    "non-existent-bridge",
                    AcpBinaryEncoding.Zlib,
                    byteArrayOf(0x00, 0x01, 0x02),
                )
                socket.send(Frame.Binary(fin = true, data = unknownBridge))
                barrier()
                assertTrue(healthy.isOpen)
                assertTrue(logs.entries.any { "Ignoring malformed control frame" in it })

                // Routed faults targeting a live bridge close ONLY that bridge.
                val validZlib = compressBlock("$PayloadMarker\n".encodeToByteArray(), ZlibFormat.Zlib)
                val badAdler = validZlib.copyOf().also { it[it.lastIndex] = (it[it.lastIndex].toInt() xor 0xFF).toByte() }
                val zipBomb = compressBlock(ByteArray(MaxChunk + 1024) { 'z'.code.toByte() }, ZlibFormat.Zlib)
                val emptyZlib = compressBlock(ByteArray(0), ZlibFormat.Zlib)

                val faultCases: List<Pair<(RedisAcpTransport) -> ByteArray, String>> = listOf(
                    // Non-zero flags
                    { b: RedisAcpTransport ->
                        encodeAcpBinaryFrame(generation, b.bridgeId, AcpBinaryEncoding.Identity, byteArrayOf(0x0A))
                            .also { it[7] = 0x01 }
                    } to "NonZeroFlags",
                    // Unknown encoding
                    { b: RedisAcpTransport ->
                        encodeAcpBinaryFrame(generation, b.bridgeId, AcpBinaryEncoding.Identity, byteArrayOf(0x0A))
                            .also { it[5] = 0x02 }
                    } to "UnknownEncoding",
                    // Oversized wire payload (64 KiB + 1)
                    { b: RedisAcpTransport ->
                        val base = encodeAcpBinaryFrame(generation, b.bridgeId, AcpBinaryEncoding.Identity, byteArrayOf(0x0A))
                        val headerLen = 18 + b.bridgeId.encodeToByteArray().size
                        ByteArray(headerLen + MaxChunk + 1).also { base.copyInto(it, endIndex = headerLen) }
                    } to "ACP chunk exceeds 64 KiB",
                    // Corrupted Adler-32
                    { b: RedisAcpTransport -> encodeAcpBinaryFrame(generation, b.bridgeId, AcpBinaryEncoding.Zlib, badAdler) } to "ChecksumMismatch",
                    // Zip-bomb (> 64 KiB decompressed)
                    { b: RedisAcpTransport -> encodeAcpBinaryFrame(generation, b.bridgeId, AcpBinaryEncoding.Zlib, zipBomb) } to "ACP chunk exceeds 64 KiB",
                    // Zlib decompressing to 0 bytes
                    { b: RedisAcpTransport -> encodeAcpBinaryFrame(generation, b.bridgeId, AcpBinaryEncoding.Zlib, emptyZlib) } to "must not be empty",
                )

                for ((frameBuilder, expectedReason) in faultCases) {
                    val victim = openBridge()
                    chunk(victim, "$PayloadMarker\n".encodeToByteArray())
                    socket.send(Frame.Binary(fin = true, data = frameBuilder(victim)))
                    expectCloseFrame(victim)
                    assertClosed(victim, "initiator=malformed-frame", expectedReason)
                    logs.assertClose(victim.bridgeId, "initiator=malformed-frame", expectedReason)
                }

                val line = rpcLine(123, 64)
                chunk(healthy, "$line\n".encodeToByteArray())
                assertEquals(line, healthy.incomingLines.first())
                expectCloseFrame(healthy)
            }
            logs.assertNoSecrets()
        }
        }
    }

    test("a JSON-RPC line can be exactly 32 MiB but not one byte longer") {
        withIsolatedAuthDatabase(adminPool()) { database ->
        captureBridgeLogs { logs ->
            withBridgePeer(database) {
                val bridge = openBridge()
                coroutineScope {
                    val atLimit = CompletableDeferred<Int>()
                    val reader = async {
                        assertFailsWith<IllegalStateException> {
                            bridge.incomingLines.collect { atLimit.complete(it.length) }
                        }
                    }
                    val head = """{"jsonrpc":"2.0","id":1,"result":"$PayloadMarker""".encodeToByteArray()
                    val filled = ByteArray(MaxChunk) { 'a'.code.toByte() }
                    val first = buildBinaryChunk(bridge, filled.copyOf().also { head.copyInto(it) })
                    val middle = buildBinaryChunk(bridge, filled)
                    val last = buildBinaryChunk(bridge, filled.copyOf().also { "\"}".encodeToByteArray().copyInto(it, it.size - 2) })
                    suspend fun sendLine(previousChunks: Int) {
                        socket.send(Frame.Binary(fin = true, data = first))
                        repeat(32 * MiB / MaxChunk - 2) { index ->
                            socket.send(Frame.Binary(fin = true, data = middle))
                            if ((index + 2) % 32 == 0) awaitChunks(bridge, previousChunks + index + 2)
                        }
                        socket.send(Frame.Binary(fin = true, data = last))
                    }
                    sendLine(0)
                    chunk(bridge, byteArrayOf('\n'.code.toByte()))
                    assertEquals(32 * MiB, atLimit.await())
                    sendLine(32 * MiB / MaxChunk + 1)
                    chunk(bridge, "x\n".encodeToByteArray())
                    val failure = reader.await()
                    assertDiagnostic(failure.message.orEmpty(), bridge.bridgeId, "initiator=line-limit-exceeded", "32 MiB")
                    expectCloseFrame(bridge)
                    assertClosed(bridge, "initiator=line-limit-exceeded", "32 MiB")
                    logs.assertClose(bridge.bridgeId, "initiator=line-limit-exceeded", "32 MiB")
                }
            }
            logs.assertNoSecrets()
        }
        }
    }

    test("normal local close acts as a tail barrier after previously accepted outbound binary ACP chunks") {
        withIsolatedAuthDatabase(adminPool()) { database ->
            withBridgePeer(database) {
            val bridge = openBridge()
            val lines = List(8) { index -> rpcLine(index, 64) } + List(8) { index -> rpcLine(index + 100, 1024) }
            for (line in lines) {
                bridge.sendLine(line)
            }
            bridge.close()

            val receivedBytes = mutableListOf<Byte>()
            var sawIdentity = false
            var sawZlib = false
            while (true) {
                when (val raw = socket.incoming.receive()) {
                    is Frame.Binary -> {
                        val valid = assertIs<AcpBinaryFrameDecodeResult.Valid>(decodeAcpBinaryFrame(raw.data))
                        assertEquals(bridge.bridgeId, valid.frame.bridgeId)
                        assertEquals(generation, valid.frame.generation)
                        val chunkBytes = when (valid.frame.encoding) {
                            AcpBinaryEncoding.Identity -> {
                                sawIdentity = true
                                valid.frame.payload
                            }
                            AcpBinaryEncoding.Zlib -> {
                                sawZlib = true
                                decompressBlock(valid.frame.payload, ZlibFormat.Zlib, MaxChunk)
                            }
                        }
                        receivedBytes += chunkBytes.toList()
                    }
                    is Frame.Text -> {
                        when (val frame = EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(raw.readText())) {
                            is EnvironmentControlFrame.Heartbeat, is EnvironmentControlFrame.McpStdioConfigSync -> continue
                            is EnvironmentControlFrame.AcpBridgeClose -> {
                                assertEquals(bridge.bridgeId, frame.bridgeId)
                                assertEquals(generation, frame.generation)
                                break
                            }
                            else -> fail("Unexpected control frame before AcpBridgeClose: $frame")
                        }
                    }
                    else -> continue
                }
            }
            assertTrue(sawIdentity, "Expected small <512 B outbound lines to use Identity encoding")
            assertTrue(sawZlib, "Expected compressible >=512 B outbound lines to use Zlib encoding")
            assertEquals(lines.joinToString("\n", postfix = "\n"), receivedBytes.toByteArray().decodeToString())
        }
        }
    }
}

/** Independent Redis clients, buses and hub lifetimes; the worker never holds a daemon WS. */
private suspend fun withBridgePeer(
    database: PostgresDatabase,
    block: suspend BridgePeer.() -> Unit,
) = withContext(Dispatchers.IO) {
    val clock = FixtureClock()
    val socketStore = PostgresDeviceTokenStore(database, clock = clock)
    socketStore.upsertEnvironment(FixtureEnv, "ACP fixture", OsPlatform.Linux, "fixture-host")
    val issued = socketStore.createToken("ACP fixture", TokenRole.EnvironmentAgent, FixtureEnv)
    val auth = checkNotNull(socketStore.verifyTokenContext(issued.plaintextToken))
    withIsolatedRedisNamespacesOnHeldSlot(prefix = "acp") { redis, namespaces ->
    openCloudSharedRedis().use { workerRedis ->
    workerRedis.withBorrowedRedis { borrowed ->
    fun replica(client: SharedRedisClient, replicaId: String, store: PostgresDeviceTokenStore) = EnvironmentConnectionHub(
        store,
        config = EnvironmentHubConfig(heartbeatIntervalMillis = 50, deadTimeoutMillis = 10_000),
        clock = clock,
        backendUrlProvider = { "https://backend.invalid" },
        redis = client, bus = client.bus, namespace = namespaces.turnKeyPrefix, replicaId = replicaId,
        agentCliRegistry = AgentCliCredentialRegistry(client, namespaces.turnKeyPrefix, replicaId),
    )
    val hub = replica(redis, "socket", socketStore)
    val worker = replica(borrowed, "worker", PostgresDeviceTokenStore(database, clock = clock))
    try {
    testApplication {
        application {
            install(ServerWebSockets)
            routing {
                webSocket(AgentConnectWebSocketPath) { hub.handleAgentWebSocket(this, auth) }
            }
        }
        createClient { install(ClientWebSockets) }.webSocket(
            urlString = "ws://localhost$AgentConnectWebSocketPath",
        ) {
            withTimeout(30.seconds) {
                send(Frame.Text(EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(
                    EnvironmentControlFrame.AgentHello(
                        TestBusinessProtocolVersion, hub.backendInstanceId, FixtureEnv,
                        "ACP fixture", OsPlatform.Linux, "fixture-host", FixtureKodexHome,
                    ),
                )))
                val welcome = receiveControl<EnvironmentControlFrame.BackendWelcome>()
                hub.environments.first { it.singleOrNull()?.status == EnvironmentStatus.Online }
                worker.refreshEnvironments()
                BridgePeer(this@webSocket, hub, worker, welcome.connectionGeneration, clock).block()
            }
        }
    }
    } finally {
        worker.closeAll()
        hub.closeAll()
    }
    }
    }
    }
}

private class FixtureClock : Clock {
    val millis = AtomicLong(1_000)
    override fun now(): Instant = Instant.fromEpochMilliseconds(millis.get())
}

private class BridgePeer(
    val socket: DefaultClientWebSocketSession,
    val hub: EnvironmentConnectionHub,
    val worker: EnvironmentConnectionHub,
    val generation: ConnectionGeneration,
    val clock: FixtureClock,
) {
    val provider = HubAcpEnvironmentBridgeProvider(CloudEnvironmentRuntimeBridge(initialHub = worker))

    suspend fun send(frame: EnvironmentControlFrame) {
        socket.send(Frame.Text(EnvironmentControlJson.encodeToString(frame)))
    }

    suspend inline fun <reified T : EnvironmentControlFrame> receive(): T = socket.receiveControl<T>()

    suspend fun rpc(bridge: RedisAcpTransport, method: String): JsonObject {
        for (frame in socket.incoming) {
            if (frame !is Frame.Binary) continue
            val decoded = assertIs<AcpBinaryFrameDecodeResult.Valid>(decodeAcpBinaryFrame(frame.data)).frame
            assertEquals(bridge.bridgeId, decoded.bridgeId)
            assertEquals(generation, decoded.generation)
            val bytes = when (decoded.encoding) {
                AcpBinaryEncoding.Identity -> decoded.payload
                AcpBinaryEncoding.Zlib -> decompressBlock(decoded.payload, ZlibFormat.Zlib, MaxChunk)
            }
            val request = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            assertEquals(method, request["method"]?.jsonPrimitive?.content)
            return request
        }
        fail("Socket closed before $method")
    }

    suspend fun openBridge(): RedisAcpTransport = coroutineScope {
        val pending = async { provider.openTransport(FixtureEnv.value, "fixture", emptyList(), null) }
        val request = receive<EnvironmentControlFrame.AcpBridgeOpen>()
        send(EnvironmentControlFrame.AcpBridgeStatePush(generation, request.bridgeId, AcpBridgeState.Ready))
        val (openedGeneration, opened) = pending.await()
        val transport = assertIs<RedisAcpTransport>(opened)
        assertEquals(generation.value, openedGeneration)
        assertEquals(request.bridgeId, transport.bridgeId)
        transport
    }

    // Pace the synthetic WS producer against actual Redis acceptance, not elapsed time.
    // Beyond the first window this cannot advance unless partial lines return credit.
    suspend fun awaitChunks(bridge: RedisAcpTransport, count: Int) {
        val key = "${hub.namespace}:bytes:acp:${bridge.bridgeId}:d2c"
        val commands = hub.redis.connectStrings().async()
        while (true) {
            val values = commands.hmget(key, "seq", "bytes").awaitRedisCancellable()
            assertTrue(bridge.isOpen)
            assertTrue(values[1].value.toInt() <= RedisBoundedByteStream.WindowBytes)
            if (values[0].value.toInt() >= count) return
            delay(1)
        }
    }

    fun buildBinaryChunk(bridge: RedisAcpTransport, bytes: ByteArray): ByteArray {
        val compressed = compressBlockIfBeneficial(bytes, ZlibFormat.Zlib)
        return encodeAcpBinaryFrame(
            generation = generation,
            bridgeId = bridge.bridgeId,
            encoding = if (compressed.compressed) AcpBinaryEncoding.Zlib else AcpBinaryEncoding.Identity,
            payload = compressed.bytes,
        )
    }

    suspend fun chunk(bridge: RedisAcpTransport, bytes: ByteArray) {
        socket.send(Frame.Binary(fin = true, data = buildBinaryChunk(bridge, bytes)))
    }

    suspend fun expectCloseFrame(bridge: RedisAcpTransport) {
        val close = receive<EnvironmentControlFrame.AcpBridgeClose>()
        assertEquals(bridge.bridgeId, close.bridgeId)
        assertEquals(generation, close.generation)
    }

    /** Receipt from the actual hub for a frame sent after the batch on the same FIFO socket. */
    suspend fun barrier() {
        val marker = clock.millis.addAndGet(1L)
        send(EnvironmentControlFrame.Heartbeat(generation, marker))
        hub.environments.first { (it.singleOrNull()?.lastHeartbeatEpochMillis ?: 0L) >= marker }
    }
}

private suspend inline fun <reified T : EnvironmentControlFrame> DefaultClientWebSocketSession.receiveControl(): T {
    for (frame in incoming) {
        if (frame !is Frame.Text) continue
        when (val control = EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(frame.readText())) {
            is T -> return control
            is EnvironmentControlFrame.Heartbeat, is EnvironmentControlFrame.McpStdioConfigSync -> continue
            else -> fail("Expected ${T::class.simpleName}, got ${control::class.simpleName}")
        }
    }
    fail("Socket closed before ${T::class.simpleName}")
}

private suspend fun assertClosed(bridge: RedisAcpTransport, initiator: String, reason: String) {
    bridge.closed.await()
    assertFalse(bridge.isOpen)
    val failure = assertFailsWith<CancellationException> {
        bridge.incomingLines.collect { fail("A closed transport must not deliver queued data") }
    }
    assertDiagnostic(failure.message.orEmpty(), bridge.bridgeId, initiator, reason)
}

private fun assertDiagnostic(text: String, bridgeId: String, initiator: String, reason: String) {
    assertContains(text, "bridgeId=$bridgeId")
    assertContains(text, initiator)
    assertContains(text, reason)
    assertNoSecrets(text)
}

private fun assertNoSecrets(text: String) {
    for (marker in listOf(AuthMarker, StderrMarker, PayloadMarker, encode(PayloadMarker.encodeToByteArray()))) {
        assertFalse(marker in text, "Diagnostic includes a sensitive fixture marker")
    }
}

private class BridgeLogCapture : AppenderBase<ILoggingEvent>() {
    val entries = ConcurrentLinkedQueue<String>()
    override fun append(event: ILoggingEvent) {
        entries += event.formattedMessage + event.throwableProxy?.let(ThrowableProxyUtil::asString).orEmpty()
    }

    fun assertClose(bridgeId: String, initiator: String, reason: String) {
        val entry = entries.single { it.startsWith("ACP bridge closed: bridgeId=$bridgeId ") }
        assertDiagnostic(entry, bridgeId, initiator, reason)
    }

    fun assertNoSecrets() = entries.forEach(::assertNoSecrets)
}

private suspend fun captureBridgeLogs(block: suspend (BridgeLogCapture) -> Unit) {
    val logger = LoggerFactory.getLogger("io.github.stream29.kodex.app.cloudbackend") as Logger
    val capture = BridgeLogCapture().apply { start() }
    logger.addAppender(capture)
    try {
        block(capture)
    } finally {
        logger.detachAppender(capture)
        capture.stop()
    }
}

private fun rpcLine(id: Int, bytesWithNewline: Int): String {
    val prefix = """{"jsonrpc":"2.0","id":$id,"result":"λ"""
    return prefix + "a".repeat(bytesWithNewline - prefix.encodeToByteArray().size - 3) + "\"}"
}

private fun encode(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
