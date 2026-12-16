package io.github.stream29.kodex.app.cloudbackend

import io.github.stream29.kodex.backend.http.BusinessError
import io.github.stream29.kodex.backend.http.BusinessErrorCode
import io.github.stream29.kodex.backend.http.BusinessJson
import io.github.stream29.kodex.backend.http.BusinessSseInFlightBytes
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.rpc.contract.http.GlobalBusinessRoutes
import io.github.stream29.kodex.agentturn.contract.TurnLeaseId
import io.github.stream29.kodex.agentturn.contract.TurnState
import io.github.stream29.kodex.rpc.contract.http.StatelessAgentRoutes
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalOutputFrame
import io.github.stream29.kodex.rpc.models.EnvironmentTerminalRef
import io.github.stream29.kodex.rpc.models.TerminalLifecycle
import io.github.stream29.kodex.utils.shellclient.StdoutSlice
import io.ktor.server.engine.embeddedServer
import io.ktor.server.engine.sslConnector
import io.ktor.server.jetty.jakarta.Jetty
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.routing
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.eclipse.jetty.http.MetaData
import org.eclipse.jetty.server.HttpStream
import org.eclipse.jetty.server.ServerConnector
import org.eclipse.jetty.util.Callback
import java.io.InputStream
import java.net.ProxySelector
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration as JavaDuration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

internal const val localModels = "/api/providers/catalogs/changes"
internal const val localUnary = "/api/providers/catalogs"
internal const val localState = "/api/agents/37/turn/state/changes"
internal const val localSchedules = "/api/schedules/changes"
internal val localTerminalRef = EnvironmentTerminalRef("AAAAAAAAAAAAAAAAAAAAAA")
internal val localTerminalFollow = "/api/environments/terminals/${localTerminalRef.value}/output/follow?offset=0"
internal const val localUnifiedCatalog = "/api/session-catalog/changes"
internal const val localSidebar = localUnifiedCatalog

internal class LocalBusinessSseFixture(
    val subscriptions: CloudBusinessSubscriptions,
    private val verifyDelay: Duration,
) {
    lateinit var url: String
    val observations = ConcurrentLinkedQueue<BusinessObservationEvent>()
    val checks = AtomicInteger()
    val connections = ConcurrentHashMap.newKeySet<String>()
    val trackedConnections = ConcurrentHashMap<String, String>()
    private val heldWrites = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    val http2Settings = ConcurrentHashMap.newKeySet<String>()
    val tick = MutableStateFlow(0L)
    val trigger = CompletableDeferred<Unit>()
    val waitingForFirst = CompletableDeferred<Unit>()
    private val credentials = (0..7).associate { id ->
        "$id" to sseTestCredential("$id") { checks.incrementAndGet(); delay(verifyDelay); true }
    }
    private val largeState by lazy { localSnapshot(512 * 1024) }
    private val floodState by lazy { localSnapshot(1024 * 1024) }

    fun holdWriteUntilReset(track: String) = CompletableDeferred<Unit>().also { heldWrites[track] = it }

    suspend fun authenticate(call: RoutingCall): CloudBusinessIdentity {
        val request = checkNotNull(call.jettyRequestOrNull())
        val id = request.connectionMetaData.id
        connections += id
        call.request.headers["X-Fixture-Track"]?.let { track ->
            trackedConnections[track] = id
            heldWrites.remove(track)?.let { pending ->
                request.addHttpStreamWrapper { stream -> HoldSseWrite(stream, pending) }
            }
        }
        val key = credentials[call.request.headers["X-Fixture-Credential"]] ?: rejectBusiness(BusinessErrorCode.UNAUTHENTICATED)
        return CloudBusinessIdentity(BusinessCaller.OperatorBearer, key)
    }

    fun register(routes: CloudBusinessRoutes) = with(routes) {
        unary(GlobalBusinessRoutes.getProviderCatalogs) { _, _ -> emptyList() }
        stream(GlobalBusinessRoutes.getProviderCatalogsFlow) { _, _ -> flow { emit(emptyList()); awaitCancellation() } }
        stream(GlobalBusinessRoutes.unifiedSessionCatalogNonce) { _, _ -> tick }
        stream(GlobalBusinessRoutes.getSchedulesFlow) { _, _ ->
            flow { tick.collect { emit(emptyList()) } }
        }
        stream(GlobalBusinessRoutes.followEnvironmentTerminalOutput) { p, _ ->
            flow {
                emit(terminalTestFrame(p.ref, TerminalLifecycle.Running, "a中🙂"))
                emit(terminalTestFrame(p.ref, TerminalLifecycle.Exited(0), "\r\n终", offset = 8uL))
            }
        }
        stream(StatelessAgentRoutes.turnState) { p, _ ->
            flow {
                when (p.agentId.value) {
                    38 -> throw BusinessRejected(BusinessErrorCode.AGENT_NOT_FOUND)
                    39 -> {
                        emit(TurnState.NotActive)
                        throw BusinessRejected(BusinessErrorCode.AGENT_NOT_FOUND)
                    }
                    40 -> {
                        waitingForFirst.complete(Unit)
                        trigger.await()
                        emit(TurnState.NotActive)
                    }
                    41 -> emit(largeState)
                    42 -> {
                        emit(TurnState.NotActive)
                        trigger.await()
                        // Exceed the transport's window/buffering, not the per-frame size limit.
                        repeat(24) { emit(floodState) }
                    }
                    43 -> {
                        emit(TurnState.NotActive)
                        trigger.await()
                        emit(largeState)
                    }
                    else -> tick.collect { emit(if (it % 2 == 0L) TurnState.NotActive else TurnState.Active(TurnLeaseId("fixture-$it"))) }
                }
                awaitCancellation()
            }
        }
    }
}

