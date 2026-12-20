@file:OptIn(kotlin.time.ExperimentalTime::class)

package io.github.stream29.kodex.app.cloudbackend

import de.infix.testBalloon.framework.core.TestConfig
import de.infix.testBalloon.framework.core.disable
import de.infix.testBalloon.framework.core.testScope
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.agentstorage.cleanmodels.AgentId
import io.github.stream29.kodex.app.backend.persistence.CloudByteStreams
import io.github.stream29.kodex.app.backend.persistence.RedisAcpBridges
import io.github.stream29.kodex.app.backend.persistence.RedisAgentCliCredentialStore
import io.github.stream29.kodex.app.backend.persistence.RedisEnvironmentCommandStore
import io.github.stream29.kodex.app.backend.persistence.RedisEnvironmentOwnerDirectory
import io.github.stream29.kodex.auth.AgentCliCredentialRegistry
import io.github.stream29.kodex.backend.http.IpAttemptLimiter
import io.github.stream29.kodex.env.protocol.AcpBinaryEncoding
import io.github.stream29.kodex.env.protocol.AcpBridgeState
import io.github.stream29.kodex.env.protocol.AcpStreamCreditWindowChunks
import io.github.stream29.kodex.env.protocol.AcpStreamMaxChunkBytes
import io.github.stream29.kodex.env.protocol.AcpStreamMaxLineBytes
import io.github.stream29.kodex.env.protocol.AuthenticatedTokenContext
import io.github.stream29.kodex.env.protocol.BackendInstanceId
import io.github.stream29.kodex.env.protocol.ConnectionGeneration
import io.github.stream29.kodex.env.protocol.EnvironmentCallOutcome
import io.github.stream29.kodex.env.protocol.EnvironmentControlFrame
import io.github.stream29.kodex.env.protocol.EnvironmentControlJson
import io.github.stream29.kodex.env.protocol.EnvironmentId
import io.github.stream29.kodex.env.protocol.EnvironmentOperation
import io.github.stream29.kodex.env.protocol.EnvironmentOperationResult
import io.github.stream29.kodex.env.protocol.OsPlatform
import io.github.stream29.kodex.env.protocol.RemoteCallState
import io.github.stream29.kodex.env.protocol.TokenRole
import io.github.stream29.kodex.env.protocol.encodeAcpBinaryFrame
import io.github.stream29.kodex.environment.host.EnvironmentAuthPort
import io.github.stream29.kodex.environment.host.EnvironmentChannel
import io.github.stream29.kodex.environment.host.EnvironmentClose
import io.github.stream29.kodex.environment.host.EnvironmentDiagnostics
import io.github.stream29.kodex.environment.host.EnvironmentEnvInjector
import io.github.stream29.kodex.environment.host.EnvironmentFrame
import io.github.stream29.kodex.environment.host.EnvironmentFrameSession
import io.github.stream29.kodex.environment.host.EnvironmentHubConfig
import io.github.stream29.kodex.environment.host.EnvironmentStore
import io.github.stream29.kodex.environment.host.InjectedEnvironment
import io.github.stream29.kodex.environment.host.OnEnvironmentRevoked
import io.github.stream29.kodex.environment.host.OnShellsDiscovered
import io.github.stream29.kodex.environment.host.PersistedEnvironmentRecord
import io.github.stream29.kodex.environment.host.StoredEnvironmentEnrollment
import io.github.stream29.kodex.environment.host.runAgentWebSocketSession
import io.github.stream29.kodex.utils.redis.RedisBoundedByteStream
import io.github.stream29.kodex.utils.redis.RedisConnectionConfig
import io.github.stream29.kodex.utils.redis.SharedRedisClient
import io.github.stream29.kodex.utils.redis.awaitRedisCancellable
import io.github.stream29.kodex.utils.zlib.ZlibFormat
import io.github.stream29.kodex.utils.zlib.compressBlockIfBeneficialSuspending
import io.lettuce.core.RedisURI
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

private val acpCreditTestRedisUrl = System.getenv("KODEX_TEST_REDIS_URL")?.takeIf { it.isNotBlank() }

private const val TestProtocolVersion = "0.17.0-test"

private class InMemoryEnvironmentStore : EnvironmentStore {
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
            records[environmentId]?.let {
                val renamed = it.copy(displayName = displayName)
                records[environmentId] = renamed
                renamed
            }
        }
}

private class InMemoryEnvironmentAuthPort(
    override val backendInstanceId: BackendInstanceId = BackendInstanceId("backend-credit-test"),
) : EnvironmentAuthPort {
    override fun isTokenActive(tokenId: String): Boolean = true
    override suspend fun issueEnrollment(token: String, enrollment: StoredEnvironmentEnrollment, ttl: Duration) = Unit
    override suspend fun consumeEnrollment(token: String): StoredEnvironmentEnrollment? = null
    override suspend fun issueDeviceTokens(environmentId: EnvironmentId, displayName: String): Pair<String, String> =
        "agent-tok" to "client-tok"
}

private class InMemoryEnvironmentInjector(
    private val agentCliRegistry: AgentCliCredentialRegistry,
) : EnvironmentEnvInjector {
    override suspend fun inject(
        environmentId: EnvironmentId,
        operation: EnvironmentOperation.SpawnTerminal,
        agentId: AgentId,
        invocationId: String?,
    ): InjectedEnvironment = InjectedEnvironment("cred-term", emptyMap())

    override suspend fun revokeCredential(credentialId: String) {
        agentCliRegistry.revokeByCredentialId(credentialId)
    }

    override suspend fun revokeByEnvironment(environmentId: EnvironmentId, generation: ConnectionGeneration?) {
        agentCliRegistry.revokeByEnvironment(environmentId.value, generation?.value)
    }
}

