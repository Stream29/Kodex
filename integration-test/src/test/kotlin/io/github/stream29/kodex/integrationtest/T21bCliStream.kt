package io.github.stream29.kodex.integrationtest

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.stream29.kodex.backend.http.BusinessProtocolHeader
import io.github.stream29.kodex.backend.http.BusinessSseKeepalive
import io.github.stream29.kodex.backend.http.CliInvocation
import io.github.stream29.kodex.backend.http.CliResumeCursor
import io.github.stream29.kodex.backend.http.CliStreamFrame
import io.github.stream29.kodex.backend.http.CliWireProtocol
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

private fun HttpResponse<*>.checkStream() {
    assertEquals(200, statusCode())
    assertTrue(headers().firstValue("Content-Type").orElse("").startsWith("text/event-stream"))
    assertEquals("no", headers().firstValue("X-Accel-Buffering").orElse(null))
}

private fun BufferedReader.nextEvent(): String? {
    val first = readLine() ?: return null
    return buildString {
        appendLine(first)
        while (true) {
            val line = checkNotNull(readLine()) { "Truncated CLI frame" }
            appendLine(line)
            if (line.isEmpty()) break
        }
    }
}

private fun String.frame(): CliStreamFrame {
    val lines = lines()
    return CliWireProtocol.decodeSseEvent(
        lines.single { it.startsWith("event: ") }.removePrefix("event: "),
        lines.single { it.startsWith("data: ") }.removePrefix("data: "),
    )
}

internal fun T21bBackendFixture.openLiveCli(vararg args: String): T21bCliStream {
    val response = client.send(
        cliRequest(*args).header("Accept", "text/event-stream").build(), HttpResponse.BodyHandlers.ofInputStream(),
    )
    return try {
        response.checkStream()
        T21bCliStream(response.body())
    } catch (failure: Throwable) {
        response.body().close()
        throw failure
    }
}

internal class T21bCliStream(private val body: InputStream) : AutoCloseable {
    fun result(): JsonObject = Json.parseToJsonElement(receipt().stdout).jsonObject

    fun receipt(code: Int = 0): CliStreamFrame.TerminalResult = CompletableFuture.supplyAsync {
        val frames = body.bufferedReader().use { reader ->
            generateSequence { reader.nextEvent() }.filterNot { it == BusinessSseKeepalive }.map { it.frame() }.toList()
        }
        assertEquals(2, frames.size)
        assertIs<CliStreamFrame.Cursor>(frames.first())
        assertIs<CliStreamFrame.TerminalResult>(frames.last()).also {
            assertEquals(code, it.exitCode)
            assertEquals("", if (code == 0) it.stderr else it.stdout)
        }
    }.get(35, TimeUnit.SECONDS)

    override fun close() = body.close()
}

/**
 * One native CLI process behind a loopback balancer. Its Command goes to a second JVM;
 * only the CLI can initiate Resume. Pass through the actual HTTP responses, including
 * active-lease 503s and version rejection. Never synthesize a cursor or a receipt.
 */
