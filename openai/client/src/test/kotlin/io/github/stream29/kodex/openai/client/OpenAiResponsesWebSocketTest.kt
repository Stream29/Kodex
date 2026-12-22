package io.github.stream29.kodex.openai.client

import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.openai.CallToolResult
import io.github.stream29.kodex.openai.CodexResponsesClientMetadata
import io.github.stream29.kodex.openai.ContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputBody
import io.github.stream29.kodex.openai.FunctionCallOutputContentItem
import io.github.stream29.kodex.openai.FunctionCallOutputPayload
import io.github.stream29.kodex.openai.LocalShellAction
import io.github.stream29.kodex.openai.LocalShellStatus
import io.github.stream29.kodex.openai.MessageRole
import io.github.stream29.kodex.openai.OpenAiFailureDiagnostic
import io.github.stream29.kodex.openai.OpenAiFailureReason
import io.github.stream29.kodex.openai.OpenAiFailureTermination
import io.github.stream29.kodex.openai.OpenAiModelId
import io.github.stream29.kodex.openai.OpenAiResponsesProtocol
import io.github.stream29.kodex.openai.ResponseItem
import io.github.stream29.kodex.openai.ResponseItemId
import io.github.stream29.kodex.openai.ResponsesApiRequest
import io.github.stream29.kodex.openai.ResponsesApiTool
import io.github.stream29.kodex.openai.ResponsesWsRequest
import io.github.stream29.kodex.openai.jsoncodec.OpenAiJsonCodec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.schema.json.ObjectPropertyDefinition
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonUnquotedLiteral
import okhttp3.WebSocket
import okio.ByteString
import okio.ByteString.Companion.encodeUtf8
import java.io.IOException
import java.net.SocketException
import java.util.TreeMap
import java.util.concurrent.AbstractExecutorService
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Delayed
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.TimeSource

private class ManualScheduledExecutorService : AbstractExecutorService(), ScheduledExecutorService {
    class ManualScheduledFuture(val delayMillis: Long) : ScheduledFuture<Unit> {
        val cancelled = AtomicBoolean(false)
        override fun cancel(mayInterruptIfRunning: Boolean): Boolean {
            cancelled.set(true)
            return true
        }
        override fun isCancelled(): Boolean = cancelled.get()
        override fun isDone(): Boolean = cancelled.get()
        override fun get() = Unit
        override fun get(timeout: Long, unit: TimeUnit) = Unit
        override fun getDelay(unit: TimeUnit): Long = unit.convert(delayMillis, TimeUnit.MILLISECONDS)
        override fun compareTo(other: Delayed): Int = 0
    }

    val scheduled = ConcurrentLinkedQueue<ManualScheduledFuture>()

    override fun schedule(command: Runnable, delay: Long, unit: TimeUnit): ScheduledFuture<*> =
        ManualScheduledFuture(unit.toMillis(delay)).also { scheduled.add(it) }

    override fun <V> schedule(callable: Callable<V>, delay: Long, unit: TimeUnit): ScheduledFuture<V> =
        error("Unused")