private class InMemoryFrameChannelPair {
    private val agentToBackend = Channel<EnvironmentFrame>(256)
    private val backendToAgent = Channel<EnvironmentFrame>(256)
    private val closeReason = CompletableDeferred<EnvironmentClose?>()

    val backendSession: EnvironmentFrameSession = object : EnvironmentFrameSession {
        override suspend fun receive(): EnvironmentFrame? = agentToBackend.receiveCatching().getOrNull()

        override suspend fun send(frame: EnvironmentFrame) {
            backendToAgent.send(frame)
        }

        override suspend fun sendControl(frame: EnvironmentControlFrame) {
            val encoded = EnvironmentControlJson
                .encodeToString(EnvironmentControlFrame.serializer(), frame)
                .encodeToByteArray()
            backendToAgent.send(EnvironmentFrame.Text(fin = true, data = encoded))
        }

        override suspend fun awaitClose(): EnvironmentClose? = closeReason.await()

        override suspend fun close(reason: EnvironmentClose) {
            closeReason.complete(reason)
            agentToBackend.close()
            backendToAgent.close()
        }
    }

    suspend fun sendControlFromAgent(frame: EnvironmentControlFrame) {
        val encoded = EnvironmentControlJson
            .encodeToString(EnvironmentControlFrame.serializer(), frame)
            .encodeToByteArray()
        agentToBackend.send(EnvironmentFrame.Text(fin = true, data = encoded))
    }

    suspend fun sendAcpChunkFromAgent(
        generation: ConnectionGeneration,
        bridgeId: String,
        rawChunk: ByteArray,
    ) {
        val encoded = compressBlockIfBeneficialSuspending(rawChunk, ZlibFormat.Zlib)
        val encoding = if (encoded.compressed) AcpBinaryEncoding.Zlib else AcpBinaryEncoding.Identity
        val wire = encodeAcpBinaryFrame(generation, bridgeId, encoding, encoded.bytes)
        agentToBackend.send(EnvironmentFrame.Binary(fin = true, data = wire))
    }

    suspend fun receiveOnAgent(): EnvironmentFrame? = backendToAgent.receiveCatching().getOrNull()

    fun closeFromAgent(code: Short = 1000, message: String = "agent closed") {
        closeReason.complete(EnvironmentClose(code, message))
        agentToBackend.close()
        backendToAgent.close()
    }
}

private class TestCreditWindow(
    private val windowChunks: Int = AcpStreamCreditWindowChunks,
) {
    private val lock = Mutex()
    private val wakeup = Channel<Unit>(Channel.CONFLATED)
    private var sentChunks: Long = 0L
    private var ackedChunks: Long = 0L
    private var closed: Boolean = false
    val maxInFlightChunks = AtomicLong(0L)
    val maxInFlightBytes = AtomicLong(0L)
    private val inFlightSizes = ArrayDeque<Int>()
    private var currentInFlightBytes: Long = 0L

    suspend fun recordAck(acked: Long) {
        if (acked <= 0L) return
        val advanced = lock.withLock {
            if (closed || acked <= ackedChunks) return@withLock false
            val delta = (acked - ackedChunks).toInt()
            repeat(minOf(delta, inFlightSizes.size)) {
                currentInFlightBytes -= inFlightSizes.removeFirst().toLong()
            }
            ackedChunks = acked
            true
        }
        if (advanced) wakeup.trySend(Unit)
    }

    suspend fun awaitAndConsumePermit(chunkBytes: Int): Boolean {
        while (true) {
            currentCoroutineContext().ensureActive()
            val outcome = lock.withLock {
                when {
                    closed -> -1
                    sentChunks - ackedChunks < windowChunks.toLong() -> {
                        sentChunks += 1L
                        inFlightSizes.addLast(chunkBytes)
                        currentInFlightBytes += chunkBytes.toLong()
                        val inFlight = sentChunks - ackedChunks
                        maxInFlightChunks.accumulateAndGet(inFlight, ::maxOf)
                        maxInFlightBytes.accumulateAndGet(currentInFlightBytes, ::maxOf)
                        1
                    }
                    else -> 0
                }
            }
            when (outcome) {
                1 -> return true
                -1 -> return false
            }
            if (wakeup.receiveCatching().isClosed) return false
        }
    }

    suspend fun close() {
        lock.withLock { closed = true }
        wakeup.close()
    }
}

private data class BridgeScript(
    val chunks: List<ByteArray>,
    val enforceCredit: Boolean = true,
    val exitCode: Int? = 0,
    val exitMessage: String? = null,
    val waitBeforeStreaming: CompletableDeferred<Unit>? = null,
    val holdExitUntil: CompletableDeferred<Unit>? = null,
)

private class BridgeScriptRecord(
    val bridgeId: String,
    val issuedToken: String?,
    val creditWindow: TestCreditWindow,
    val closedByBackend: CompletableDeferred<Unit> = CompletableDeferred(),
    val sixtyFourSent: CompletableDeferred<Unit> = CompletableDeferred(),
)