private class HoldSseWrite(stream: HttpStream, private val pending: CompletableDeferred<Unit>) : HttpStream.Wrapper(stream) {
    override fun send(
        request: MetaData.Request?, response: MetaData.Response?, last: Boolean,
        content: ByteBuffer?, callback: Callback,
    ) {
        if (content == null || !content.hasRemaining() || last) {
            super.send(request, response, last, content, callback)
            return
        }
        // Deliver the real snapshot but leave Jetty's application write pending for RST_STREAM.
        super.send(request, response, last, content, object : Callback.Nested(callback) {
            override fun succeeded() {
                pending.complete(Unit)
            }
        })
    }
}

internal fun terminalTestFrame(
    ref: EnvironmentTerminalRef,
    lifecycle: TerminalLifecycle,
    text: String,
    offset: ULong = 0uL,
): EnvironmentTerminalOutputFrame {
    val bytes = text.encodeToByteArray()
    val next = offset + bytes.size.toULong()
    return EnvironmentTerminalOutputFrame(ref, lifecycle, StdoutSlice(bytes, ByteArray(0), 0uL, offset, next, next))
}

private fun localSnapshot(size: Int) = TurnState.Active(TurnLeaseId("s".repeat(size)))

internal suspend fun <T> withLocalBusinessSse(
    version: HttpClient.Version,
    config: CloudBackendServerConfig = CloudBackendServerConfig(),
    timing: BusinessIoTiming = BusinessIoTiming(),
    verifyDelay: Duration = Duration.ZERO,
    frameBudget: Int = BusinessSseInFlightBytes,
    multiplexer: CloudSubscriptionMultiplexer? = null,
    block: suspend (LocalBusinessSseFixture, HttpClient) -> T,
): T = coroutineScope {
    val temp = Files.createTempDirectory(Files.createDirectories(Path.of("build")), "isolated-sse-")
    try {
        val tls = fixtureTls(temp)
        val keys = loadPemKeyStore(tls.config)
        val subscriptions = CloudBusinessSubscriptions(this, config, frameBudget = frameBudget)
        val fixture = LocalBusinessSseFixture(subscriptions, verifyDelay)
        val engine = embeddedServer(Jetty, configure = {
            configureCloudJetty(
                enableHttp2 = version == HttpClient.Version.HTTP_2,
                onServerConfigured = { server ->
                    for (connector in server.connectors.filterIsInstance<ServerConnector>()) {
                        for (factory in connector.connectionFactories) {
                            if (factory.protocol.equals("h2", ignoreCase = true)) {
                                val maxStreams = runCatching {
                                    factory.javaClass.getMethod("getMaxConcurrentStreams").invoke(factory)
                                }.getOrNull()
                                fixture.http2Settings += "maxConcurrentStreams=${maxStreams ?: "unset"}"
                            }
                        }
                    }
                },
            )
            sslConnector(keys.keyStore, keys.keyAlias, { keys.keyStorePassword }, { keys.privateKeyPassword }) {
                host = "127.0.0.1"
                port = 0
            }
        }) {
            routing {
                installCloudBusinessRoutes(
                    fixture::authenticate, subscriptions,
                    commandAdmission = { error("The local SSE fixture is read-only") },
                    access = { error("Local SSE fixture does not use access operations") },
                    timing = timing, observe = { fixture.observations.add(it) },
                ) {
                    fixture.register(this)
                    if (multiplexer != null) registerSubscriptionMultiplexer(multiplexer)
                }
            }
        }
        try {
            engine.startSuspend(wait = false)
            fixture.url = "https://127.0.0.1:${engine.engine.resolvedConnectors().single().port}"
            val client = HttpClient.newBuilder().version(version).sslContext(tls.clientContext)
                .proxy(ProxySelector.of(null)).connectTimeout(JavaDuration.ofSeconds(3)).build()
            try {
                block(fixture, client)
            } finally {
                client.shutdownNow()
            }
        } finally {
            withContext(NonCancellable) {
                subscriptions.stop()
                engine.stopSuspend(gracePeriodMillis = 0, timeoutMillis = 2_000)
            }
        }
    } finally {
        temp.toFile().deleteRecursively()
    }
}