    override fun scheduleAtFixedRate(
        command: Runnable,
        initialDelay: Long,
        period: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> = error("Unused")

    override fun scheduleWithFixedDelay(
        command: Runnable,
        initialDelay: Long,
        delay: Long,
        unit: TimeUnit,
    ): ScheduledFuture<*> = error("Unused")

    override fun shutdown() = Unit
    override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
    override fun isShutdown(): Boolean = false
    override fun isTerminated(): Boolean = false
    override fun awaitTermination(timeout: Long, unit: TimeUnit): Boolean = true
    override fun execute(command: Runnable) = error("Unused")
}

private fun newManagedWebSocketConnection(notify: (String) -> Unit): ManagedWebSocketConnection =
    ManagedWebSocketConnection(
        generation = 1L,
        key = WebSocketConnectionKey("ws://localhost/", null, ""),
        webSocket = object : WebSocket {
            override fun request(): Nothing = error("No request")
            override fun queueSize(): Long = 0L
            override fun send(text: String): Nothing = error("No send")
            override fun send(bytes: ByteString): Nothing = error("No send")
            override fun close(code: Int, reason: String?): Boolean {
                notify("close:$code:${reason.orEmpty()}")
                return true
            }
            override fun cancel() = notify("cancel")
        },
        negotiatedCompression = OpenAiWebSocketCompression.None,
        effectiveMaxMessageBytes = OkHttpWebSocketMaxMessageBytes,
        onDead = { notify("onDead") },
    )

@OptIn(ExperimentalCoroutinesApi::class, ExperimentalSerializationApi::class)
val openAiResponsesWebSocketTest by testSuite {
    test("WS handshake installation truth table: close dominates reset, then liveness") {
        // High to low bits: session closed, client closed, generation matches, alive.
        for (bits in 0..15) {
            val expected = when (bits) {
                0, 1 -> WebSocketHandshakeInstallDecision.ConnectionReset
                2 -> WebSocketHandshakeInstallDecision.PreInstallDead
                3 -> WebSocketHandshakeInstallDecision.Install
                else -> WebSocketHandshakeInstallDecision.SessionClosed
            }
            val actual = decideWebSocketHandshakeInstall(
                sessionClosed = bits and 8 != 0,
                clientClosed = bits and 4 != 0,
                expectedGeneration = 7L,
                currentGeneration = if (bits and 2 != 0) 7L else 8L,
                connectionAlive = bits and 1 != 0,
            )
            assertEquals(expected, actual, "bits=${bits.toString(2).padStart(4, '0')}")
        }
    }

    test("WS death publishes only the first cause and unlocks before notifying") {
        val now = TimeSource.Monotonic.markNow()
        Executors.newSingleThreadExecutor().use { worker ->
            fun verifyDeath(
                message: String?,
                socketAction: String? = null,
                original: Throwable? = null,
                die: ManagedWebSocketConnection.() -> Unit,
            ) {
                val probes = ConcurrentLinkedQueue<Pair<String, Boolean>>()
                lateinit var conn: ManagedWebSocketConnection
                conn = newManagedWebSocketConnection { action ->
                    // The other thread must acquire the same lock before this callback returns.
                    val unlocked = runCatching {
                        worker.submit<Boolean> { conn.attachRequestFrames() == null }.get(5, TimeUnit.SECONDS)
                    }.getOrDefault(false)
                    probes.add(action.substringBefore(':') to unlocked)
                }
                conn.die()
                assertFalse(conn.isAlive, message)
                assertNull(conn.attachRequestFrames(), message)
                val first = conn.failureCause
                if (message == null) assertNull(first) else assertEquals(message, assertIs<IOException>(first).message)
                if (original != null) assertSame<Throwable?>(original, first)
                assertTrue(probes.contains("onDead" to true), "$message: $probes")
                if (socketAction != null) assertTrue(probes.contains(socketAction to true), "$message: $probes")

                conn.onServerClosed(1006, "later")
                assertSame(first, conn.failureCause)
                conn.onTransportFailure(SocketException("Socket closed"))
                assertSame(first, conn.failureCause)
                conn.abortAndCancel()
                assertSame(first, conn.failureCause)
                assertTrue(probes.all { it.second }, "$message: $probes")
            }

            verifyDeath("WebSocket closed by peer (code=1001, reason=going_away).", "close") {
                onServerClosing(1001, "going_away")
            }
            verifyDeath("WebSocket closed by peer (code=1001).", "close") { onServerClosing(1001, "   ") }
            verifyDeath("WebSocket closed by peer (code=1006).") { onServerClosed(1006, "") }
            val reset = IOException("Connection reset")
            verifyDeath(reset.message, original = reset) { onTransportFailure(reset) }
            verifyDeath("WebSocket received unexpected text frame outside an active request.", "cancel") {
                onTextMessage("secret-frame-body", now)
            }
            verifyDeath("WebSocket received unexpected binary frame (4 bytes) outside an active request.", "cancel") {
                onBinaryMessage(4, now)
            }
            verifyDeath(null, "cancel") { abortAndCancel() }
            verifyDeath(null, "close") { closeGracefully(ManualScheduledExecutorService()) }
        }

        val active = newManagedWebSocketConnection {}
        val frames = assertNotNull(active.attachRequestFrames())
        active.onTextMessage("active", now)
        assertEquals(WsInboundFrame.Text("active", now), frames.removeFirstOrNull())
        assertTrue(active.isAlive)
        assertNull(active.failureCause)
        assertFalse(active.detachRequestFrames(frames))
    }

    test("WS inbound frame queue observes trailing frames, isolates reuse, and never notifies under lock") {
        val now = TimeSource.Monotonic.markNow()
        Executors.newSingleThreadExecutor().use { worker ->
            fun probeUnlocked(conn: ManagedWebSocketConnection): Boolean = runCatching {
                worker.submit<Boolean> {
                    val f = conn.attachRequestFrames()
                    if (f != null) {
                        conn.detachRequestFrames(f)
                    }
                    true
                }.get(5, TimeUnit.SECONDS)
            }.getOrDefault(false)

            // A < W < D: text and binary trailing frames are observed once; repeated detach is idempotent.
            run {
                val actions = ConcurrentLinkedQueue<Pair<String, Boolean>>()
                lateinit var conn: ManagedWebSocketConnection
                conn = newManagedWebSocketConnection { actions.add(it to probeUnlocked(conn)) }
                val frames = assertNotNull(conn.attachRequestFrames())
                conn.onTextMessage("dup-terminal", now)
                val trailingText = mutableListOf<String>()
                assertTrue(
                    conn.detachRequestFrames(frames) { text ->
                        trailingText.add(text)
                        actions.add("onTrailingText" to probeUnlocked(conn))
                    },
                )
                assertEquals(listOf("dup-terminal"), trailingText)
                assertTrue(actions.contains("onTrailingText" to true), "$actions")
                assertFalse(conn.detachRequestFrames(frames) { trailingText.add(it) })
                assertEquals(listOf("dup-terminal"), trailingText)

                val binaryFrames = assertNotNull(conn.attachRequestFrames())
                conn.onBinaryMessage(7, now)
                assertTrue(conn.detachRequestFrames(binaryFrames) { trailingText.add(it) })
                assertEquals(listOf("dup-terminal"), trailingText)
                assertFalse(conn.detachRequestFrames(binaryFrames))
            }

            // A < W < K < D: queued text frame stays observable even after onServerClosing clears currentFrames.
            run {
                val conn = newManagedWebSocketConnection {}
                val frames = assertNotNull(conn.attachRequestFrames())
                conn.onTextMessage("dup-before-closing", now)
                conn.onServerClosing(1001, "bye")
                assertFalse(conn.isAlive)
                val trailingText = mutableListOf<String>()
                assertTrue(conn.detachRequestFrames(frames) { trailingText.add(it) })
                assertEquals(listOf("dup-before-closing"), trailingText)
                assertFalse(conn.detachRequestFrames(frames))
            }

            // A < K and duplicate death idempotency: FIFO [Text, first terminal, null] with no duplicate terminal.
            runTest {
                val reset = IOException("Connection reset")
                val deaths: List<Pair<WsInboundFrame, ManagedWebSocketConnection.() -> Unit>> = listOf(
                    WsInboundFrame.Closed(1001, "bye") to { onServerClosing(1001, "bye") },
                    WsInboundFrame.Closed(1006, "eof") to { onServerClosed(1006, "eof") },
                    WsInboundFrame.Failed(reset) to { onTransportFailure(reset) },
                )
                for ((expectedTerminal, die) in deaths) {
                    val conn = newManagedWebSocketConnection {}
                    val frames = assertNotNull(conn.attachRequestFrames())
                    conn.onTextMessage("first", now)
                    conn.die()
                    conn.onServerClosed(1006, "later")
                    conn.onTransportFailure(SocketException("late"))
                    conn.abortAndCancel()
                    assertEquals(WsInboundFrame.Text("first", now), conn.nextFrame(frames))
                    assertEquals(expectedTerminal, conn.nextFrame(frames))
                    assertNull(conn.nextFrame(frames))
                }
            }

            // Idle delivery after detach invalidates connection and runs callbacks outside lock with dead published.
            run {
                val probes = ConcurrentLinkedQueue<Triple<String, Boolean, Boolean>>()
                lateinit var conn: ManagedWebSocketConnection
                conn = newManagedWebSocketConnection { action ->
                    val sawDeadAndUnlocked = runCatching {
                        worker.submit<Pair<Boolean, Boolean>> {
                            (!conn.isAlive) to (conn.attachRequestFrames() == null)
                        }.get(5, TimeUnit.SECONDS)
                    }.getOrNull()
                    probes.add(Triple(action, sawDeadAndUnlocked?.first == true, sawDeadAndUnlocked?.second == true))
                }
                val frames = assertNotNull(conn.attachRequestFrames())
                assertFalse(conn.detachRequestFrames(frames))
                conn.onTextMessage("idle-text", now)
                assertFalse(conn.isAlive)
                assertNull(conn.attachRequestFrames())
                assertTrue(probes.contains(Triple("onDead", true, true)), "$probes")
                assertTrue(probes.contains(Triple("cancel", true, true)), "$probes")
            }

            // Reuse isolation & stale wake: detached request 1 wake/detach never leaks data or ends request 2.
            runTest {
                val conn = newManagedWebSocketConnection {}
                val frames1 = assertNotNull(conn.attachRequestFrames())
                conn.onTextMessage("old", now)
                assertEquals(WsInboundFrame.Text("old", now), conn.nextFrame(frames1))
                val waiting1 = async(start = CoroutineStart.UNDISPATCHED) { conn.nextFrame(frames1) }
                runCurrent()
                assertFalse(waiting1.isCompleted)
                assertFalse(conn.detachRequestFrames(frames1))
                assertNull(waiting1.await())

                val frames2 = assertNotNull(conn.attachRequestFrames())
                val waiting2 = async(start = CoroutineStart.UNDISPATCHED) { conn.nextFrame(frames2) }
                runCurrent()
                assertFalse(waiting2.isCompleted)
                assertFalse(conn.detachRequestFrames(frames1))
                runCurrent()
                assertFalse(waiting2.isCompleted)
                conn.onTextMessage("new", now)
                assertEquals(WsInboundFrame.Text("new", now), waiting2.await())
                assertFalse(conn.detachRequestFrames(frames2))
            }

            // Lifecycle & cancellation boundaries for suspended nextFrame.
            runTest {
                val conn = newManagedWebSocketConnection {}
                val frames = assertNotNull(conn.attachRequestFrames())
                val textWait = async(start = CoroutineStart.UNDISPATCHED) { conn.nextFrame(frames) }
                conn.onTextMessage("wake-text", now)
                assertEquals(WsInboundFrame.Text("wake-text", now), textWait.await())

                val binWait = async(start = CoroutineStart.UNDISPATCHED) { conn.nextFrame(frames) }
                conn.onBinaryMessage(3, now)
                assertEquals(WsInboundFrame.Binary(3, now), binWait.await())

                val detachWait = async(start = CoroutineStart.UNDISPATCHED) { conn.nextFrame(frames) }
                assertFalse(conn.detachRequestFrames(frames))
                assertNull(detachWait.await())

                val cancelWaitFrames = assertNotNull(conn.attachRequestFrames())
                val cancelWait = async(start = CoroutineStart.UNDISPATCHED) { conn.nextFrame(cancelWaitFrames) }
                cancelWait.cancel()
                assertFailsWith<CancellationException> { cancelWait.await() }
                assertFalse(conn.detachRequestFrames(cancelWaitFrames))
            }

            // In-flight closeGracefully cancels socket (no 1000 close frame) and wakes nextFrame with null.
            runTest {
                val actions = ConcurrentLinkedQueue<String>()
                val conn = newManagedWebSocketConnection { actions.add(it) }
                val frames = assertNotNull(conn.attachRequestFrames())
                val waiting = async(start = CoroutineStart.UNDISPATCHED) { conn.nextFrame(frames) }
                conn.closeGracefully(ManualScheduledExecutorService())
                assertNull(waiting.await())
                assertTrue(actions.contains("cancel"), "$actions")
                assertTrue(actions.none { it.startsWith("close:") }, "$actions")
                assertFalse(conn.detachRequestFrames(frames))
            }

            // abortAndCancel wakes nextFrame with null and cancels socket.
            runTest {
                val actions = ConcurrentLinkedQueue<String>()
                val conn = newManagedWebSocketConnection { actions.add(it) }
                val frames = assertNotNull(conn.attachRequestFrames())
                val waiting = async(start = CoroutineStart.UNDISPATCHED) { conn.nextFrame(frames) }
                conn.abortAndCancel()
                assertNull(waiting.await())
                assertTrue(actions.contains("cancel"), "$actions")
                assertFalse(conn.detachRequestFrames(frames))
            }

            // Non-empty queue with already-cancelled coroutine throws CancellationException without consuming frame.
            runTest {
                val conn = newManagedWebSocketConnection {}
                val frames = assertNotNull(conn.attachRequestFrames())
                conn.onTextMessage("queued", now)
                val job = launch(start = CoroutineStart.UNDISPATCHED) {
                    currentCoroutineContext().cancel()
                    assertFailsWith<CancellationException> {
                        conn.nextFrame(frames)
                    }
                }
                job.join()
                val unconsumed = mutableListOf<String>()
                assertTrue(conn.detachRequestFrames(frames) { unconsumed.add(it) })
                assertEquals(listOf("queued"), unconsumed)
            }

            // Idle closeGracefully sends 1000/turn_end, ignores late text, and cancels fallback timer on onServerClosed.
            run {
                val actions = ConcurrentLinkedQueue<String>()
                val scheduler = ManualScheduledExecutorService()
                val conn = newManagedWebSocketConnection { actions.add(it) }
                conn.closeGracefully(scheduler)
                assertTrue(actions.contains("close:1000:turn_end"), "$actions")
                val scheduled = assertNotNull(scheduler.scheduled.singleOrNull())
                assertEquals(DefaultWebSocketGracefulCloseTimeoutMillis, scheduled.delayMillis)
                assertFalse(scheduled.cancelled.get())
                conn.onTextMessage("late-after-close", now)
                assertFalse(actions.contains("cancel"), "$actions")
                conn.onServerClosed(1000, "")
                assertTrue(scheduled.cancelled.get())
            }

            // UnconfinedTestDispatcher inline resumption runs unlocked so detach/abort succeed without holding lock.
            runTest(UnconfinedTestDispatcher()) {
                val unlockedOnResume = AtomicReference<Boolean?>(null)
                val resumeCount = AtomicInteger(0)
                val conn = newManagedWebSocketConnection {}
                val frames = assertNotNull(conn.attachRequestFrames())
                val consumer = async(start = CoroutineStart.UNDISPATCHED) {
                    val frame = conn.nextFrame(frames)
                    resumeCount.incrementAndGet()
                    unlockedOnResume.set(probeUnlocked(conn))
                    assertEquals(WsInboundFrame.Text("unconfined", now), frame)
                    assertFalse(conn.detachRequestFrames(frames))
                    conn.abortAndCancel()
                }
                conn.onTextMessage("unconfined", now)
                consumer.await()
                assertEquals(1, resumeCount.get())
                assertEquals(true, unlockedOnResume.get())
                assertFalse(conn.isAlive)
            }
        }
    }

    test("WS routing truth table enforces ChatGptOAuth exact match, L0 locks, master switch, and canonical WS URLs") {
        val loopback = OpenAiCompressionEndpoint.parseLoopbackHttp("http://127.0.0.1:18080/backend-api/codex")
        val loopbackWithResponses = OpenAiCompressionEndpoint.parseLoopbackHttp("http://127.0.0.1:18080/responses")
        val ipv6Loopback = OpenAiCompressionEndpoint.parseLoopbackHttp("http://[::1]:18080/v1")

        val defaultEnabled = assertIs<WebSocketPolicyDecision.Enabled>(
            selectResponsesWebSocketPolicy(
                configEnabled = true,
                overrides = emptyMap(),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "HTTPS://CHATGPT.COM:443/backend-api/codex/",
                store = false,
                turnDisabled = false,
            ),
        )
        assertEquals("wss://chatgpt.com/backend-api/codex/responses", defaultEnabled.wsUrl)

        assertEquals(
            "ws://127.0.0.1:18080/backend-api/codex/responses",
            buildResponsesWebSocketUrl(loopback),
        )
        assertEquals(
            "ws://127.0.0.1:18080/responses",
            buildResponsesWebSocketUrl(loopbackWithResponses),
        )
        assertEquals(
            "ws://[::1]:18080/v1/responses",
            buildResponsesWebSocketUrl(ipv6Loopback),
        )

        // Master switch disabled always wins, even over explicit loopback override.
        assertEquals(
            WebSocketPolicyDecision.Disabled,
            selectResponsesWebSocketPolicy(
                configEnabled = false,
                overrides = mapOf(loopback to true, DefaultCodexResponsesEndpoint to true),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                store = false,
                turnDisabled = false,
            ),
        )

        // Explicit endpoint false disables default Codex endpoint.
        assertEquals(
            WebSocketPolicyDecision.Disabled,
            selectResponsesWebSocketPolicy(
                configEnabled = true,
                overrides = mapOf(DefaultCodexResponsesEndpoint to false),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                store = false,
                turnDisabled = false,
            ),
        )

        // CodexApi and Unknown are locked to L0 even on DefaultCodexResponsesEndpoint or loopback override.
        for (protocol in OpenAiResponsesProtocol.entries - OpenAiResponsesProtocol.ChatGptOAuth) {
            assertEquals(
                WebSocketPolicyDecision.Disabled,
                selectResponsesWebSocketPolicy(
                    configEnabled = true,
                    overrides = mapOf(DefaultCodexResponsesEndpoint to true, loopback to true),
                    protocol = protocol,
                    rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                    store = false,
                    turnDisabled = false,
                ),
            )
            assertEquals(
                WebSocketPolicyDecision.Disabled,
                selectResponsesWebSocketPolicy(
                    configEnabled = true,
                    overrides = mapOf(loopback to true),
                    protocol = protocol,
                    rawBaseUrl = "http://127.0.0.1:18080/backend-api/codex",
                    store = false,
                    turnDisabled = false,
                ),
            )
        }

        // store=true and turnDisabled=true stay on HTTP SSE.
        assertEquals(
            WebSocketPolicyDecision.Disabled,
            selectResponsesWebSocketPolicy(
                configEnabled = true,
                overrides = emptyMap(),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                store = true,
                turnDisabled = false,
            ),
        )
        assertEquals(
            WebSocketPolicyDecision.Disabled,
            selectResponsesWebSocketPolicy(
                configEnabled = true,
                overrides = emptyMap(),
                protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                rawBaseUrl = "https://chatgpt.com/backend-api/codex",
                store = false,
                turnDisabled = true,
            ),
        )

        // Spoofed domains, non-default ports/paths, relay hosts, and non-canonical URLs stay disabled.
        val rejectedUrls = listOf(
            "https://evil-chatgpt.com/backend-api/codex",
            "https://sub.chatgpt.com/backend-api/codex",
            "https://chatgpt.com.evil.test/backend-api/codex",
            "https://chatgpt.com:8443/backend-api/codex",
            "https://chatgpt.com/v1",
            "https://chatgpt.com/backend-api/codex/extra",
            "https://chatgpt.com/Backend-Api/codex",
            "http://chatgpt.com/backend-api/codex",
            "https://api.openai.com/v1",
            "https://code4ai.top/v1",
            "https://user:pass@chatgpt.com/backend-api/codex",
            "https://chatgpt.com/backend-api/codex?q=1",
            "https://chatgpt.com/backend-api/codex#frag",
            "https://*.chatgpt.com/backend-api/codex",
            "http://127.0.0.1:18080/backend-api/codex",
        )
        for (url in rejectedUrls) {
            assertEquals(
                WebSocketPolicyDecision.Disabled,
                selectResponsesWebSocketPolicy(
                    configEnabled = true,
                    overrides = emptyMap(),
                    protocol = OpenAiResponsesProtocol.ChatGptOAuth,
                    rawBaseUrl = url,
                    store = false,
                    turnDisabled = false,
                ),
                "Expected WS disabled for $url",
            )
        }
    }

    test("WS handshake rejection decision truth table follows W1 for 408 and 429") {
        val allOn = OpenAiClientRetryConfig()
        fun diag(
            status: Int,
            reason: OpenAiFailureReason? = null,
            code: String? = null,
        ) = OpenAiFailureDiagnostic(
            termination = OpenAiFailureTermination.HttpError,
            httpStatus = status,
            reason = reason,
            errorCode = code,
        )

        // W1: 408 obeys retryTransport and 429 obeys retryRateLimited; bodyLimitExceeded and terminal reasons fail.
        assertEquals(HandshakeRejectionDecision.Retry, decideHandshakeRejection(408, diag(408), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fail, decideHandshakeRejection(408, diag(408), false, allOn.copy(retryTransport = false)))
        assertEquals(HandshakeRejectionDecision.Fail, decideHandshakeRejection(408, diag(408), true, allOn))
        assertEquals(HandshakeRejectionDecision.Retry, decideHandshakeRejection(408, diag(408, code = "invalid_turn_state"), false, allOn))
        assertEquals(HandshakeRejectionDecision.Retry, decideHandshakeRejection(408, diag(408, OpenAiFailureReason.RateLimitExceeded), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fail, decideHandshakeRejection(408, diag(408, OpenAiFailureReason.InvalidRequest), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fail, decideHandshakeRejection(408, diag(408, OpenAiFailureReason.InsufficientQuota), false, allOn))
        assertEquals(HandshakeRejectionDecision.FailModeration, decideHandshakeRejection(408, diag(408, OpenAiFailureReason.ContentPolicyViolation), false, allOn))

        assertEquals(HandshakeRejectionDecision.Retry, decideHandshakeRejection(429, diag(429), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fail, decideHandshakeRejection(429, diag(429), false, allOn.copy(retryRateLimited = false)))
        assertEquals(HandshakeRejectionDecision.Fail, decideHandshakeRejection(429, diag(429), true, allOn))
        assertEquals(HandshakeRejectionDecision.Fail, decideHandshakeRejection(429, diag(429, OpenAiFailureReason.InsufficientQuota), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fail, decideHandshakeRejection(429, diag(429, OpenAiFailureReason.InvalidRequest), false, allOn))
        assertEquals(HandshakeRejectionDecision.FailModeration, decideHandshakeRejection(429, diag(429, OpenAiFailureReason.ContentPolicyViolation), false, allOn))

        // Preserved priorities: auth/billing/non-degrading fail, invalid_turn_state fails without degrading, upgrade/5xx fall back.
        assertEquals(HandshakeRejectionDecision.Fail, decideHandshakeRejection(401, diag(401, OpenAiFailureReason.ServerError), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fail, decideHandshakeRejection(403, diag(403, OpenAiFailureReason.ServerError), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fail, decideHandshakeRejection(400, diag(400, code = "invalid_turn_state"), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fallback(OpenAiWebSocketFallbackReason.Http400), decideHandshakeRejection(400, diag(400), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fallback(OpenAiWebSocketFallbackReason.Http404), decideHandshakeRejection(404, diag(404), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fallback(OpenAiWebSocketFallbackReason.Http405), decideHandshakeRejection(405, diag(405), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fallback(OpenAiWebSocketFallbackReason.Http426), decideHandshakeRejection(426, diag(426), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fallback(OpenAiWebSocketFallbackReason.Http501), decideHandshakeRejection(501, diag(501), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fallback(OpenAiWebSocketFallbackReason.Http5xx), decideHandshakeRejection(503, diag(503), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fail, decideHandshakeRejection(302, diag(302), false, allOn))
        assertEquals(HandshakeRejectionDecision.Fail, decideHandshakeRejection(418, diag(418), false, allOn))
    }

    test("WS incremental fullRawBytes cache matches independent full encoding across edge cases and mutation counterexamples") {
        fun referenceFullRawBytes(fullRequest: ResponsesApiRequest): Long {
            val fullWireText = OpenAiJsonCodec.encodeToString(
                ResponsesWsRequest.serializer(),
                ResponsesWsRequest.ResponseCreate(fullRequest.copy(previousResponseId = null)),
            )
            val jdkBytes = fullWireText.encodeToByteArray().size.toLong()
            val okioBytes = fullWireText.encodeUtf8().size.toLong()
            assertEquals(jdkBytes, okioBytes, "Independent UTF-8 reference models disagreed")
            return jdkBytes
        }

        fun referenceWireBytes(request: ResponsesApiRequest): Long {
            val wireText = OpenAiJsonCodec.encodeToString(
                ResponsesWsRequest.serializer(),
                ResponsesWsRequest.ResponseCreate(request),
            )
            val jdkBytes = wireText.encodeToByteArray().size.toLong()
            val okioBytes = wireText.encodeUtf8().size.toLong()
            assertEquals(jdkBytes, okioBytes, "Independent UTF-8 reference models disagreed")
            return jdkBytes
        }

        fun assertCacheInvariant(cache: WsInputBytesCache, label: String) {
            val expectedCachedBytes = cache.items.filterNotNull().sumOf { item ->
                OpenAiJsonCodec.encodeToString(ResponseItem.serializer(), item).encodeUtf8().size.toLong() + 1L
            }
            assertEquals(expectedCachedBytes, cache.cachedEntryBytes, "Cache invariant violated: $label")
        }

        fun makeRequest(
            input: List<ResponseItem>,
            turnMetadata: String = """{"thread_id":"t-1","window_id":"w-1"}""",
        ): ResponsesApiRequest = ResponsesApiRequest(
            model = OpenAiModelId("gpt-6.2-sol"),
            input = input,
            instructions = "be concise",
            clientMetadata = CodexResponsesClientMetadata(
                threadId = "t-1",
                windowId = "w-1",
                turnMetadata = turnMetadata,
            ),
        )

        fun verifyIncremental(
            label: String,
            fullRequest: ResponsesApiRequest,
            previousResponseId: String,
            deltaInput: List<ResponseItem>,
            cached: WsInputBytesCache?,
        ): WsIncrementalBytesResult {
            val wireRequest = fullRequest.copy(previousResponseId = previousResponseId, input = deltaInput)
            val wireRawBytes = referenceWireBytes(wireRequest)
            val expectedFullRawBytes = referenceFullRawBytes(fullRequest)
            val result = computeIncrementalWsFullRawBytes(
                wireRawBytes = wireRawBytes,
                previousResponseId = previousResponseId,
                deltaInput = deltaInput,
                inputSnapshot = fullRequest.input,
                cached = cached,
            )
            assertEquals(expectedFullRawBytes, result.fullRawBytes, label)
            assertCacheInvariant(result.candidateCache, label)
            return result
        }

        val u1 = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("hi")))
        val a1 = ResponseItem.Message(role = MessageRole.Assistant, content = listOf(ContentItem.OutputText("ok")))
        val d1 = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("next")))
        val d2 = ResponseItem.Message(role = MessageRole.User, content = listOf(ContentItem.InputText("more")))

        // Empty Full -> Incremental
        val emptyFullReq = makeRequest(emptyList())
        val emptyCache = assertNotNull(
            buildFullWsInputBytesCache(emptyFullReq, referenceFullRawBytes(emptyFullReq), emptyList()),
        )
        assertEquals(0L, emptyCache.items.size.toLong())
        assertEquals(0L, emptyCache.cachedEntryBytes)
        verifyIncremental("empty full -> incremental", makeRequest(listOf(u1)), "resp_empty", listOf(u1), emptyCache)

        // Full -> Incremental (empty middle, non-empty middle, turnMetadata length change)
        val fullReq = makeRequest(listOf(u1))
        val fullCache = assertNotNull(
            buildFullWsInputBytesCache(fullReq, referenceFullRawBytes(fullReq), fullReq.input.toList()),
        )
        assertCacheInvariant(fullCache, "initial full")
        val incNoMiddle = verifyIncremental(
            "full -> incremental (empty middle)",
            makeRequest(listOf(u1, d1)),
            "resp_1",
            listOf(d1),
            fullCache,
        )
        verifyIncremental(
            "full -> incremental (non-empty middle + turnMetadata length change)",
            makeRequest(listOf(u1, a1, d1), turnMetadata = """{"thread_id":"t-1","window_id":"w-1","trace_id":"longer-trace-12345"}"""),
            "resp_2",
            listOf(d1),
            fullCache,
        )

        // Escaped quotes, backslashes, non-ASCII, lone surrogates, and empty previousResponseId
        val specialIds = listOf(
            "",
            """resp_"quoted"\slash""",
            "resp_中文🚀_\uD800_\uDC00",
        )
        val specialItem = ResponseItem.Message(
            role = MessageRole.User,
            content = listOf(ContentItem.InputText("quote\" back\\ 中文🚀 lone-\uD800-\uDC00")),
        )
        for (prevId in specialIds) {
            verifyIncremental(
                "special previousResponseId=$prevId",
                makeRequest(listOf(u1, d1, specialItem)),
                prevId,
                listOf(specialItem),
                incNoMiddle.candidateCache,
            )
        }

        // All custom-serialized subclasses + ContentItems payload + CompactionTrigger + Other
        val toolSpec = ResponsesApiTool(
            name = "load_me",
            description = "desc",
            parameters = ObjectPropertyDefinition(),
        )
        val customItems = listOf(
            ResponseItem.ClientToolSearchCall(
                id = ResponseItemId("cts_1"),
                callId = "call_cts",
                status = "completed",
                arguments = JsonObject(mapOf("q" to JsonPrimitive("alpha"))),
            ),
            ResponseItem.ServerToolSearchCall(
                id = ResponseItemId("sts_1"),
                status = "completed",
                arguments = JsonObject(mapOf("q" to JsonPrimitive("beta"))),
            ),
            ResponseItem.ClientToolSearchOutput(
                id = ResponseItemId("cto_1"),
                callId = "call_cts",
                status = "completed",
                tools = listOf(toolSpec),
            ),
            ResponseItem.ServerToolSearchOutput(
                id = ResponseItemId("sto_1"),
                status = "completed",
                tools = listOf(toolSpec),
            ),
            ResponseItem.McpToolCallOutput(
                callId = "call_mcp",
                output = CallToolResult(content = listOf(JsonPrimitive("mcp-out"))),
            ),
            ResponseItem.Other,
            ResponseItem.CompactionTrigger,
            ResponseItem.FunctionCallOutput(
                id = ResponseItemId("fco_1"),
                callId = "call_fn",
                output = FunctionCallOutputPayload(
                    body = FunctionCallOutputBody.ContentItems(
                        listOf(
                            FunctionCallOutputContentItem.InputText("text"),
                            FunctionCallOutputContentItem.InputImage("https://example.test/a.png"),
                            FunctionCallOutputContentItem.EncryptedContent("enc"),
                        ),
                    ),
                ),
            ),
        )
        val customFullReq = makeRequest(customItems)
        val customCache = assertNotNull(
            buildFullWsInputBytesCache(customFullReq, referenceFullRawBytes(customFullReq), customItems),
        )
        assertCacheInvariant(customCache, "custom subclasses full")
        // Uncacheable slots must stay null and be preserved as null on incremental append.
        assertNull(customCache.items[0])
        assertNull(customCache.items[1])
        assertNull(customCache.items[2])
        assertNull(customCache.items[3])
        assertNull(customCache.items[4])
        assertNotNull(customCache.items[5]) // Other
        assertNotNull(customCache.items[6]) // CompactionTrigger
        assertNotNull(customCache.items[7]) // FunctionCallOutput(ContentItems)
        val customInc = verifyIncremental(
            "custom subclasses -> incremental",
            makeRequest(customItems + d1),
            "resp_custom",
            listOf(d1),
            customCache,
        )
        assertNull(customInc.candidateCache.items[0])
        assertNull(customInc.candidateCache.items[4])

        // LocalShellCall TreeMap CASE_INSENSITIVE_ORDER: "K" vs "\u212A" (equal in TreeMap, different UTF-8 bytes)
        val envAscii = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER).apply { put("K", "1") }
        val envKelvin = TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER).apply { put("\u212A", "1") }
        assertEquals(envAscii, envKelvin)
        val shellAscii = ResponseItem.LocalShellCall(
            callId = "sh_1",
            status = LocalShellStatus.Completed,
            action = LocalShellAction.Exec(command = listOf("echo"), env = envAscii),
        )
        val shellKelvin = shellAscii.copy(action = LocalShellAction.Exec(command = listOf("echo"), env = envKelvin))
        val shellCache = assertNotNull(
            buildFullWsInputBytesCache(makeRequest(listOf(shellAscii)), referenceFullRawBytes(makeRequest(listOf(shellAscii))), listOf(shellAscii)),
        )
        assertNull(shellCache.items.single())
        verifyIncremental(
            "LocalShellCall TreeMap K vs Kelvin sign",
            makeRequest(listOf(shellKelvin, d1)),
            "resp_shell",
            listOf(d1),
            shellCache,
        )

        // ServerToolSearchCall JsonLiteral vs JsonUnquotedLiteral in prefix and suffix tail
        val parsedDecimal = OpenAiJsonCodec.parseToJsonElement("1.00")
        val unquotedDecimal = JsonUnquotedLiteral("1.00")
        val stsParsed = ResponseItem.ServerToolSearchCall(arguments = JsonObject(mapOf("v" to parsedDecimal)))
        val stsUnquoted = ResponseItem.ServerToolSearchCall(arguments = JsonObject(mapOf("v" to unquotedDecimal)))
        assertEquals(stsParsed, stsUnquoted)
        val stsCache = assertNotNull(
            buildFullWsInputBytesCache(makeRequest(listOf(stsParsed)), referenceFullRawBytes(makeRequest(listOf(stsParsed))), listOf(stsParsed)),
        )
        assertNull(stsCache.items.single())
        verifyIncremental(
            "ServerToolSearchCall JsonLiteral vs JsonUnquotedLiteral prefix",
            makeRequest(listOf(stsUnquoted, d1)),
            "resp_sts_prefix",
            listOf(d1),
            stsCache,
        )
        verifyIncremental(
            "ServerToolSearchCall JsonLiteral vs JsonUnquotedLiteral suffix/delta mismatch",
            makeRequest(listOf(u1, stsUnquoted)),
            "resp_sts_tail",
            listOf(stsParsed),
            fullCache,
        )

        // Caller mutates top-level MutableList and nested Message.content MutableList after caching
        val nestedContent = mutableListOf<ContentItem>(ContentItem.InputText("v1"))
        val mutableMsg = ResponseItem.Message(role = MessageRole.User, content = nestedContent)
        val mutableTop = mutableListOf<ResponseItem>(mutableMsg)
        val snapshotBeforeMutation = mutableTop.toList()
        val mutationCache = assertNotNull(
            buildFullWsInputBytesCache(
                makeRequest(snapshotBeforeMutation),
                referenceFullRawBytes(makeRequest(snapshotBeforeMutation)),
                snapshotBeforeMutation,
            ),
        )
        nestedContent[0] = ContentItem.InputText("v2-much-longer-mutated-content")
        mutableTop.add(d1)
        verifyIncremental(
            "nested MutableList and top-level MutableList mutated after cache",
            makeRequest(mutableTop.toList()),
            "resp_mut",
            listOf(d1),
            mutationCache,
        )

        // Suffix does not end with deltaInput (empty suffix & non-tail deltaInput)
        verifyIncremental(
            "empty suffix with non-empty deltaInput",
            makeRequest(listOf(u1)),
            "resp_empty_suffix",
            listOf(d1),
            fullCache,
        )
        verifyIncremental(
            "non-tail deltaInput mismatch",
            makeRequest(listOf(u1, a1, d1)),
            "resp_non_tail",
            listOf(d2),
            fullCache,
        )

        // Non-monotonic shrink cache miss & prefix replacement cache miss
        verifyIncremental(
            "non-monotonic shrink cache miss",
            makeRequest(listOf(u1)),
            "resp_shrink",
            listOf(d1),
            incNoMiddle.candidateCache,
        )
        verifyIncremental(
            "modified prefix cache miss",
            makeRequest(listOf(d2, d1)),
            "resp_prefix_changed",
            listOf(d1),
            fullCache,
        )

        // Re-Full overwrite on same connection
        val overwrittenReq = makeRequest(listOf(a1, d2))
        val overwrittenCache = assertNotNull(
            buildFullWsInputBytesCache(overwrittenReq, referenceFullRawBytes(overwrittenReq), overwrittenReq.input),
        )
        verifyIncremental(
            "re-Full overwrite -> incremental",
            makeRequest(listOf(a1, d2, d1)),
            "resp_overwrite",
            listOf(d1),
            overwrittenCache,
        )
    }
}