private class ProtocolTestDaemon(
    private val scope: CoroutineScope,
    private val envId: EnvironmentId,
    private val backendId: BackendInstanceId,
    private val pair: InMemoryFrameChannelPair,
    private val scriptProvider: (EnvironmentControlFrame.AcpBridgeOpen) -> BridgeScript,
) {
    val activeGeneration = CompletableDeferred<ConnectionGeneration>()
    val heartbeatsReceived = AtomicInteger(0)
    val bridgesByCommand = ConcurrentHashMap<String, BridgeScriptRecord>()
    private val windowsByBridge = ConcurrentHashMap<String, TestCreditWindow>()
    private val closedByBackendByBridge = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val sendMutex = Mutex()
    private val jobs = CopyOnWriteArrayList<Job>()
    private var readerJob: Job? = null

    suspend fun sendControl(frame: EnvironmentControlFrame) {
        sendMutex.withLock { pair.sendControlFromAgent(frame) }
    }

    suspend fun sendChunk(generation: ConnectionGeneration, bridgeId: String, rawChunk: ByteArray) {
        sendMutex.withLock { pair.sendAcpChunkFromAgent(generation, bridgeId, rawChunk) }
    }

    fun start() {
        readerJob = scope.launch {
            sendControl(
                EnvironmentControlFrame.AgentHello(
                    protocolVersion = TestProtocolVersion,
                    expectedBackendInstanceId = backendId,
                    environmentId = envId,
                    displayName = "Credit Test Env",
                    osPlatform = OsPlatform.Linux,
                    hostname = "credit-test.local",
                    kodexHome = "/tmp/kodex-credit-test",
                ),
            )
            val welcomeFrame = pair.receiveOnAgent() as? EnvironmentFrame.Text
                ?: error("Expected BackendWelcome text frame")
            val welcome = EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(
                welcomeFrame.data.decodeToString(),
            ) as EnvironmentControlFrame.BackendWelcome
            val gen = welcome.connectionGeneration
            activeGeneration.complete(gen)

            while (true) {
                val raw = pair.receiveOnAgent() ?: break
                if (raw !is EnvironmentFrame.Text) continue
                val frame = EnvironmentControlJson.decodeFromString<EnvironmentControlFrame>(raw.data.decodeToString())
                when (frame) {
                    is EnvironmentControlFrame.Heartbeat -> {
                        heartbeatsReceived.incrementAndGet()
                        sendControl(EnvironmentControlFrame.Heartbeat(gen, Clock.System.now().toEpochMilliseconds()))
                    }
                    is EnvironmentControlFrame.DispatchCall -> {
                        val outcome = EnvironmentCallOutcome.Succeeded(
                            EnvironmentOperationResult.ShellsProbed(emptyList(), "sh"),
                        )
                        sendControl(EnvironmentControlFrame.CallResult(frame.callId, gen, outcome))
                    }
                    is EnvironmentControlFrame.AcpBridgeAck -> {
                        if (frame.generation == gen) {
                            windowsByBridge[frame.bridgeId]?.recordAck(frame.ackedChunks)
                        }
                    }
                    is EnvironmentControlFrame.AcpBridgeClose -> {
                        if (frame.generation == gen) {
                            closedByBackendByBridge[frame.bridgeId]?.complete(Unit)
                            windowsByBridge.remove(frame.bridgeId)?.close()
                        }
                    }
                    is EnvironmentControlFrame.AcpBridgeOpen -> {
                        val script = scriptProvider(frame)
                        val window = TestCreditWindow()
                        val record = BridgeScriptRecord(
                            bridgeId = frame.bridgeId,
                            issuedToken = frame.environment["KODEX_BACKEND_TOKEN"]?.takeIf(String::isNotBlank),
                            creditWindow = window,
                        )
                        windowsByBridge[frame.bridgeId] = window
                        closedByBackendByBridge[frame.bridgeId] = record.closedByBackend
                        bridgesByCommand[frame.command] = record
                        val bridgeJob = scope.launch {
                            try {
                                sendControl(
                                    EnvironmentControlFrame.AcpBridgeStatePush(gen, frame.bridgeId, AcpBridgeState.Ready),
                                )
                                script.waitBeforeStreaming?.await()
                                var sent = 0
                                for (chunk in script.chunks) {
                                    if (script.enforceCredit) {
                                        if (!window.awaitAndConsumePermit(chunk.size)) return@launch
                                    }
                                    sendChunk(gen, frame.bridgeId, chunk)
                                    sent++
                                    if (sent == AcpStreamCreditWindowChunks) {
                                        record.sixtyFourSent.complete(Unit)
                                    }
                                }
                                script.holdExitUntil?.await()
                                if (!record.closedByBackend.isCompleted) {
                                    sendControl(
                                        EnvironmentControlFrame.AcpBridgeStatePush(
                                            gen,
                                            frame.bridgeId,
                                            AcpBridgeState.Exited(script.exitCode, script.exitMessage),
                                        ),
                                    )
                                }
                            } catch (_: CancellationException) {
                                // Bridge cancelled on close/disconnect.
                            } catch (_: Exception) {
                                // Channel closed during teardown.
                            } finally {
                                windowsByBridge.remove(frame.bridgeId, window)
                                window.close()
                            }
                        }
                        jobs += bridgeJob
                    }
                    else -> Unit
                }
            }
        }
    }

    suspend fun stop() {
        pair.closeFromAgent()
        windowsByBridge.values.forEach { it.close() }
        jobs.forEach { it.cancel() }
        readerJob?.cancelAndJoin()
    }
}

