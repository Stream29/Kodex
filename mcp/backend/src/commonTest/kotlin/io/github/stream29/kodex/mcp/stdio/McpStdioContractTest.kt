package io.github.stream29.kodex.mcp.stdio

import de.infix.testBalloon.framework.core.TestCompartment
import de.infix.testBalloon.framework.core.testSuite
import io.github.stream29.kodex.mcp.contract.McpServerConfiguration
import io.github.stream29.kodex.mcp.contract.McpClientFailureReason
import io.github.stream29.kodex.mcp.contract.McpClientState
import io.github.stream29.kodex.mcp.impl.McpClientOwner
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSink
import io.github.stream29.kodex.utils.kotlinxiocoroutines.CoroutineRawSource
import io.github.stream29.kodex.utils.processclient.ProcessClient
import io.github.stream29.kodex.utils.processclient.ProcessCommand
import io.github.stream29.kodex.utils.processclient.ProcessException
import io.github.stream29.kodex.utils.processclient.ProcessSession
import io.github.stream29.kodex.utils.shellclient.Shell
import io.github.stream29.kodex.utils.shellclient.argumentsBeforeCommand
import io.github.stream29.kodex.utils.shellclient.default
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCNotification
import kotlinx.coroutines.*
import kotlinx.io.Buffer
import kotlinx.io.IOException
import kotlinx.io.files.Path
import kotlinx.io.readByteArray
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertContains
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