internal suspend fun HttpClient.openLocal(
    fixture: LocalBusinessSseFixture,
    path: String,
    credential: Int = 0,
    track: String? = null,
    json: String? = null,
): LocalSseReply {
    val request = HttpRequest.newBuilder(URI.create(fixture.url + path)).timeout(JavaDuration.ofSeconds(8))
        .header("X-Fixture-Credential", "$credential")
    track?.let { request.header("X-Fixture-Track", it) }
    json?.let { request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(it)) }
    return LocalSseReply(sendAsync(request.build(), HttpResponse.BodyHandlers.ofInputStream()).await())
}

internal class LocalSseReply(val response: HttpResponse<InputStream>) : AutoCloseable {
    private val input = response.body().bufferedReader()
    val status get() = response.statusCode()

    /** Null on EOF; unlike a line reader alone this never delivers a partial SSE frame. */
    suspend fun nextFrame(): String? = withTimeout(8.seconds) {
        runInterruptible(Dispatchers.IO) {
            val frame = StringBuilder()
            while (true) {
                val line = input.readLine() ?: break
                frame.append(line).append('\n')
                if (line.isEmpty()) return@runInterruptible frame.toString()
            }
            null
        }
    }

    suspend fun nextEvent(): String = withTimeout(8.seconds) {
        var frame = nextFrame()
        while (frame == BusinessSseKeepalive) frame = nextFrame()
        checkNotNull(frame) { "Stream ended before the next complete event" }
    }

    suspend fun checkHeadError(code: BusinessErrorCode) {
        assertEquals(code.status, status)
        assertFalse(response.headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"))
        assertEquals("no-store", response.headers().firstValue("Cache-Control").orElse(""))
        val error = BusinessJson.decode(BusinessError.serializer(), body())
        assertEquals(code, error.code)
        assertEquals(response.headers().firstValue("X-Request-ID").orElseThrow(), error.requestId)
    }

    suspend fun body(): String = withTimeout(8.seconds) { runInterruptible(Dispatchers.IO) { input.readText() } }
    override fun close() = input.close()
}

internal suspend fun awaitSseState(timeout: Duration = 4.seconds, done: () -> Boolean) = withTimeout(timeout) {
    while (!done()) delay(10.milliseconds)
}