private class PauseablePubSubProxy(
    redisUriString: String,
) : AutoCloseable {
    private val upstream = RedisURI.create(redisUriString)
    private val listener = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
    private val closed = AtomicBoolean(false)
    private val accepted = AtomicInteger(0)
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val threads = CopyOnWriteArrayList<Thread>()
    val pausePubSubInbound = AtomicBoolean(false)

    val proxyRedisUrl: String = RedisURI.create(redisUriString).apply {
        host = "127.0.0.1"
        port = listener.localPort
    }.toURI().toString()

    init {
        val acceptThread = Thread({
            while (!closed.get()) {
                val local = try {
                    listener.accept()
                } catch (_: SocketException) {
                    break
                } catch (_: IOException) {
                    break
                }
                val connNumber = accepted.incrementAndGet()
                val remote = try {
                    Socket(upstream.host, upstream.port)
                } catch (_: IOException) {
                    runCatching { local.close() }
                    continue
                }
                sockets += local
                sockets += remote
                spawnPipe(local, remote, pauseOnFlag = false)
                // Connections #1 and #2 are warmed up as strings and bytes; connection #3 is PubSub.
                spawnPipe(remote, local, pauseOnFlag = connNumber >= 3)
            }
        }, "test-redis-pubsub-proxy-accept").apply { isDaemon = true }
        threads += acceptThread
        acceptThread.start()
    }

    private fun spawnPipe(from: Socket, to: Socket, pauseOnFlag: Boolean) {
        val thread = Thread({
            val buf = ByteArray(8192)
            try {
                val input = from.getInputStream()
                val output = to.getOutputStream()
                while (!closed.get()) {
                    while (pauseOnFlag && pausePubSubInbound.get() && !closed.get()) {
                        Thread.sleep(20L)
                    }
                    val read = input.read(buf)
                    if (read <= 0) break
                    while (pauseOnFlag && pausePubSubInbound.get() && !closed.get()) {
                        Thread.sleep(20L)
                    }
                    output.write(buf, 0, read)
                    output.flush()
                }
            } catch (_: Exception) {
                // Socket closed during shutdown.
            } finally {
                runCatching { from.close() }
                runCatching { to.close() }
            }
        }, "test-redis-pubsub-proxy-pipe").apply { isDaemon = true }
        threads += thread
        thread.start()
    }

    override fun close() {
        closed.set(true)
        pausePubSubInbound.set(false)
        runCatching { listener.close() }
        sockets.forEach { runCatching { it.close() } }
        threads.forEach { it.interrupt() }
    }
}

private class RedisAcpHarness(
    val namespace: String,
    val envId: EnvironmentId,
    val backendId: BackendInstanceId,
    val workerRedis: SharedRedisClient,
    val agentCliRegistry: AgentCliCredentialRegistry,
    val channel: EnvironmentChannel,
    val workerBridges: RedisAcpBridges,
    private val runtimeScope: CoroutineScope,
) {
    fun connectDaemon(
        scriptProvider: (EnvironmentControlFrame.AcpBridgeOpen) -> BridgeScript,
    ): Pair<ProtocolTestDaemon, Job> {
        val pair = InMemoryFrameChannelPair()
        val tokenContext = AuthenticatedTokenContext(
            tokenId = "agent-token-${UUID.randomUUID()}",
            role = TokenRole.EnvironmentAgent,
            boundEnvironmentId = envId,
        )
        val serverJob = runtimeScope.launch {
            channel.runAgentWebSocketSession(pair.backendSession, tokenContext, TestProtocolVersion)
        }
        val daemon = ProtocolTestDaemon(runtimeScope, envId, backendId, pair, scriptProvider)
        daemon.start()
        return daemon to serverJob
    }

    suspend fun close() {
        channel.closeAll()
        runtimeScope.cancel()
    }
}

