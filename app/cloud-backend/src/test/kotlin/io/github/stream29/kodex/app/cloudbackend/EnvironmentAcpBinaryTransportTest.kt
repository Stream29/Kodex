@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBinaryFrameDecodeResult
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.AgentConnectWebSocketPath
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentStatus
import io.github.stream29.kodex.env.protocol.HandshakeErrorCode
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.env.protocol.decodeAcpBinaryFrame
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.compressBlock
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
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

private class OfflineEnvironmentConnectionStore(
    private val instanceId: BackendInstanceId = BackendInstanceId("offline-acp-backend"),
) : EnvironmentConnectionStore {
    override val ioDispatcher: CoroutineDispatcher = Dispatchers.Default
    private val records = ConcurrentHashMap<EnvironmentId, PersistedEnvironmentRecord>()

    override fun getBackendInstanceId(): BackendInstanceId = instanceId
    override fun listEnvironments(): List<PersistedEnvironmentRecord> = records.values.toList()
    override fun isEnvironmentRevoked(environmentId: EnvironmentId): Boolean = records[environmentId]?.revokedAt != null
    override fun upsertEnvironment(
        environmentId: EnvironmentId,
        displayName: String,
        osPlatform: OsPlatform,
        hostname: String,
    ): PersistedEnvironmentRecord = records.compute(environmentId) { _, existing ->
        PersistedEnvironmentRecord(
            environmentId = environmentId,
            displayName = displayName,
            osPlatform = osPlatform,
            hostname = hostname,
            capabilities = DefaultEnvironmentCapabilities,
            revokedAt = existing?.revokedAt,
            lastHeartbeatAt = existing?.lastHeartbeatAt,
            createdAt = existing?.createdAt ?: Instant.fromEpochMilliseconds(1_000L),
        )
    }!!

    private val next = AtomicLong(0)
    override fun nextConnectionGeneration(environmentId: EnvironmentId) = ConnectionGeneration(next.incrementAndGet())
    override fun isCurrentGeneration(environmentId: EnvironmentId, generation: ConnectionGeneration) =
        generation.value == next.get()
    override fun updateEnvironmentHeartbeat(environmentId: EnvironmentId, heartbeatAt: Instant, generation: ConnectionGeneration): Boolean {
        if (!isCurrentGeneration(environmentId, generation)) return false
        records.computeIfPresent(environmentId) { _, existing -> existing.copy(lastHeartbeatAt = heartbeatAt) }
        return true
    }

    override fun revokeEnvironmentAndCollectTokenIds(environmentId: EnvironmentId): Pair<Boolean, List<String>> =
        false to emptyList()

    override fun renameEnvironment(environmentId: EnvironmentId, displayName: String): PersistedEnvironmentRecord? =
        records.computeIfPresent(environmentId) { _, existing -> existing.copy(displayName = displayName) }

    override fun isTokenActive(tokenId: String): Boolean = true
}

private class OfflineClock : Clock {
    val millis = AtomicLong(10_000L)
    override fun now(): Instant = Instant.fromEpochMilliseconds(millis.get())
}

private fun deterministicIncompressibleLine(minUtf8Bytes: Int): String {
    var state = 0x1234_5678_9ABC_DEF1L
    fun nextWord(): Long {
        state = state * 6364136223846793005L + 1442695040888963407L
        return (state ushr 33) and 0x7FFF_FFFFL
    }
    val sb = StringBuilder()
    var bytes = 0
    while (bytes < minUtf8Bytes) {
        val kind = (nextWord() % 10L).toInt()
        val cp = when {
            kind < 5 -> {
                val ascii = 1 + (nextWord() % 127L).toInt()
                if (ascii == 10 || ascii == 13) 0x7E else ascii
            }
            kind < 7 -> 0x0080 + (nextWord() % (0x0800 - 0x0080).toLong()).toInt()
            kind < 9 -> 0x0800 + (nextWord() % (0xD800 - 0x0800).toLong()).toInt()
            else -> 0x10000 + (nextWord() % (0x110000 - 0x10000).toLong()).toInt()
        }
        val chunk = String(Character.toChars(cp))
        sb.append(chunk)
        bytes += chunk.encodeToByteArray().size
    }
    return sb.toString()
}