internal class T21bFailoverCli(
    private val fixture: T21bBackendFixture,
    private val replica: String,
    vararg args: String,
    private val quietSeconds: Long? = null,
    private val force: Boolean = false,
    private val staleResume: Boolean = false,
    private val beforeResume: (CliStreamFrame.Cursor) -> Unit = {},
) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val worker = Executors.newFixedThreadPool(2)
    private val initial = CompletableFuture<CliStreamFrame.Cursor>()
    private val resumed = CompletableFuture<Unit>()
    private val finished = CompletableFuture<Unit>()
    private var checkpoint: CliResumeCursor? = null
    private var interruptedAt = 0L
    private var previousAt = 0L
    private var retries = 0
    private var commands = 0
    private val process: CompletableFuture<T21bCliResult>
    var completedAt = 0L
        private set

    init {
        server.executor = worker
        server.createContext("/api/cli") { call ->
            try {
                call.use { forward(it) }
            } catch (failure: Throwable) {
                initial.completeExceptionally(failure)
                resumed.completeExceptionally(failure)
                finished.completeExceptionally(failure)
            }
        }
        server.start()
        process = CompletableFuture.supplyAsync({
            fixture.cli(*args, env = mapOf("KODEX_BACKEND_URL" to "http://127.0.0.1:${server.address.port}"), timeoutSeconds = 380)
        }, worker)
        process.whenComplete { result, failure ->
            if (failure != null || (!staleResume && result.exitCode != 0)) {
                val problem = failure ?: IllegalStateException("Native CLI failed: ${result.stderr}")
                initial.completeExceptionally(problem)
                resumed.completeExceptionally(problem)
                finished.completeExceptionally(problem)
            }
        }
    }

    fun first(): CliStreamFrame.Cursor = initial.get(25, TimeUnit.SECONDS)
    fun awaitResume() = resumed.get((quietSeconds ?: 0) + 40, TimeUnit.SECONDS)

    fun result(): T21bCliResult {
        finished.get((quietSeconds ?: 0) + 60, TimeUnit.SECONDS)
        val output = process.get(10, TimeUnit.SECONDS)
        assertEquals(1, commands)
        assertTrue(retries > 0)
        if (force) assertTrue(retries >= 3, "Expected backoff while the dead replica still held its PG lease")
        if (staleResume) assertEquals(1, retries) else awaitResume()
        return output
    }

    private fun forward(call: HttpExchange) {
        val bytes = call.requestBody.readBytes()
        val invocation = CliWireProtocol.decodeRequest(bytes)
        val resume = invocation is CliInvocation.Resume
        if (invocation is CliInvocation.Resume) {
            assertEquals(checkpoint, invocation.cursor)
            val now = System.nanoTime()
            val delay = TimeUnit.NANOSECONDS.toMillis(now - previousAt)
            assertTrue(delay >= minOf(80L shl retries.coerceAtMost(5), 1_800L), "Resume #$retries after ${delay}ms")
            assertTrue(now - interruptedAt <= TimeUnit.SECONDS.toNanos(12), "Exceeded the resume window")
            if (retries++ == 0) beforeResume(first())
        } else {
            assertIs<CliInvocation.Command>(invocation)
            assertEquals(1, ++commands, "Original command replayed")
        }
        val url = if (resume) fixture.baseUrl else replica
        val request = HttpRequest.newBuilder(URI.create("$url/api/cli")).timeout(Duration.ofMinutes(6))
            .POST(HttpRequest.BodyPublishers.ofByteArray(bytes))
        for (name in listOf("Content-Type", "Accept", "Authorization", BusinessProtocolHeader,
            CliWireProtocol.AgentIdHeader, CliWireProtocol.InvocationIdHeader)) {
            call.requestHeaders.getFirst(name)?.let { request.header(name, it) }
        }
        if (resume && staleResume) request.setHeader(BusinessProtocolHeader, "stale")
        val response = fixture.client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream())
        response.body().use { body ->
            for (name in listOf("Content-Type", CliWireProtocol.ExitCodeHeader)) {
                response.headers().firstValue(name).ifPresent { call.responseHeaders.set(name, it) }
            }
            val status = response.statusCode()
            call.sendResponseHeaders(status, 0)
            if (status != 200) {
                assertTrue(resume)
                assertEquals(if (staleResume) 426 else 503, status)
                body.copyTo(call.responseBody)
                previousAt = System.nanoTime()
                if (staleResume) finished.complete(Unit)
                return
            }
            response.checkStream()
            val reader = body.bufferedReader()
            val start = System.nanoTime()
            var last = start
            var cursorSeen = false
            var terminal = false
            var cut = false
            while (true) {
                val event = try {
                    reader.nextEvent()
                } catch (failure: IOException) {
                    if (!force || resume || !cursorSeen) throw failure
                    break
                } ?: break
                check(!terminal) { "Frame after terminal receipt" }
                val now = System.nanoTime()
                if (event == BusinessSseKeepalive) {
                    assertTrue(cursorSeen)
                    val idle = TimeUnit.NANOSECONDS.toMillis(now - last)
                    assertTrue(idle in 12_000L..23_000L, "Keepalive after ${idle}ms")
                } else when (val frame = event.frame()) {
                    is CliStreamFrame.Cursor -> {
                        check(!cursorSeen)
                        cursorSeen = true
                        if (resume) {
                            assertEquals(CliStreamFrame.Cursor(checkNotNull(checkpoint)), frame)
                            resumed.complete(Unit)
                        } else {
                            checkpoint = frame.cursor
                            initial.complete(frame)
                        }
                    }
                    is CliStreamFrame.TerminalOutput -> {
                        val follow = assertIs<CliResumeCursor.TerminalFollow>(checkpoint)
                        if (frame.text.isNotEmpty()) {
                            val row = Json.parseToJsonElement(frame.text).jsonObject
                            assertEquals(frame.nextOffset.toString(), row.getValue("nextOffset").jsonPrimitive.content)
                            assertEquals("running", row.getValue("status").jsonPrimitive.content)
                        }
                        checkpoint = follow.copy(offset = frame.nextOffset)
                    }
                    is CliStreamFrame.TerminalResult -> {
                        check(resume && cursorSeen)
                        assertEquals(0, frame.exitCode, frame.stderr)
                        assertEquals("", frame.stderr)
                        if (checkpoint is CliResumeCursor.TerminalFollow) {
                            val exit = Json.parseToJsonElement(frame.stdout).jsonObject
                            assertEquals("exited", exit.getValue("status").jsonPrimitive.content)
                        }
                        completedAt = now
                        terminal = true
                    }
                    else -> error("Unexpected CLI stream frame: ${frame::class.simpleName}")
                }
                call.responseBody.write(event.encodeToByteArray())
                call.responseBody.flush()
                last = now
                if (!resume && quietSeconds != null && event == BusinessSseKeepalive &&
                    now - start > TimeUnit.SECONDS.toNanos(quietSeconds)) {
                    cut = true
                    break
                }
            }
            if (resume) {
                check(terminal) { "No terminal receipt on resumed connection" }
                finished.complete(Unit)
            } else {
                check(cursorSeen)
                interruptedAt = System.nanoTime()
                previousAt = interruptedAt
                if (quietSeconds != null) check(cut) { "Backend closed before the requested disconnect" }
            }
        }
    }

    override fun close() {
        server.stop(0)
        worker.shutdownNow()
        check(worker.awaitTermination(10, TimeUnit.SECONDS))
    }
}