private suspend fun withRedisAcpHarness(
    wsRedisUrl: String = checkNotNull(acpCreditTestRedisUrl),
    workerRedisUrl: String = checkNotNull(acpCreditTestRedisUrl),
    hubConfig: EnvironmentHubConfig = EnvironmentHubConfig(
        heartbeatIntervalMillis = 150L,
        deadTimeoutMillis = 5_000L,
    ),
    block: suspend (RedisAcpHarness) -> Unit,
) {
    val namespace = "test:acp-credit:${UUID.randomUUID()}"
    val envId = EnvironmentId("env-credit-1")
    val backendId = BackendInstanceId("backend-credit-1")
    SharedRedisClient.open(RedisConnectionConfig(workerRedisUrl)).use { workerRedis ->
        SharedRedisClient.open(RedisConnectionConfig(wsRedisUrl)).use { wsRedis ->
            // Warm up strings and bytes connections before any Pub/Sub subscription so proxies see Pub/Sub as conn #3.
            assertEquals("PONG", wsRedis.connectStrings().async().ping().awaitRedisCancellable())
            assertEquals("PONG", wsRedis.connectBytes().async().ping().awaitRedisCancellable())

            val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val wsOwners = RedisEnvironmentOwnerDirectory(wsRedis.bus, wsRedis, namespace, hubConfig.deadTimeoutMillis)
            val workerOwners = RedisEnvironmentOwnerDirectory(workerRedis.bus, workerRedis, namespace, hubConfig.deadTimeoutMillis)
            val credentialRegistry = AgentCliCredentialRegistry(
                store = RedisAgentCliCredentialStore(wsRedis, namespace),
                replicaId = "ws-replica",
            )
            val envStore = InMemoryEnvironmentStore()
            val authPort = InMemoryEnvironmentAuthPort(backendId)
            val injector = InMemoryEnvironmentInjector(credentialRegistry)
            val stateLock = Any()

            lateinit var channel: EnvironmentChannel
            lateinit var wsBridges: RedisAcpBridges
            wsBridges = RedisAcpBridges(
                channel = { channel },
                owners = wsOwners,
                agentCliRegistry = credentialRegistry,
                scope = runtimeScope,
                redis = wsRedis,
                bus = wsRedis.bus,
                namespace = namespace,
                replicaId = "ws-replica",
            )
            val workerBridges = RedisAcpBridges(
                channel = { channel },
                owners = workerOwners,
                agentCliRegistry = credentialRegistry,
                scope = runtimeScope,
                redis = workerRedis,
                bus = workerRedis.bus,
                namespace = namespace,
                replicaId = "worker-replica",
            )
            channel = EnvironmentChannel(
                stateLock = stateLock,
                onStdioConnected = { _, _, _ -> },
                onStdioDisconnected = { },
                onStdioState = { _, _ -> },
                admitStdio = { _, _, _ -> true },
                store = envStore,
                auth = authPort,
                injector = injector,
                onShellsDiscovered = OnShellsDiscovered { _, _, _ -> },
                onRevoked = OnEnvironmentRevoked { false to emptyList() },
                owners = wsOwners,
                commands = RedisEnvironmentCommandStore(wsRedis, wsOwners, namespace),
                replicaId = "ws-replica",
                config = hubConfig,
                clock = Clock.System,
                openAcp = { live, req -> wsBridges.openLocal(live, req) },
                diagnostics = object : EnvironmentDiagnostics {
                    override fun forLog(failure: Throwable) = failure
                    override fun describe(failure: Throwable) = failure.message ?: failure::class.simpleName.orEmpty()
                },
                streams = CloudByteStreams(RedisBoundedByteStream(wsRedis, wsRedis.bus, namespace, "ws-replica")),
                rateLimiter = IpAttemptLimiter { true },
                newEnrollmentToken = { "enr-${UUID.randomUUID()}" },
            )

            val harness = RedisAcpHarness(
                namespace = namespace,
                envId = envId,
                backendId = backendId,
                workerRedis = workerRedis,
                agentCliRegistry = credentialRegistry,
                channel = channel,
                workerBridges = workerBridges,
                runtimeScope = runtimeScope,
            )
            try {
                block(harness)
            } finally {
                harness.close()
                val commands = workerRedis.connectStrings().async()
                val keys = commands.keys("$namespace:*").awaitRedisCancellable()
                if (keys.isNotEmpty()) commands.del(*keys.toTypedArray()).awaitRedisCancellable()
            }
        }
    }
}