private suspend inline fun <reified T : EnvironmentControlFrame> DefaultClientWebSocketSession.nextOfflineControl(): T {
    for (frame in incoming) {
        if (frame !is Frame.Text) continue
        when (val decoded = EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(frame.readText())) {
            is T -> return decoded
            is EnvironmentControlFrame.Heartbeat, is EnvironmentControlFrame.McpStdioConfigSync -> continue
            else -> fail("Expected ${T::class.simpleName}, got ${decoded::class.simpleName}")
        }
    }
    fail("Socket closed before ${T::class.simpleName}")
}

private suspend fun withBinaryHub(block: suspend (EnvironmentConnectionHub) -> Unit) {
    withIsolatedRedisNamespaces(prefix = "acpbin") { redis, namespaces ->
        val namespace = namespaces.turnKeyPrefix
        val hub = EnvironmentConnectionHub(
            tokenStore = OfflineEnvironmentConnectionStore(),
            config = EnvironmentHubConfig(heartbeatIntervalMillis = 100L, deadTimeoutMillis = 10_000L),
            clock = OfflineClock(),
            redis = redis, bus = redis.bus, namespace = namespace, replicaId = "binary",
            agentCliRegistry = AgentCliCredentialRegistry(redis, namespace, "binary"),
        )
        try {
            block(hub)
        } finally {
            hub.closeAll()
        }
    }
}

val environmentAcpBinaryTransportTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("bidirectional binary ACP supports threshold compression, incompressible fallback, fragmented frames with Ping/Pong, and fault isolation") {
        val envId = EnvironmentId("env-offline-acp-bin")
        val auth = AuthenticatedTokenContext("tok-offline", TokenRole.EnvironmentAgent, envId)
        withBinaryHub { hub ->
        val provider = HubAcpEnvironmentBridgeProvider(CloudEnvironmentRuntimeBridge(initialHub = hub))

        testApplication {
            application {
                install(ServerWebSockets)
                routing {
                    webSocket(AgentConnectWebSocketPath) { hub.handleAgentWebSocket(this, auth) }
                }
            }
            createClient { install(ClientWebSockets) }.webSocket("ws://localhost$AgentConnectWebSocketPath") {
                withTimeout(20.seconds) {
                    send(Frame.Text(EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(
                        EnvironmentControlFrame.AgentHello(
                            TestBusinessProtocolVersion, hub.backendInstanceId, envId,
                            "Offline ACP", OsPlatform.Linux, "offline-host", FixtureKodexHome,
                        ),
                    )))
                    val welcome = nextOfflineControl<EnvironmentControlFrame.BackendWelcome>()
                    val gen = welcome.connectionGeneration
                    hub.environments.first { it.any { d -> d.environmentId == envId && d.status == EnvironmentStatus.Online } }

                    suspend fun open(): RedisAcpTransport = coroutineScope {
                        val pending = async { provider.openTransport(envId.value, "fixture", emptyList(), null) }
                        val open = nextOfflineControl<EnvironmentControlFrame.AcpBridgeOpen>()
                        send(Frame.Text(EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(
                            EnvironmentControlFrame.AcpBridgeStatePush(gen, open.bridgeId, AcpBridgeState.Ready),
                        )))
                        assertIs<RedisAcpTransport>(pending.await().second)
                    }

                    val healthy = open()

                    // 1. Outbound encoding policy: < 512 B Identity, >= 512 B compressible Zlib, >= 512 B incompressible Identity fallback.
                    val smallLine = """{"id":1}"""
                    val compressibleLine = """{"id":2,"data":"${"abcd1234".repeat(128)}"}"""
                    val incompressibleLine = deterministicIncompressibleLine(512)
                    healthy.sendLine(smallLine)
                    healthy.sendLine(compressibleLine)
                    healthy.sendLine(incompressibleLine)

                    suspend fun nextBinaryFrame(): Pair<AcpBinaryEncoding, ByteArray> {
                        while (true) {
                            when (val raw = incoming.receive()) {
                                is Frame.Binary -> {
                                    val valid = assertIs<AcpBinaryFrameDecodeResult.Valid>(decodeAcpBinaryFrame(raw.data))
                                    assertEquals(gen, valid.frame.generation)
                                    assertEquals(healthy.bridgeId, valid.frame.bridgeId)
                                    val plain = when (valid.frame.encoding) {
                                        AcpBinaryEncoding.Identity -> valid.frame.payload
                                        AcpBinaryEncoding.Zlib -> decompressBlock(valid.frame.payload, ZlibFormat.Zlib, AcpStreamMaxChunkBytes)
                                    }
                                    return valid.frame.encoding to plain
                                }
                                else -> continue
                            }
                        }
                    }

                    val (enc1, out1) = nextBinaryFrame()
                    assertEquals(AcpBinaryEncoding.Identity, enc1)
                    assertEquals("$smallLine\n", out1.decodeToString())

                    val (enc2, out2) = nextBinaryFrame()
                    assertEquals(AcpBinaryEncoding.Zlib, enc2)
                    assertEquals("$compressibleLine\n", out2.decodeToString())

                    val (enc3, out3) = nextBinaryFrame()
                    assertEquals(AcpBinaryEncoding.Identity, enc3)
                    assertEquals("$incompressibleLine\n", out3.decodeToString())

                    // 2. Inbound fragmented binary frame split across header, bridgeId, and payload with interleaved Ping/Pong,
                    //    plus UTF-8 split across chunks and multiple lines in one chunk.
                    val multiLine = "line-α\nline-β\n".encodeToByteArray()
                    val wireFrag = encodeAcpBinaryFrame(gen, healthy.bridgeId, AcpBinaryEncoding.Identity, multiLine)
                    send(Frame.Binary(fin = false, data = wireFrag.copyOfRange(0, 6)))
                    send(Frame.Ping("p1".encodeToByteArray()))
                    send(Frame.Binary(fin = false, data = wireFrag.copyOfRange(6, 22)))
                    send(Frame.Pong("p2".encodeToByteArray()))
                    send(Frame.Binary(fin = true, data = wireFrag.copyOfRange(22, wireFrag.size)))

                    val utf8Rune = "世界".encodeToByteArray()
                    val part1 = "part-".encodeToByteArray() + utf8Rune.copyOfRange(0, 2)
                    val part2 = utf8Rune.copyOfRange(2, utf8Rune.size) + "\n".encodeToByteArray()
                    send(Frame.Binary(fin = true, data = encodeAcpBinaryFrame(gen, healthy.bridgeId, AcpBinaryEncoding.Identity, part1)))
                    send(Frame.Binary(fin = true, data = encodeAcpBinaryFrame(gen, healthy.bridgeId, AcpBinaryEncoding.Identity, part2)))

                    val lines = healthy.incomingLines.take(3).toList()
                    assertEquals(listOf("line-α", "line-β", "part-世界"), lines)
                    val healthyClose = nextOfflineControl<EnvironmentControlFrame.AcpBridgeClose>()
                    assertEquals(healthy.bridgeId, healthyClose.bridgeId)

                    // 3. Reopen healthy bridge + test victim bridge fault isolation on truncated/trailing/concatenated zlib and oversized fragments.
                    val sibling = open()
                    val validZlib = compressBlock("victim-data\n".encodeToByteArray(), ZlibFormat.Zlib)
                    val faultFrames = listOf(
                        // Truncated zlib
                        { id: String -> encodeAcpBinaryFrame(gen, id, AcpBinaryEncoding.Zlib, validZlib.copyOf(validZlib.size - 3)) },
                        // Trailing byte after zlib
                        { id: String -> encodeAcpBinaryFrame(gen, id, AcpBinaryEncoding.Zlib, validZlib + byteArrayOf(0x00)) },
                        // Concatenated zlib streams
                        { id: String -> encodeAcpBinaryFrame(gen, id, AcpBinaryEncoding.Zlib, validZlib + validZlib) },
                    )
                    for (builder in faultFrames) {
                        val victim = open()
                        send(Frame.Binary(fin = true, data = builder(victim.bridgeId)))
                        val close = nextOfflineControl<EnvironmentControlFrame.AcpBridgeClose>()
                        assertEquals(victim.bridgeId, close.bridgeId)
                        victim.closed.await()
                        assertFalse(victim.isOpen)
                    }

                    // Oversized fragmented message targeting victim closes ONLY victim.
                    val fragVictim = open()
                    val victimPrefix = encodeAcpBinaryFrame(gen, fragVictim.bridgeId, AcpBinaryEncoding.Identity, byteArrayOf(0x41))
                    val headerLen = 18 + fragVictim.bridgeId.encodeToByteArray().size
                    send(Frame.Binary(fin = false, data = victimPrefix.copyOf(headerLen)))
                    send(Frame.Binary(fin = false, data = ByteArray(40_000) { 0x41 }))
                    send(Frame.Binary(fin = true, data = ByteArray(40_000) { 0x42 }))
                    val fragClose = nextOfflineControl<EnvironmentControlFrame.AcpBridgeClose>()
                    assertEquals(fragVictim.bridgeId, fragClose.bridgeId)
                    fragVictim.closed.await()
                    assertFalse(fragVictim.isOpen)

                    // Sibling bridge & heartbeats remained completely healthy throughout.
                    assertTrue(sibling.isOpen)
                    val siblingLine = """{"sibling":"ok"}"""
                    send(Frame.Binary(fin = true, data = encodeAcpBinaryFrame(gen, sibling.bridgeId, AcpBinaryEncoding.Identity, "$siblingLine\n".encodeToByteArray())))
                    assertEquals(siblingLine, sibling.incomingLines.first())
                }
            }
        }
        }
    }

    test("version handshake rejects mismatched daemon before entering binary data state") {
        val envId = EnvironmentId("env-offline-version")
        val auth = AuthenticatedTokenContext("tok-ver", TokenRole.EnvironmentAgent, envId)
        withBinaryHub { hub ->
        testApplication {
            application {
                install(ServerWebSockets)
                routing {
                    webSocket(AgentConnectWebSocketPath) { hub.handleAgentWebSocket(this, auth) }
                }
            }
            // Old daemon protocol version -> UNSUPPORTED_PROTOCOL rejection immediately.
            createClient { install(ClientWebSockets) }.webSocket("ws://localhost$AgentConnectWebSocketPath") {
                send(Frame.Text(EnvironmentControlJson.encodeToString<EnvironmentControlFrame>(
                    EnvironmentControlFrame.AgentHello(
                        protocolVersion = "0.0.1-legacy",
                        expectedBackendInstanceId = hub.backendInstanceId,
                        environmentId = envId,
                        displayName = "Legacy",
                        osPlatform = OsPlatform.Linux,
                        hostname = "legacy-host",
                        kodexHome = FixtureKodexHome,
                    ),
                )))
                val rejected = nextOfflineControl<EnvironmentControlFrame.HandshakeRejected>()
                assertEquals(HandshakeErrorCode.UNSUPPORTED_PROTOCOL, rejected.code)
                assertEquals(null, hub.activeGeneration(envId))
            }

            // Premature binary frame before AgentHello -> INVALID_HELLO rejection.
            createClient { install(ClientWebSockets) }.webSocket("ws://localhost$AgentConnectWebSocketPath") {
                send(Frame.Binary(fin = true, data = encodeAcpBinaryFrame(ConnectionGeneration(1L), "b1", AcpBinaryEncoding.Identity, byteArrayOf(0x0A))))
                val rejected = nextOfflineControl<EnvironmentControlFrame.HandshakeRejected>()
                assertEquals(HandshakeErrorCode.INVALID_HELLO, rejected.code)
                assertEquals(null, hub.activeGeneration(envId))
            }
        }
        }
    }
}