val mcpStdioContractTest by testSuite(compartment = { TestCompartment.RealTime }) {
    test("the sole startup route maps configuration onto the real process spec and raw streams") {
        val session = RecordingRawSession()
        var captured: ProcessCommand? = null
        val client: ProcessClient = object : ProcessClient {
            override val coroutineContext: CoroutineContext = EmptyCoroutineContext
            override suspend fun start(command: ProcessCommand): ProcessSession {
                captured = command
                return session
            }
            override fun close(): Unit = error("Transport must not close the process client.")
        }
        val command = "cd 'some path' && SENTINEL=value sentinel-executable 'literal arg'"
        val directory = Path("/sentinel/cwd")
        val transport = client.openMcpStdioTransport(McpServerConfiguration.Stdio(command, "dev"), directory)
        var closeCallbacks = 0
        transport.onClose { closeCallbacks++ }
        try {
            val shell = Shell.default
            assertEquals(ProcessCommand(shell.path.toString(), shell.type.argumentsBeforeCommand(false) + command, directory), captured)
            transport.start()
            transport.send(JSONRPCNotification(method = "sentinel/notification"))
            val frame = withTimeout(5.seconds) { session.written.await() }
            assertTrue("sentinel/notification" in frame)
            assertTrue(frame.endsWith("\n"))
        } finally {
            transport.close()
            transport.close()
        }
        assertEquals(1, session.closeCount)
        assertEquals(1, closeCallbacks)
        assertTrue(session.flushCount > 0)
    }

    test("real process startup failures pass through without another transport route") {
        val failure = ProcessException("sentinel-startup-failure")
        val client: ProcessClient = object : ProcessClient {
            override val coroutineContext: CoroutineContext = EmptyCoroutineContext
            override suspend fun start(command: ProcessCommand): ProcessSession = throw failure
            override fun close(): Unit = Unit
        }
        val observed = assertFailsWith<ProcessException> {
            client.openMcpStdioTransport(McpServerConfiguration.Stdio("sentinel", "dev"))
        }
        assertSame(failure, observed)
    }

    test("child exit during initialization keeps a bounded credential-safe stderr tail and exit status") {
        val drained = CompletableDeferred<Unit>()
        val stderrBytes = Buffer().apply {
            write(("discarded-head\n" + "x".repeat(9_000) + "\nstartup failed: fixture-private-value\n").encodeToByteArray())
        }
        val session = object : ProcessSession by RecordingRawSession() {
            override val exitCode: Deferred<Int> = CompletableDeferred(42)
            override val stderr = object : CoroutineRawSource {
                override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long =
                    stderrBytes.readAtMostTo(sink, byteCount).also { if (it == -1L) drained.complete(Unit) }
                override suspend fun close(): Unit = Unit
            }
            override val stdout = object : CoroutineRawSource {
                override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long {
                    drained.await()
                    return -1
                }
                override suspend fun close(): Unit = Unit
            }
        }
        val clientScope = CoroutineScope(currentCoroutineContext())
        val processClient = object : ProcessClient, CoroutineScope by clientScope {
            override suspend fun start(command: ProcessCommand): ProcessSession = session
            override fun close(): Unit = Unit
        }
        val configuration = McpServerConfiguration.Stdio("MCP_TOKEN=fixture-private-value example-mcp", "dev")
        val owner = McpClientOwner(
            scope = clientScope,
            serverName = "fixture",
            initialConfiguration = configuration,
            openTransport = { processClient.openMcpStdioTransport(configuration) },
            publishCatalog = { _, _ -> error("Startup did not complete") },
        )
        try {
            withTimeout(5.seconds) { owner.reconnect() }
            val failed = assertIs<McpClientState.Failed>(owner.state.value)
            assertEquals(McpClientFailureReason.Initialization, failed.reason)
            val detail = checkNotNull(failed.diagnostic)
            assertContains(detail, "Process exit code: 42")
            assertContains(detail, "earlier output omitted")
            assertContains(detail, "startup failed: <redacted>")
            assertFalse("discarded-head" in detail)
            assertFalse("fixture-private-value" in detail)
        } finally {
            owner.close()
        }
    }

    test("transport construction failure closes the already acquired raw session") {
        val failure = IllegalStateException("sentinel-raw-stream")
        val session = RecordingRawSession()
        val rejectedSession: ProcessSession = object : ProcessSession by session {
            override val stdout: CoroutineRawSource
                get() = throw failure
        }
        val client: ProcessClient = object : ProcessClient {
            override val coroutineContext: CoroutineContext = EmptyCoroutineContext
            override suspend fun start(command: ProcessCommand): ProcessSession = rejectedSession
            override fun close(): Unit = error("Construction failure must not close the client.")
        }
        val observed = assertFailsWith<IllegalStateException> {
            client.openMcpStdioTransport(McpServerConfiguration.Stdio("sentinel", "dev"))
        }
        assertSame(failure, observed)
        assertEquals(1, session.closeCount)
        assertEquals(1, session.closeAndJoinCount)
        assertTrue(session.cleanupFinished.isCompleted)
    }

    for (kind in listOf("failure", "caller cancellation")) {
        test("constructor $kind awaits exact raw rollback before rethrowing primary") {
            assertConstructorRollback(cancelCaller = kind == "caller cancellation", cleanupKind = null)
        }
        test("constructor $kind keeps primary and one later cleanup failure") {
            for (cleanupKind in listOf("io", "cancellation", "exact primary", "already suppressed")) {
                assertConstructorRollback(cancelCaller = kind == "caller cancellation", cleanupKind = cleanupKind)
            }
        }
    }
}