val redisAcpBridgeCreditFlowTest by testSuite(
    testConfig = if (acpCreditTestRedisUrl == null) TestConfig.disable() else TestConfig.testScope(isEnabled = false),
) {
    test("256-chunk mixed-size burst delivers cleanly via credit flow without HandoffFull, drains EOF, retires route, and revokes credential") {
        withRedisAcpHarness { harness ->
            val expectedLines = List(256) { idx ->
                when (idx % 3) {
                    0 -> "$idx" // tiny chunk (~2-4 bytes)
                    1 -> """{"seq":$idx,"pad":"${"m".repeat(16 * 1024 - 24)}"}""" // ~16 KiB
                    else -> """{"seq":$idx,"pad":"${"b".repeat(AcpStreamMaxChunkBytes - 32)}"}""" // ~64 KiB
                }
            }
            // Split each line into 1..64 KiB chunks (tiny 1-byte chunks for idx%3==0 to exercise chunk-count cap too).
            val chunks = buildList {
                for ((idx, line) in expectedLines.withIndex()) {
                    val raw = "$line\n".encodeToByteArray()
                    if (idx % 3 == 0) {
                        for (b in raw) add(byteArrayOf(b))
                    } else {
                        var offset = 0
                        while (offset < raw.size) {
                            val end = minOf(offset + AcpStreamMaxChunkBytes, raw.size)
                            add(raw.copyOfRange(offset, end))
                            offset = end
                        }
                    }
                }
            }
            assertTrue(chunks.size > 256, "Expected > 256 mixed chunks, got ${chunks.size}")

            val holdExit = CompletableDeferred<Unit>()
            val (daemon, serverJob) = harness.connectDaemon {
                BridgeScript(chunks = chunks, enforceCredit = true, exitCode = 0, holdExitUntil = holdExit)
            }
            try {
                val gen = withTimeout(5.seconds) { daemon.activeGeneration.await() }
                val agentId = AgentId(101)
                val invocationId = "inv-burst-256"
                val (openedGen, transport) = withTimeout(10.seconds) {
                    harness.workerBridges.open(
                        id = harness.envId,
                        command = "acp-burst",
                        args = emptyList(),
                        agent = agentId,
                        invocationId = invocationId,
                        url = "http://127.0.0.1:8080",
                    )
                }
                assertEquals(gen.value, openedGen)
                val record = assertNotNull(daemon.bridgesByCommand["acp-burst"])
                val issuedToken = assertNotNull(record.issuedToken)
                assertNotNull(harness.agentCliRegistry.verify(issuedToken))
                assertTrue(harness.workerBridges.hasLiveBridge(agentId, invocationId, harness.envId.value, openedGen))

                // Allow exit right after chunks finish streaming.
                holdExit.complete(Unit)
                val receivedLines = withTimeout(20.seconds) { transport.incomingLines.toList() }
                assertEquals(expectedLines.size, receivedLines.size)
                for (i in expectedLines.indices) {
                    assertEquals(expectedLines[i], receivedLines[i], "Line mismatch at index $i")
                }
                assertTrue(
                    record.creditWindow.maxInFlightChunks.get() <= AcpStreamCreditWindowChunks.toLong(),
                    "In-flight chunks exceeded 64: ${record.creditWindow.maxInFlightChunks.get()}",
                )
                assertFalse(record.closedByBackend.isCompleted, "Backend must not send urgent close / HandoffFull")

                // Clean exit retires the directory route and revokes the issued AgentCli credential.
                withTimeout(5.seconds) {
                    while (
                        harness.workerBridges.hasLiveBridge(agentId, invocationId, harness.envId.value, openedGen) ||
                        harness.agentCliRegistry.verify(issuedToken) != null ||
                        harness.agentCliRegistry.activeCount() > 0
                    ) {
                        delay(20.milliseconds)
                    }
                }
            } finally {
                daemon.stop()
                serverJob.cancelAndJoin()
            }
        }
    }

    test("single 32 MiB JSON-RPC line spans multiple credit windows without deadlock while keeping d2c unacked payload <= 4 MiB") {
        withRedisAcpHarness { harness ->
            val prefix = """{"jsonrpc":"2.0","payload":""""
            val suffix = """"}"""
            val fillLength = AcpStreamMaxLineBytes - prefix.length - suffix.length
            val bigLine = buildString(AcpStreamMaxLineBytes) {
                append(prefix)
                repeat(fillLength) { append('a' + (it % 26)) }
                append(suffix)
            }
            assertEquals(AcpStreamMaxLineBytes, bigLine.encodeToByteArray().size)
            val wireBytes = "$bigLine\n".encodeToByteArray()
            val chunks = buildList {
                var offset = 0
                while (offset < wireBytes.size) {
                    val end = minOf(offset + AcpStreamMaxChunkBytes, wireBytes.size)
                    add(wireBytes.copyOfRange(offset, end))
                    offset = end
                }
            }
            assertEquals(513, chunks.size)

            val (daemon, serverJob) = harness.connectDaemon {
                BridgeScript(chunks = chunks, enforceCredit = true, exitCode = 0)
            }
            try {
                withTimeout(5.seconds) { daemon.activeGeneration.await() }
                val (_, transport) = withTimeout(10.seconds) {
                    harness.workerBridges.open(
                        id = harness.envId,
                        command = "acp-32mib",
                        args = emptyList(),
                        agent = null,
                        invocationId = null,
                        url = "",
                    )
                }
                val record = assertNotNull(daemon.bridgesByCommand["acp-32mib"])
                val d2cKey = "${harness.namespace}:bytes:acp:${record.bridgeId}:d2c"
                val strings = harness.workerRedis.connectStrings().async()

                var maxObservedRedisBytes = 0L
                val lines = coroutineScope {
                    val sampler = launch {
                        while (true) {
                            val rawBytes = strings.hget(d2cKey, "bytes").awaitRedisCancellable()?.toLongOrNull()
                            if (rawBytes != null && rawBytes > maxObservedRedisBytes) {
                                maxObservedRedisBytes = rawBytes
                            }
                            delay(10.milliseconds)
                        }
                    }
                    try {
                        withTimeout(30.seconds) { transport.incomingLines.toList() }
                    } finally {
                        sampler.cancelAndJoin()
                    }
                }
                assertEquals(1, lines.size)
                assertEquals(AcpStreamMaxLineBytes, lines.single().length)
                assertTrue(lines.single() == bigLine, "32 MiB line content mismatch")
                assertTrue(
                    record.creditWindow.maxInFlightChunks.get() <= AcpStreamCreditWindowChunks.toLong(),
                    "In-flight chunks exceeded 64",
                )
                assertTrue(
                    record.creditWindow.maxInFlightBytes.get() <= RedisBoundedByteStream.WindowBytes.toLong(),
                    "In-flight logical payload exceeded 4 MiB: ${record.creditWindow.maxInFlightBytes.get()}",
                )
                assertTrue(
                    maxObservedRedisBytes <= RedisBoundedByteStream.WindowBytes.toLong(),
                    "Redis d2c bytes exceeded 4 MiB: $maxObservedRedisBytes",
                )
            } finally {
                daemon.stop()
                serverJob.cancelAndJoin()
            }
        }
    }

    test("downstream pause > 1s with stalled space PubSub notifications self-heals via timeout fallback with zero new writes") {
        val rawRedisUrl = checkNotNull(acpCreditTestRedisUrl)
        PauseablePubSubProxy(rawRedisUrl).use { proxy ->
            withRedisAcpHarness(wsRedisUrl = proxy.proxyRedisUrl, workerRedisUrl = rawRedisUrl) { harness ->
                val expectedLines = List(128) { idx -> """{"line":$idx}""" }
                val chunks = expectedLines.map { "$it\n".encodeToByteArray() }

                val (daemon, serverJob) = harness.connectDaemon {
                    BridgeScript(chunks = chunks, enforceCredit = true, exitCode = 0)
                }
                try {
                    withTimeout(5.seconds) { daemon.activeGeneration.await() }
                    val (_, transport) = withTimeout(10.seconds) {
                        harness.workerBridges.open(
                            id = harness.envId,
                            command = "acp-pause-heal",
                            args = emptyList(),
                            agent = null,
                            invocationId = null,
                            url = "",
                        )
                    }
                    val record = assertNotNull(daemon.bridgesByCommand["acp-pause-heal"])

                    // Wait until daemon has filled the full 64-chunk credit window and parked with zero further writes.
                    withTimeout(5.seconds) { record.sixtyFourSent.await() }
                    // Pause downstream consumption for > 1s while window is full; no HandoffFull must occur.
                    delay(1_250.milliseconds)
                    assertFalse(record.closedByBackend.isCompleted, "Paused consumer must not trigger HandoffFull")

                    // Stall wsRedis Pub/Sub inbound traffic so ZERO space hints and ZERO Reconnected events reach observeAcked.
                    proxy.pausePubSubInbound.set(true)
                    try {
                        val received = mutableListOf<String>()
                        val all128Received = CompletableDeferred<Unit>()
                        coroutineScope {
                            val collector = launch {
                                transport.incomingLines.collect { line ->
                                    received += line
                                    if (received.size == expectedLines.size) {
                                        all128Received.complete(Unit)
                                    }
                                }
                            }
                            // Even with Pub/Sub stalled and zero new writes, <= 1s timeout fallback in observeAcked must heal and deliver all 128 lines.
                            withTimeout(8.seconds) { all128Received.await() }
                            // Resume Pub/Sub inbound so route retirement and clean unsubscribe complete cleanly.
                            proxy.pausePubSubInbound.set(false)
                            withTimeout(5.seconds) { collector.join() }
                        }
                        assertEquals(expectedLines, received)
                    } finally {
                        proxy.pausePubSubInbound.set(false)
                    }
                } finally {
                    daemon.stop()
                    serverJob.cancelAndJoin()
                }
            }
        }
    }

    test("blocked bridge does not stall sibling bridge, DispatchCall, or heartbeat; truncated exit never reports clean EOF; over-window peer still hits HandoffFull; reconnect revokes old credentials") {
        withRedisAcpHarness { harness ->
            val blockedLines = List(96) { idx -> """{"blocked":$idx}""" }
            val siblingLines = List(20) { idx -> """{"sibling":$idx}""" }
            val rogueLines = List(200) { idx -> """{"rogue":$idx}""" }
            val startRogueBurst = CompletableDeferred<Unit>()
            val holdBlockedExit = CompletableDeferred<Unit>()
            val holdGen1Live = CompletableDeferred<Unit>()

            val (daemon, serverJob) = harness.connectDaemon { open ->
                when (open.command) {
                    "acp-blocked-truncated" -> BridgeScript(
                        chunks = blockedLines.map { "$it\n".encodeToByteArray() },
                        enforceCredit = true,
                        exitCode = null,
                        exitMessage = "stdout pipe timed out after exit code 0",
                        holdExitUntil = holdBlockedExit,
                    )
                    "acp-sibling" -> BridgeScript(
                        chunks = siblingLines.map { "$it\n".encodeToByteArray() },
                        enforceCredit = true,
                        exitCode = 0,
                    )
                    "acp-rogue" -> BridgeScript(
                        chunks = rogueLines.map { "$it\n".encodeToByteArray() },
                        enforceCredit = false, // intentionally violates 64-chunk credit window
                        exitCode = 0,
                        waitBeforeStreaming = startRogueBurst,
                    )
                    "acp-gen1-live" -> BridgeScript(
                        chunks = listOf("{\"gen1\":true}\n".encodeToByteArray()),
                        enforceCredit = true,
                        exitCode = 0,
                        holdExitUntil = holdGen1Live,
                    )
                    else -> BridgeScript(
                        chunks = listOf("{\"ok\":true}\n".encodeToByteArray()),
                        enforceCredit = true,
                        exitCode = 0,
                    )
                }
            }
            try {
                val gen1 = withTimeout(5.seconds) { daemon.activeGeneration.await() }
                val agentBlocked = AgentId(201)
                val (openedGen1, blockedTransport) = withTimeout(10.seconds) {
                    harness.workerBridges.open(
                        id = harness.envId,
                        command = "acp-blocked-truncated",
                        args = emptyList(),
                        agent = agentBlocked,
                        invocationId = "inv-blocked",
                        url = "http://127.0.0.1:8080",
                    )
                }
                assertEquals(gen1.value, openedGen1)
                val blockedRecord = assertNotNull(daemon.bridgesByCommand["acp-blocked-truncated"])
                val blockedToken = assertNotNull(blockedRecord.issuedToken)
                withTimeout(5.seconds) { blockedRecord.sixtyFourSent.await() }

                // Unexpected peer AcpBridgeAck from daemon is ignored without closing the WS session.
                daemon.sendControl(EnvironmentControlFrame.AcpBridgeAck(gen1, blockedRecord.bridgeId, 1L))

                // While blocked bridge sits at 64/64 window, sibling ACP bridge, DispatchCall, and Heartbeat all succeed.
                val (_, siblingTransport) = withTimeout(10.seconds) {
                    harness.workerBridges.open(
                        id = harness.envId,
                        command = "acp-sibling",
                        args = emptyList(),
                        agent = null,
                        invocationId = null,
                        url = "",
                    )
                }
                val deliveredSibling = withTimeout(10.seconds) { siblingTransport.incomingLines.toList() }
                assertEquals(siblingLines, deliveredSibling)

                val callOutcome = withTimeout(5.seconds) {
                    harness.channel.dispatchCall(harness.envId, EnvironmentOperation.ProbeShells)
                }
                assertIs<RemoteCallState.Succeeded>(callOutcome)

                val heartbeatsBefore = daemon.heartbeatsReceived.get()
                withTimeout(3.seconds) {
                    while (daemon.heartbeatsReceived.get() <= heartbeatsBefore) delay(25.milliseconds)
                }

                // Rogue over-window peer still trips HandoffFull safety fuse without affecting healthy sibling calls.
                val (_, rogueTransport) = withTimeout(10.seconds) {
                    harness.workerBridges.open(
                        id = harness.envId,
                        command = "acp-rogue",
                        args = emptyList(),
                        agent = null,
                        invocationId = null,
                        url = "",
                    )
                }
                val rogueRecord = assertNotNull(daemon.bridgesByCommand["acp-rogue"])
                startRogueBurst.complete(Unit)
                withTimeout(5.seconds) { rogueRecord.closedByBackend.await() }
                val rogueFailure = assertFailsWith<Throwable> {
                    withTimeout(5.seconds) { rogueTransport.incomingLines.toList() }
                }
                assertTrue(
                    rogueFailure is CancellationException || rogueFailure is IOException,
                    "Unexpected rogue failure: $rogueFailure",
                )
                assertIs<RemoteCallState.Succeeded>(
                    withTimeout(5.seconds) { harness.channel.dispatchCall(harness.envId, EnvironmentOperation.ProbeShells) },
                )

                // Truncated exit (exitCode=null) on blocked bridge must NOT complete incomingLines as clean EOF.
                val blockedResult = coroutineScope {
                    val tenRead = CompletableDeferred<Unit>()
                    val blockedConsumer = async {
                        runCatching {
                            var count = 0
                            blockedTransport.incomingLines.collect {
                                count++
                                if (count == 10) tenRead.complete(Unit)
                            }
                            count
                        }
                    }
                    withTimeout(5.seconds) { tenRead.await() }
                    // Emit Exited(exitCode=null) directly as daemon would when stdout did not drain cleanly.
                    daemon.sendControl(
                        EnvironmentControlFrame.AcpBridgeStatePush(
                            gen1,
                            blockedRecord.bridgeId,
                            AcpBridgeState.Exited(exitCode = null, message = "stdout truncated"),
                        ),
                    )
                    withTimeout(5.seconds) { blockedConsumer.await() }
                }
                assertTrue(
                    blockedResult.isFailure,
                    "Truncated exit (exitCode=null) must fail incomingLines instead of reporting clean EOF, got ${blockedResult.getOrNull()} lines",
                )
                val blockedFailure = assertNotNull(blockedResult.exceptionOrNull())
                assertTrue(
                    blockedFailure is CancellationException || blockedFailure is IOException,
                    "Unexpected truncated-exit failure: $blockedFailure",
                )
                withTimeout(5.seconds) {
                    while (
                        harness.workerBridges.hasLiveBridge(agentBlocked, "inv-blocked", harness.envId.value, openedGen1) ||
                        harness.agentCliRegistry.verify(blockedToken) != null
                    ) {
                        delay(20.milliseconds)
                    }
                }

                // Reconnect with a new generation: open a live bridge on gen1, supersede with gen2, verify gen1 credential revoked.
                val agentGen1 = AgentId(202)
                val (_, liveGen1Transport) = withTimeout(10.seconds) {
                    harness.workerBridges.open(
                        id = harness.envId,
                        command = "acp-gen1-live",
                        args = emptyList(),
                        agent = agentGen1,
                        invocationId = "inv-gen1",
                        url = "http://127.0.0.1:8080",
                    )
                }
                val gen1Token = assertNotNull(daemon.bridgesByCommand["acp-gen1-live"]?.issuedToken)
                assertNotNull(harness.agentCliRegistry.verify(gen1Token))

                val (daemon2, serverJob2) = harness.connectDaemon {
                    BridgeScript(
                        chunks = listOf("{\"gen2\":true}\n".encodeToByteArray()),
                        enforceCredit = true,
                        exitCode = 0,
                    )
                }
                try {
                    val gen2 = withTimeout(5.seconds) { daemon2.activeGeneration.await() }
                    assertTrue(gen2 > gen1, "Expected replacement generation > $gen1, got $gen2")
                    withTimeout(5.seconds) {
                        while (harness.agentCliRegistry.verify(gen1Token) != null) delay(20.milliseconds)
                    }
                    assertFalse(harness.workerBridges.hasLiveBridge(agentGen1, "inv-gen1", harness.envId.value, gen1.value))
                    liveGen1Transport.close()

                    val (openedGen2, gen2Transport) = withTimeout(10.seconds) {
                        harness.workerBridges.open(
                            id = harness.envId,
                            command = "acp-gen2",
                            args = emptyList(),
                            agent = null,
                            invocationId = null,
                            url = "",
                        )
                    }
                    assertEquals(gen2.value, openedGen2)
                    assertEquals(listOf("""{"gen2":true}"""), withTimeout(5.seconds) { gen2Transport.incomingLines.toList() })
                } finally {
                    daemon2.stop()
                    serverJob2.cancelAndJoin()
                }
            } finally {
                daemon.stop()
                serverJob.cancelAndJoin()
            }
        }
    }
}