private suspend fun assertConstructorRollback(cancelCaller: Boolean, cleanupKind: String?) = coroutineScope {
    val caller = Job(coroutineContext[Job])
    val clientOwner = Job(coroutineContext[Job])
    val primary: Throwable = if (cancelCaller) CancellationException("constructor caller cancelled")
        else IllegalStateException("constructor rejected raw stdout")
    val cleanup = when (cleanupKind) {
        null -> null
        "exact primary" -> primary
        "cancellation" -> CancellationException("raw cleanup cancelled")
        "io" -> IOException("later raw cleanup failure")
        else -> IllegalStateException("later raw cleanup failure")
    }
    if (cleanupKind == "already suppressed") primary.addSuppressed(checkNotNull(cleanup))
    val release = CompletableDeferred<Unit>()
    val session = RecordingRawSession(cleanupGate = release, cleanupFailure = cleanup)
    val rejectedSession: ProcessSession = object : ProcessSession by session {
        override val stdout: CoroutineRawSource
            get() {
                if (cancelCaller) caller.cancel(primary as CancellationException)
                throw primary
            }
    }
    val client: ProcessClient = object : ProcessClient {
        override val coroutineContext: CoroutineContext = clientOwner
        override suspend fun start(command: ProcessCommand): ProcessSession = rejectedSession
        override fun close(): Unit = error("Rollback must not close the borrowed process client")
    }
    // Observe the exception as a value inside the original caller, avoiding
    // cancellation/Deferred stack-recovery copies in the identity assertion.
    val observed = CompletableDeferred<Throwable>()
    var construction: Job? = null
    try {
        val operation = CoroutineScope(coroutineContext + caller).launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                client.openMcpStdioTransport(McpServerConfiguration.Stdio("sentinel", "dev"))
                observed.complete(AssertionError("Rejected constructor returned a transport"))
            } catch (failure: Throwable) {
                observed.complete(failure)
            }
        }
        construction = operation
        withTimeout(5.seconds) { session.closeAndJoinEntered.await() }
        assertEquals(1, session.closeAndJoinCount, "Synchronous close is not exact-session await")
        assertEquals(1, session.closeCount)
        assertFalse(session.cleanupFinished.isCompleted)
        assertFalse(observed.isCompleted, "Constructor rethrew before exact raw rollback completed")
        assertFalse(operation.isCompleted)
        assertEquals(!cancelCaller, caller.isActive)
        assertTrue(clientOwner.isActive, "Rollback cancelled the borrowed client")

        release.complete(Unit)
        assertSame(primary, withTimeout(5.seconds) { observed.await() })
        withTimeout(5.seconds) { operation.join() }
        assertTrue(session.cleanupFinished.isCompleted)
        assertEquals(1, session.closeAndJoinCount)
        assertEquals(1, session.closeCount)
        if (cleanup == null || cleanup === primary) {
            assertTrue(primary.suppressedExceptions.isEmpty(), "Exact primary must not suppress itself")
        } else {
            assertEquals(1, primary.suppressedExceptions.size)
            assertSame(cleanup, primary.suppressedExceptions.single())
        }
        assertTrue(clientOwner.isActive)
    } finally {
        release.complete(Unit)
        withContext(NonCancellable) {
            withTimeout(5.seconds) {
                construction?.cancelAndJoin()
                caller.cancelAndJoin()
                clientOwner.cancelAndJoin()
            }
        }
    }
}

private class RecordingRawSession(
    private val cleanupGate: CompletableDeferred<Unit>? = null,
    private val cleanupFailure: Throwable? = null,
) : ProcessSession {
    val written = CompletableDeferred<String>()
    val closeAndJoinEntered = CompletableDeferred<Unit>()
    val cleanupFinished = CompletableDeferred<Unit>()
    private var pendingFrame = ""
    var closeCount = 0
    var closeAndJoinCount = 0
    var flushCount = 0
    override val exitCode: Deferred<Int> = CompletableDeferred()
    override val stdin: CoroutineRawSink = object : CoroutineRawSink {
        override suspend fun write(source: Buffer, byteCount: Long) {
            pendingFrame = source.readByteArray(byteCount.toInt()).decodeToString()
        }
        override suspend fun flush() {
            flushCount++
            written.complete(pendingFrame)
        }
        override suspend fun close(): Unit = Unit
    }
    override val stdout: CoroutineRawSource = suspendedSource()
    override val stderr: CoroutineRawSource = suspendedSource()
    override fun close() {
        closeCount++
    }
    override suspend fun closeAndJoin() {
        closeAndJoinCount++
        close()
        closeAndJoinEntered.complete(Unit)
        cleanupGate?.await()
        cleanupFinished.complete(Unit)
        cleanupFailure?.let { throw it }
    }
}

private fun suspendedSource(): CoroutineRawSource = object : CoroutineRawSource {
    override suspend fun readAtMostTo(sink: Buffer, byteCount: Long): Long = awaitCancellation()
    override suspend fun close(): Unit = Unit
}
